use std::sync::atomic::AtomicU64;
use std::time::Duration;

use prometheus_client::encoding::{text, EncodeLabelSet};
use prometheus_client::metrics::counter::Counter;
use prometheus_client::metrics::family::Family;
use prometheus_client::metrics::gauge::Gauge;
use prometheus_client::metrics::histogram::{exponential_buckets, Histogram};
use prometheus_client::registry::Registry;

#[derive(Clone, Debug, PartialEq, Eq, Hash, EncodeLabelSet)]
struct StatusLabel {
    status: u16,
}

pub struct Metrics {
    registry: Registry,
    responses: Family<StatusLabel, Counter>,
    bytes: Counter,
    duration: Histogram,
    pub cache_hits: Counter,
    pub cache_misses: Counter,
    cache_bytes: Gauge<i64>,
    pub reloads: Counter<u64, AtomicU64>,
    pub reload_errors: Counter,
}

impl Default for Metrics {
    fn default() -> Self {
        let mut registry = Registry::with_prefix("tile_server");
        let responses = Family::default();
        registry.register("tile_responses", "Responses for tiles", responses.clone());
        let bytes = Counter::default();
        registry.register("tile_bytes", "Sent bytes of tiles", bytes.clone());
        let duration = Histogram::new(exponential_buckets(0.00001, 4.0, 10));
        registry.register("tile_duration_seconds", "Time of preparing a response", duration.clone());
        let cache_hits = Counter::default();
        registry.register("cache_hits", "Tiles from the memory", cache_hits.clone());
        let cache_misses = Counter::default();
        registry.register("cache_misses", "Tiles from archives", cache_misses.clone());
        let cache_bytes = Gauge::default();
        registry.register("cache_bytes", "Size of the cache", cache_bytes.clone());
        let reloads = Counter::default();
        registry.register("reloads", "Successful updates of archives", reloads.clone());
        let reload_errors = Counter::default();
        registry.register("reload_errors", "Failed updates of archives", reload_errors.clone());
        Self { registry, responses, bytes, duration, cache_hits, cache_misses, cache_bytes, reloads, reload_errors }
    }
}

impl Metrics {
    pub fn add_response(&self, status: u16, bytes: u64, duration: Duration) {
        self.responses.get_or_create(&StatusLabel { status }).inc();
        self.bytes.inc_by(bytes);
        self.duration.observe(duration.as_secs_f64());
    }

    pub fn encode(&self, cache_bytes: u64) -> String {
        self.cache_bytes.set(cache_bytes as i64);
        let mut res = String::new();
        text::encode(&mut res, &self.registry).expect("a string is always writable");
        res
    }
}
