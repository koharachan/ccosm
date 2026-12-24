//! Sources of tiles and their cache.

use std::collections::BTreeMap;
use std::hash::Hash;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Instant, UNIX_EPOCH};

use anyhow::{Context, Result};
use arc_swap::ArcSwap;
use axum::http::HeaderValue;
use bytes::Bytes;
use quick_cache::sync::Cache;
use quick_cache::Weighter;
use serde_json::{json, Map, Value};
use tracing::info;
use xxhash_rust::xxh3::{xxh3_64, Xxh3};

use crate::archive::{self, Archive, Bounds, Encoding, TileId};
use crate::config::Config;
use crate::metrics::Metrics;

/// Memory of keys, links and hash tables for a tile.
const CACHE_ITEM_OVERHEAD: u64 = 160;
const AVERAGE_TILE_SIZE: u64 = 16 << 10;

/// A response which is ready to be sent.
#[derive(Clone)]
pub struct Tile {
    pub data: Bytes,
    pub etag: HeaderValue,
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct CacheKey {
    /// Every opened source has its own value, so there are no old tiles after an update.
    source: u64,
    id: TileId,
    encoding: Encoding,
}

#[derive(Clone)]
struct TileWeighter;

impl Weighter<CacheKey, Option<Tile>> for TileWeighter {
    fn weight(&self, _: &CacheKey, tile: &Option<Tile>) -> u64 {
        CACHE_ITEM_OVERHEAD + tile.as_ref().map_or(0, |t| t.data.len() as u64)
    }
}

struct Layer {
    archive: Box<dyn Archive>,
    /// Tiles on borders have no data of neighbour regions, so they are not used.
    bounds: Option<Bounds>,
}

pub struct Source {
    id: u64,
    pub version: String,
    /// Overlays are followed by the main archive.
    layers: Vec<Layer>,
}

type Sources = BTreeMap<String, Arc<Source>>;

pub struct Store {
    sources: ArcSwap<Sources>,
    cache: Cache<CacheKey, Option<Tile>, TileWeighter>,
    next_id: AtomicU64,
    pub metrics: Metrics,
}

impl Store {
    pub fn new(cache_mb: u64) -> Self {
        let capacity = cache_mb << 20;
        Self {
            sources: ArcSwap::default(),
            cache: Cache::with_weighter((capacity / AVERAGE_TILE_SIZE) as usize, capacity, TileWeighter),
            next_id: AtomicU64::new(0),
            metrics: Metrics::default(),
        }
    }

    pub fn source(&self, name: &str) -> Option<Arc<Source>> {
        self.sources.load().get(name).cloned()
    }

    pub fn is_ready(&self) -> bool {
        !self.sources.load().is_empty()
    }

    pub fn cache_weight(&self) -> u64 {
        self.cache.weight()
    }

    /// Opens all the archives again. Previous ones are used if there is an error, current requests are not interrupted.
    pub fn reload(&self, config: &Config) -> Result<()> {
        let start = Instant::now();
        let old = self.sources.load_full();
        let mut sources = Sources::new();
        for (name, source) in &config.sources {
            let paths = source.overlays.iter().map(|o| o.path.as_path()).chain([source.path.as_path()]);
            let version = get_version(paths)?;
            // Tiles of unchanged archives stay in the cache.
            if let Some(current) = old.get(name).filter(|s| s.version == version) {
                sources.insert(name.clone(), current.clone());
                continue;
            }
            let open = |path: &Path| archive::open(path).with_context(|| format!("can't use {}", path.display()));
            let mut layers = Vec::new();
            for overlay in &source.overlays {
                layers.push(Layer { archive: open(&overlay.path)?, bounds: Some(overlay.bounds) });
            }
            layers.push(Layer { archive: open(&source.path)?, bounds: None });
            let id = self.next_id.fetch_add(1, Ordering::Relaxed);
            info!(name, version, "opened");
            sources.insert(name.clone(), Arc::new(Source { id, version, layers }));
        }

        for warm in &config.warm {
            let source = &sources[&warm.source];
            let is_changed = !old.get(&warm.source).is_some_and(|s| s.id == source.id);
            if is_changed {
                self.warm(source, warm.bounds, warm.min_zoom, warm.max_zoom);
            }
        }
        self.sources.store(Arc::new(sources));
        info!(elapsed = ?start.elapsed(), cache_mb = self.cache.weight() >> 20, "sources are ready");
        Ok(())
    }

