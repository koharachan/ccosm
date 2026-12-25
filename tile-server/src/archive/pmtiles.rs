//! https://github.com/protomaps/PMTiles/blob/main/spec/v3/spec.md

use std::sync::Arc;

use anyhow::{bail, ensure, Context, Result};
use bytes::Bytes;
use quick_cache::sync::Cache;

use super::{parse_json, Archive, Encoding, MappedFile, Metadata, TileId};

const HEADER_SIZE: u64 = 127;
const MAX_DEPTH: usize = 4;
const VECTOR_TILES: u8 = 1;
/// The planet has several thousand leaf directories, all of them can be in the memory.
const DIRECTORIES_IN_CACHE: usize = 16384;

#[derive(Clone, Copy, Debug)]
struct Entry {
    tile_id: u64,
    offset: u64,
    length: u32,
    /// It's 0 for a leaf directory.
    run_length: u32,
}

pub struct PmTiles {
    file: MappedFile,
    metadata: Metadata,
    root: Arc<[Entry]>,
    leaves_offset: u64,
    tiles_offset: u64,
    directory_encoding: Encoding,
    leaves: Cache<u64, Arc<[Entry]>>,
}

impl PmTiles {
    pub(super) fn new(file: MappedFile) -> Result<Self> {
        let header = file.slice(0, HEADER_SIZE)?;
        ensure!(&header[..7] == b"PMTiles" && header[7] == 3, "it's not a PMTiles v3 archive");
        let u64_at = |pos: usize| u64::from_le_bytes(header[pos..pos + 8].try_into().unwrap());
        let degrees_at = |pos: usize| f64::from(i32::from_le_bytes(header[pos..pos + 4].try_into().unwrap())) / 1e7;
        ensure!(header[99] == VECTOR_TILES, "only vector tiles are supported");

        let directory_encoding = parse_encoding(header[97])?;
        let root = parse_directory(&directory_encoding.decompress(file.slice(u64_at(8), u64_at(16))?)?)?;
        let json = parse_json(&directory_encoding.decompress(file.slice(u64_at(24), u64_at(32))?)?)?;
        let metadata = Metadata {
            encoding: parse_encoding(header[98])?,
            min_zoom: header[100],
            max_zoom: header[101],
            bounds: [degrees_at(102), degrees_at(106), degrees_at(110), degrees_at(114)],
            json,
        };
        Ok(Self {
            metadata,
            root,
            leaves_offset: u64_at(40),
            tiles_offset: u64_at(56),
            directory_encoding,
            leaves: Cache::new(DIRECTORIES_IN_CACHE),
            file,
        })
    }

    fn leaf(&self, entry: Entry) -> Result<Arc<[Entry]>> {
        self.leaves.get_or_insert_with(&entry.offset, || {
            let offset = self.leaves_offset.checked_add(entry.offset).context("wrong offset")?;
            let data = self.file.slice(offset, entry.length.into())?;
            parse_directory(&self.directory_encoding.decompress(data)?)
        })
    }
}

impl Archive for PmTiles {
    fn metadata(&self) -> &Metadata {
        &self.metadata
    }

    fn get(&self, id: TileId) -> Result<Option<Bytes>> {
        let tile_id = to_hilbert(id);
        let mut directory = self.root.clone();
        for _ in 0..MAX_DEPTH {
            let next = directory.partition_point(|e| e.tile_id <= tile_id);
            let Some(entry) = next.checked_sub(1).map(|i| directory[i]) else {
                return Ok(None);
            };
            if entry.run_length == 0 {
                directory = self.leaf(entry)?;
                continue;
            }
            if tile_id - entry.tile_id >= u64::from(entry.run_length) {
                return Ok(None);
            }
            let offset = self.tiles_offset.checked_add(entry.offset).context("wrong offset")?;
            return Ok(Some(self.file.bytes(offset, entry.length.into())?));
        }
        bail!("too many levels of directories")
    }
}

fn parse_encoding(value: u8) -> Result<Encoding> {
    Ok(match value {
        1 => Encoding::Identity,
        2 => Encoding::Gzip,
        3 => Encoding::Brotli,
        4 => Encoding::Zstd,
        _ => bail!("unknown compression {value}"),
    })
}

/// Tiles are ordered by zoom levels and by the Hilbert curve on a level.
fn to_hilbert(id: TileId) -> u64 {
    let base = ((1u64 << (2 * u32::from(id.z))) - 1) / 3;
    let (mut x, mut y) = (u64::from(id.x), u64::from(id.y));
    let mut res = 0;
    for level in (0..id.z).rev() {
        let side = 1u64 << level;
        let rx = u64::from(x & side != 0);
        let ry = u64::from(y & side != 0);
        res += side * side * ((3 * rx) ^ ry);
        if ry == 0 {
            if rx == 1 {
                x = (side - 1).wrapping_sub(x);
                y = (side - 1).wrapping_sub(y);
            }
            std::mem::swap(&mut x, &mut y);
        }
    }
    base + res
}

fn parse_directory(mut data: &[u8]) -> Result<Arc<[Entry]>> {
    let count = read_varint(&mut data)?;
    // Every entry takes at least 4 bytes.
    ensure!(count <= data.len() as u64 / 4, "wrong size of a directory");
    let mut entries = vec![Entry { tile_id: 0, offset: 0, length: 0, run_length: 0 }; count as usize];

    let mut tile_id = 0u64;
    for entry in &mut entries {
        tile_id = tile_id.checked_add(read_varint(&mut data)?).context("wrong tile")?;
        entry.tile_id = tile_id;
    }
    for entry in &mut entries {
        entry.run_length = read_varint(&mut data)?.try_into()?;
    }
    for entry in &mut entries {
        entry.length = read_varint(&mut data)?.try_into()?;
    }
    let mut next_offset = 0u64;
    for (i, entry) in entries.iter_mut().enumerate() {
        let value = read_varint(&mut data)?;
        ensure!(i > 0 || value > 0, "wrong offset");
        entry.offset = if value == 0 { next_offset } else { value - 1 };
        next_offset = entry.offset.checked_add(entry.length.into()).context("wrong offset")?;
    }
    Ok(entries.into())
}

fn read_varint(data: &mut &[u8]) -> Result<u64> {
    let mut res = 0;
    for shift in (0..64).step_by(7) {
        let (&byte, rest) = data.split_first().context("unexpected end of a directory")?;
        *data = rest;
        res |= u64::from(byte & 0x7f) << shift;
        if byte & 0x80 == 0 {
            return Ok(res);
        }
    }
    bail!("wrong number")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hilbert() {
        // Examples from the specification.
        for (z, x, y, id) in [
            (0, 0, 0, 0),
            (1, 0, 0, 1),
            (1, 0, 1, 2),
            (1, 1, 1, 3),
            (1, 1, 0, 4),
            (2, 0, 0, 5),
            (12, 3423, 1763, 19078479),
        ] {
            assert_eq!(to_hilbert(TileId { z, x, y }), id, "{z}/{x}/{y}");
        }
    }

    #[test]
    fn wrong_directories() {
        assert!(parse_directory(&[]).is_err());
        assert!(parse_directory(&[0xff, 0xff, 0xff, 0x7f, 0]).is_err());
        assert!(parse_directory(&[1, 0, 1, 1, 0]).is_err());
        assert!(parse_directory(&[0]).unwrap().is_empty());
    }
}
