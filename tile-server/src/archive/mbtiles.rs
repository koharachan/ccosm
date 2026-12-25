//! https://github.com/mapbox/mbtiles-spec/blob/master/1.3/spec.md

use std::path::{Path, PathBuf};
use std::sync::Mutex;

use anyhow::{ensure, Context, Result};
use bytes::Bytes;
use rusqlite::{Connection, OpenFlags, OptionalExtension};
use serde_json::{Map, Value};

use super::{Archive, Encoding, Metadata, TileId};

/// The memory is mapped, so connections do not have copies of the data.
const MMAP_SIZE: i64 = 1 << 40;

pub struct MbTiles {
    path: PathBuf,
    metadata: Metadata,
    /// Connections are not thread-safe, so every parallel query takes its own one.
    connections: Mutex<Vec<Connection>>,
}

impl MbTiles {
    pub(super) fn open(path: &Path) -> Result<Self> {
        // The link can be changed later, but new connections should read the same file.
        let path = path.canonicalize().with_context(|| format!("can't open {}", path.display()))?;
        let connection = connect(&path)?;
        let metadata = read_metadata(&connection)?;
        Ok(Self { path, metadata, connections: Mutex::new(vec![connection]) })
    }
}

impl Archive for MbTiles {
    fn metadata(&self) -> &Metadata {
        &self.metadata
    }

    fn get(&self, id: TileId) -> Result<Option<Bytes>> {
        let connection = self.connections.lock().unwrap().pop();
        let connection = match connection {
            Some(connection) => connection,
            None => connect(&self.path)?,
        };
        // Rows are counted from the south.
        let row = (1u64 << id.z) - 1 - u64::from(id.y);
        let data = connection
            .prepare_cached("SELECT tile_data FROM tiles WHERE zoom_level = ?1 AND tile_column = ?2 AND tile_row = ?3")?
            .query_row((id.z, id.x, row as i64), |row| row.get::<_, Vec<u8>>(0))
            .optional()?;
        self.connections.lock().unwrap().push(connection);
        Ok(data.map(Bytes::from))
    }
}

fn connect(path: &Path) -> Result<Connection> {
    let flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX;
    let connection = Connection::open_with_flags(path, flags)?;
    connection.pragma_update(None, "mmap_size", MMAP_SIZE)?;
    Ok(connection)
}

fn read_metadata(connection: &Connection) -> Result<Metadata> {
    let mut json = Map::new();
    let mut statement = connection.prepare("SELECT name, value FROM metadata")?;
    let rows = statement.query_map([], |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)))?;
    for row in rows {
        let (name, value) = row?;
        if name == "json" {
            json.extend(super::parse_json(value.as_bytes())?);
        } else {
            json.insert(name, Value::String(value));
        }
    }

    let format = json.get("format").and_then(Value::as_str).unwrap_or("pbf");
    ensure!(format == "pbf", "only vector tiles are supported");
    let numbers = |name: &str| -> Option<Vec<f64>> {
        json.get(name)?.as_str()?.split(',').map(|v| v.trim().parse().ok()).collect()
    };
    let zoom = |name: &str| numbers(name).and_then(|v| v.first().map(|&v| v as u8));
    let (min_zoom, max_zoom) = match (zoom("minzoom"), zoom("maxzoom")) {
        (Some(min), Some(max)) => (min, max),
        _ => connection
            .query_row("SELECT MIN(zoom_level), MAX(zoom_level) FROM tiles", [], |r| Ok((r.get(0)?, r.get(1)?)))?,
    };
    let bounds = numbers("bounds").and_then(|v| v.try_into().ok()).unwrap_or([-180.0, -85.0511, 180.0, 85.0511]);

    let sample: Option<Vec<u8>> =
        connection.query_row("SELECT tile_data FROM tiles LIMIT 1", [], |row| row.get(0)).optional()?;
    let encoding = match sample.as_deref() {
        Some([0x1f, 0x8b, ..]) => Encoding::Gzip,
        Some([0x28, 0xb5, 0x2f, 0xfd, ..]) => Encoding::Zstd,
        _ => Encoding::Identity,
    };
    Ok(Metadata { encoding, min_zoom, max_zoom, bounds, json })
}