    /// Fills the cache by all the CPU threads.
    fn warm(&self, source: &Source, bounds: Bounds, min_zoom: u8, max_zoom: u8) {
        for z in min_zoom..=max_zoom {
            let (min_x, min_y) = to_tile(bounds[0], bounds[3], z);
            let (max_x, max_y) = to_tile(bounds[2], bounds[1], z);
            let next = AtomicU64::new(min_x.into());
            let threads = std::thread::available_parallelism().map_or(1, |n| n.get());
            std::thread::scope(|scope| {
                for _ in 0..threads {
                    scope.spawn(|| loop {
                        let x = next.fetch_add(1, Ordering::Relaxed);
                        // Hot tiles should not be replaced by less important ones.
                        if x > max_x.into() || self.cache.weight() > self.cache.capacity() / 10 * 9 {
                            return;
                        }
                        for y in min_y..=max_y {
                            let id = TileId { z, x: x as u32, y };
                            if let Err(e) = self.load(source, id, |e| e == source.encoding(id)) {
                                tracing::warn!("can't load {id:?}: {e:#}");
                            }
                        }
                    });
                }
            });
        }
    }

    /// Returns a tile from the memory. It never blocks on the disk.
    pub fn cached(
        &self,
        source: &Source,
        id: TileId,
        is_accepted: impl Fn(Encoding) -> bool,
    ) -> Option<(Option<Tile>, Encoding)> {
        let encoding = choose_encoding(source.encoding(id), is_accepted);
        let res = self.cache.get(&CacheKey { source: source.id, id, encoding })?;
        Some((res, encoding))
    }

    /// Can block on the disk. Only one thread prepares a tile, others wait for it.
    pub fn load(
        &self,
        source: &Source,
        id: TileId,
        is_accepted: impl Fn(Encoding) -> bool,
    ) -> Result<(Option<Tile>, Encoding)> {
        let stored = source.encoding(id);
        let encoding = choose_encoding(stored, is_accepted);
        let key = CacheKey { source: source.id, id, encoding };
        let tile = self.cache.get_or_insert_with(&key, || {
            let Some(mut data) = source.layer(id).archive.get(id)? else {
                return anyhow::Ok(None);
            };
            if encoding != stored {
                data = stored.decompress(&data)?.into();
                if encoding == Encoding::Gzip {
                    data = archive::gzip(&data)?.into();
                }
            }
            // Pages of a mapped file are read here, so sending of the tile does not block the network threads.
            let etag = HeaderValue::from_str(&format!("\"{:016x}\"", xxh3_64(&data)))?;
            Ok(Some(Tile { data, etag }))
        })?;
        Ok((tile, encoding))
    }
}

impl Source {
    fn layer(&self, id: TileId) -> &Layer {
        let is_suitable = |layer: &&Layer| {
            let metadata = layer.archive.metadata();
            layer.bounds.is_none_or(|b| (metadata.min_zoom..=metadata.max_zoom).contains(&id.z) && is_inside(id, b))
        };
        self.layers.iter().find(is_suitable).expect("the last layer has no bounds")
    }

    fn encoding(&self, id: TileId) -> Encoding {
        self.layer(id).archive.metadata().encoding
    }

    fn main(&self) -> &dyn Archive {
        self.layers.last().expect("there is always a layer").archive.as_ref()
    }

