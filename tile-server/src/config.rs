use std::collections::BTreeMap;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};

use anyhow::{ensure, Context, Result};
use serde::Deserialize;

use crate::archive::Bounds;

#[derive(Clone, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Config {
    #[serde(default = "default_listen")]
    pub listen: SocketAddr,
    /// Metrics, health checks and updates. It should not be available from the Internet.
    #[serde(default = "default_admin_listen")]
    pub admin_listen: SocketAddr,
    /// It's used in TileJSON, the Host header is used by default.
    pub public_url: Option<String>,
    /// All CPU threads by default.
    pub threads: Option<usize>,
    /// Memory for prepared tiles. Mapped files are additionally cached by the system.
    #[serde(default = "default_cache")]
    pub cache_mb: u64,
    /// The directory with styles, fonts and sprites.
    pub assets: Option<PathBuf>,
    pub tls: Option<Tls>,
    pub sources: BTreeMap<String, Source>,
    /// Areas which are loaded in the cache before the first requests.
    #[serde(default)]
    pub warm: Vec<Warm>,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Tls {
    pub cert: PathBuf,
    pub key: PathBuf,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Source {
    pub path: PathBuf,
    /// More recent archives of regions. They are used for tiles which are completely inside of the bounds.
    #[serde(default)]
    pub overlays: Vec<Overlay>,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Overlay {
    pub path: PathBuf,
    pub bounds: Bounds,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Warm {
    pub source: String,
    pub bounds: Bounds,
    pub min_zoom: u8,
    pub max_zoom: u8,
}

fn default_listen() -> SocketAddr {
    ([0, 0, 0, 0], 8080).into()
}

fn default_admin_listen() -> SocketAddr {
    ([127, 0, 0, 1], 9090).into()
}

fn default_cache() -> u64 {
    512
}

impl Config {
    pub fn load(path: &Path) -> Result<Self> {
        let text = std::fs::read_to_string(path).with_context(|| format!("can't read {}", path.display()))?;
        let config: Self = toml::from_str(&text).with_context(|| format!("wrong {}", path.display()))?;
        config.check()?;
        Ok(config)
    }

    fn check(&self) -> Result<()> {
        ensure!(!self.sources.is_empty(), "there are no sources");
        for name in self.sources.keys() {
            let reserved = ["fonts", "sprites", "styles"].contains(&name.as_str());
            let valid = name.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_');
            ensure!(!name.is_empty() && valid && !reserved, "wrong name of the source: {name}");
        }
        for warm in &self.warm {
            ensure!(self.sources.contains_key(&warm.source), "unknown source: {}", warm.source);
            ensure!(warm.min_zoom <= warm.max_zoom && warm.max_zoom < 32, "wrong zoom levels");
        }
        Ok(())
    }
}
