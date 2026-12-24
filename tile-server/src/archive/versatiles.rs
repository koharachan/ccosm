//! https://github.com/versatiles-org/versatiles-spec/blob/main/v02/container.md

use std::collections::HashMap;
use std::sync::Arc;

use anyhow::{bail, ensure, Context, Result};
use bytes::Bytes;
use quick_cache::sync::Cache;

use super::{parse_json, Archive, Encoding, MappedFile, Metadata, TileId};

const HEADER_SIZE: u64 = 66;
const MAGIC: &[u8] = b"versatiles_v02";
const VECTOR_TILES: u8 = 0x20;
const BLOCK_ENTRY_SIZE: usize = 33;
const TILE_ENTRY_SIZE: usize = 12;
/// An index of a full block takes 768 KB.
const INDEXES_IN_CACHE: usize = 4096;

#[derive(Clone, Copy, Debug)]
struct Block {
    /// Inclusive columns and rows in the block.
    min: (u8, u8),
    max: (u8, u8),
    offset: u64,
    tiles_length: u64,
    index_length: u32,
}

type TileRange = (u64, u32);

pub struct VersaTiles {
    file: MappedFile,
    metadata: Metadata,
    blocks: HashMap<(u8, u32, u32), Block>,
    indexes: Cache<u64, Arc<[TileRange]>>,
}

impl VersaTiles {
    pub(super) fn new(file: MappedFile) -> Result<Self> {
        let header = file.slice(0, HEADER_SIZE)?;
        ensure!(header.starts_with(MAGIC), "it's not a VersaTiles v2 archive");
        ensure!(header[14] == VECTOR_TILES, "only vector tiles are supported");
        let encoding = match header[15] {
            0 => Encoding::Identity,
            1 => Encoding::Gzip,
            2 => Encoding::Brotli,
            value => bail!("unknown compression {value}"),
        };
        let degrees_at = |pos: usize| f64::from(u32_at(header, pos) as i32) / 1e7;
        let json = parse_json(&encoding.decompress(file.slice(u64_at(header, 34), u64_at(header, 42))?)?)?;
        let index = Encoding::Brotli.decompress(file.slice(u64_at(header, 50), u64_at(header, 58))?)?;
        ensure!(index.len() % BLOCK_ENTRY_SIZE == 0, "wrong size of the block index");
        let blocks = index
            .chunks_exact(BLOCK_ENTRY_SIZE)
            .map(|e| {
                let block = Block {
                    min: (e[9], e[10]),
                    max: (e[11], e[12]),
                    offset: u64_at(e, 13),
                    tiles_length: u64_at(e, 21),
                    index_length: u32_at(e, 29),
                };
                ensure!(block.min.0 <= block.max.0 && block.min.1 <= block.max.1, "wrong block");
                Ok(((e[0], u32_at(e, 1), u32_at(e, 5)), block))
            })
            .collect::<Result<_>>()?;

        let metadata = Metadata {
            encoding,
            min_zoom: header[16],
            max_zoom: header[17],
            bounds: [degrees_at(18), degrees_at(22), degrees_at(26), degrees_at(30)],
            json,
        };
        Ok(Self { metadata, blocks, indexes: Cache::new(INDEXES_IN_CACHE), file })
    }

    fn index(&self, block: Block) -> Result<Arc<[TileRange]>> {
        self.indexes.get_or_insert_with(&block.offset, || {
            let offset = block.offset.checked_add(block.tiles_length).context("wrong offset")?;
            let data = Encoding::Brotli.decompress(self.file.slice(offset, block.index_length.into())?)?;
            Ok(data.chunks_exact(TILE_ENTRY_SIZE).map(|e| (u64_at(e, 0), u32_at(e, 8))).collect())
        })
    }
}

impl Archive for VersaTiles {
    fn metadata(&self) -> &Metadata {
        &self.metadata
    }

    fn get(&self, id: TileId) -> Result<Option<Bytes>> {
        let Some(&block) = self.blocks.get(&(id.z, id.x >> 8, id.y >> 8)) else {
            return Ok(None);
        };
        let (x, y) = (id.x as u8, id.y as u8);
        if x < block.min.0 || x > block.max.0 || y < block.min.1 || y > block.max.1 {
            return Ok(None);
        }
        let columns = usize::from(block.max.0 - block.min.0) + 1;
        let pos = usize::from(y - block.min.1) * columns + usize::from(x - block.min.0);
        let (offset, length) = *self.index(block)?.get(pos).context("wrong size of a tile index")?;
        if length == 0 {
            return Ok(None);
        }
        let offset = block.offset.checked_add(offset).context("wrong offset")?;
        Ok(Some(self.file.bytes(offset, length.into())?))
    }
}

fn u32_at(data: &[u8], pos: usize) -> u32 {
    u32::from_be_bytes(data[pos..pos + 4].try_into().unwrap())
}

fn u64_at(data: &[u8], pos: usize) -> u64 {
    u64::from_be_bytes(data[pos..pos + 8].try_into().unwrap())
}