    pub fn tile_json(&self, url: &str) -> Value {
        let metadata = self.main().metadata();
        let mut res = Map::new();
        for name in ["name", "description", "attribution", "vector_layers"] {
            if let Some(value) = metadata.json.get(name) {
                res.insert(name.to_owned(), value.clone());
            }
        }
        let [west, south, east, north] = metadata.bounds;
        res.entry("attribution").or_insert_with(|| {
            json!("<a href=\"https://www.openstreetmap.org/copyright\">&copy; OpenStreetMap contributors</a>")
        });
        res.insert("tilejson".into(), json!("3.0.0"));
        res.insert("scheme".into(), json!("xyz"));
        res.insert("format".into(), json!("pbf"));
        res.insert("minzoom".into(), json!(metadata.min_zoom));
        res.insert("maxzoom".into(), json!(metadata.max_zoom));
        res.insert("bounds".into(), json!([west, south, east, north]));
        res.insert("version".into(), json!(self.version));
        res.insert("tiles".into(), json!([format!("{url}/v/{}/{{z}}/{{x}}/{{y}}", self.version)]));
        Value::Object(res)
    }
}

/// The stored encoding is the best one, because the data are sent without changes.
fn choose_encoding(stored: Encoding, is_accepted: impl Fn(Encoding) -> bool) -> Encoding {
    if is_accepted(stored) {
        stored
    } else if is_accepted(Encoding::Gzip) {
        Encoding::Gzip
    } else {
        Encoding::Identity
    }
}

/// Names of files are not changed by updates, so contents are identified by the size, time and inode.
fn get_version<'a>(paths: impl Iterator<Item = &'a Path>) -> Result<String> {
    let mut hash = Xxh3::new();
    for path in paths {
        let metadata = std::fs::metadata(path).with_context(|| format!("can't open {}", path.display()))?;
        hash.update(path.canonicalize()?.as_os_str().as_encoded_bytes());
        hash.update(&metadata.len().to_le_bytes());
        hash.update(&metadata.modified()?.duration_since(UNIX_EPOCH)?.as_nanos().to_le_bytes());
        #[cfg(unix)]
        hash.update(&std::os::unix::fs::MetadataExt::ino(&metadata).to_le_bytes());
    }
    Ok(format!("{:016x}", hash.digest()))
}

fn to_tile(lon: f64, lat: f64, z: u8) -> (u32, u32) {
    let count = f64::from(1u32 << z);
    let sin = lat.to_radians().sin().clamp(-0.9999, 0.9999);
    let x = (lon / 360.0 + 0.5) * count;
    let y = (0.5 - ((1.0 + sin) / (1.0 - sin)).ln() / (4.0 * std::f64::consts::PI)) * count;
    let clamp = |v: f64| v.clamp(0.0, count - 1.0) as u32;
    (clamp(x), clamp(y))
}

fn is_inside(id: TileId, [west, south, east, north]: Bounds) -> bool {
    let count = f64::from(1u32 << id.z);
    let lon = |x: u32| f64::from(x) / count * 360.0 - 180.0;
    let lat = |y: u32| (std::f64::consts::PI * (1.0 - 2.0 * f64::from(y) / count)).sinh().atan().to_degrees();
    lon(id.x) >= west && lon(id.x + 1) <= east && lat(id.y + 1) >= south && lat(id.y) <= north
}

#[cfg(test)]
mod tests {
    use super::*;

    const CHINA: Bounds = [73.0, 17.0, 136.0, 54.0];

    #[test]
    fn tiles() {
        assert_eq!(to_tile(114.1694, 22.3193, 14), (13387, 7149));
        assert_eq!(to_tile(-180.0, 90.0, 3), (0, 0));
        assert_eq!(to_tile(180.0, -90.0, 3), (7, 7));
    }

    #[test]
    fn overlay_bounds() {
        assert!(is_inside(TileId { z: 14, x: 13387, y: 7149 }, CHINA));
        assert!(!is_inside(TileId { z: 0, x: 0, y: 0 }, CHINA));
        let (x, y) = to_tile(CHINA[0], 30.0, 10);
        assert!(!is_inside(TileId { z: 10, x, y }, CHINA));
        assert!(is_inside(TileId { z: 10, x: x + 1, y }, CHINA));
    }

    #[test]
    fn encodings() {
        assert_eq!(choose_encoding(Encoding::Zstd, |_| true), Encoding::Zstd);
        assert_eq!(choose_encoding(Encoding::Zstd, |e| e == Encoding::Gzip), Encoding::Gzip);
        assert_eq!(choose_encoding(Encoding::Gzip, |e| e == Encoding::Identity), Encoding::Identity);
    }
}
