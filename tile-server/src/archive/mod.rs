//! Readers of tile archives. Data of tiles is never decompressed here.

mod mbtiles;
mod pmtiles;
mod versatiles;

use std::fs::File;
use std::io::{Read, Write};
use std::ops::Range;
use std::path::Path;
use std::sync::Arc;

use anyhow::{bail, ensure, Context, Result};
use bytes::Bytes;
use memmap2::Mmap;
use serde_json::{Map, Value};

/// Corrupted or malicious archives should not take all the memory.
const MAX_DECOMPRESSED_SIZE: u64 = 256 << 20;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Encoding {
    Identity,
    Gzip,
    Brotli,
    Zstd,
}

impl Encoding {
    pub fn name(self) -> &'static str {
        match self {
            Self::Identity => "identity",
            Self::Gzip => "gzip",
            Self::Brotli => "br",
            Self::Zstd => "zstd",
        }
    }

    pub fn decompress(self, data: &[u8]) -> Result<Vec<u8>> {
        let mut res = Vec::new();
        let reader: Box<dyn Read> = match self {
            Self::Identity => return Ok(data.to_vec()),
            Self::Gzip => Box::new(flate2::read::MultiGzDecoder::new(data)),
            Self::Brotli => Box::new(brotli::Decompressor::new(data, 4096)),
            Self::Zstd => Box::new(zstd::stream::read::Decoder::new(data)?),
        };
        reader.take(MAX_DECOMPRESSED_SIZE + 1).read_to_end(&mut res)?;
        ensure!(res.len() as u64 <= MAX_DECOMPRESSED_SIZE, "too much decompressed data");
        Ok(res)
    }
}

pub fn gzip(data: &[u8]) -> Result<Vec<u8>> {
    let mut encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
    encoder.write_all(data)?;
    Ok(encoder.finish()?)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct TileId {
    pub z: u8,
    pub x: u32,
    pub y: u32,
}

impl TileId {
    pub fn new(z: u8, x: u32, y: u32) -> Option<Self> {
        (z < 32 && u64::from(x) < 1 << z && u64::from(y) < 1 << z).then_some(Self { z, x, y })
    }
}

/// West, south, east and north degrees.
pub type Bounds = [f64; 4];

#[derive(Clone, Debug)]
pub struct Metadata {
    pub encoding: Encoding,
    pub min_zoom: u8,
    pub max_zoom: u8,
    pub bounds: Bounds,
    /// Values for TileJSON: name, attribution, vector_layers, etc.
    pub json: Map<String, Value>,
}

/// Archives keep files open, so they can be replaced on the disk while tiles are being read.
pub trait Archive: Send + Sync {
    fn metadata(&self) -> &Metadata;
    /// Can block on disk operations.
    fn get(&self, id: TileId) -> Result<Option<Bytes>>;
}

pub fn open(path: &Path) -> Result<Box<dyn Archive>> {
    let extension = path.extension().and_then(|e| e.to_str()).unwrap_or_default();
    let archive: Box<dyn Archive> = match extension {
        "pmtiles" => Box::new(pmtiles::PmTiles::new(MappedFile::open(path)?)?),
        "mbtiles" => Box::new(mbtiles::MbTiles::open(path)?),
        "versatiles" => Box::new(versatiles::VersaTiles::new(MappedFile::open(path)?)?),
        _ => bail!("unknown type of the archive {}", path.display()),
    };
    Ok(archive)
}

#[derive(Clone)]
pub(crate) struct MappedFile(Arc<Mmap>);

struct MappedSlice {
    file: Arc<Mmap>,
    range: Range<usize>,
}

impl AsRef<[u8]> for MappedSlice {
    fn as_ref(&self) -> &[u8] {
        &self.file[self.range.clone()]
    }
}

impl MappedFile {
    fn open(path: &Path) -> Result<Self> {
        let file = File::open(path).with_context(|| format!("can't open {}", path.display()))?;
        // SAFETY: archives are immutable, updates create new files and replace links.
        let map = unsafe { Mmap::map(&file)? };
        #[cfg(unix)]
        map.advise(memmap2::Advice::Random)?;
        Ok(Self(Arc::new(map)))
    }

    fn range(&self, offset: u64, len: u64) -> Result<Range<usize>> {
        let end = offset.checked_add(len).context("wrong offset")?;
        ensure!(end <= self.0.len() as u64, "offset is out of the file");
        Ok(offset as usize..end as usize)
    }

    fn slice(&self, offset: u64, len: u64) -> Result<&[u8]> {
        Ok(&self.0[self.range(offset, len)?])
    }

    /// There is no copy, the result refers to the mapped memory.
    fn bytes(&self, offset: u64, len: u64) -> Result<Bytes> {
        let range = self.range(offset, len)?;
        Ok(Bytes::from_owner(MappedSlice { file: self.0.clone(), range }))
    }
}

fn parse_json(data: &[u8]) -> Result<Map<String, Value>> {
    if data.is_empty() {
        return Ok(Map::new());
    }
    serde_json::from_slice(data).context("wrong metadata")
}
