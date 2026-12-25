//! Load generator: random tiles of an area are requested by several connections.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use anyhow::{Context, Result};
use bytes::Bytes;
use clap::Parser;
use http_body_util::{BodyExt, Empty};
use hyper::header;
use hyper::Request;
use hyper_util::client::legacy::Client;
use hyper_util::rt::TokioExecutor;

#[derive(Parser)]
struct Args {
    /// E.g. http://127.0.0.1:8080/planet
    url: String,
    #[arg(long, default_value_t = 64)]
    connections: usize,
    #[arg(long, default_value_t = 10)]
    seconds: u64,
    /// West, south, east and north degrees.
    #[arg(long, value_delimiter = ',', default_value = "113.8,22.1,114.5,22.6", allow_hyphen_values = true)]
    bounds: Vec<f64>,
    #[arg(long, default_value_t = 6)]
    min_zoom: u8,
    #[arg(long, default_value_t = 14)]
    max_zoom: u8,
    /// Use HTTP/2 without TLS.
    #[arg(long)]
    http2: bool,
}

/// It's enough for a load generator, see https://prng.di.unimi.it/splitmix64.c
struct Random(u64);

impl Random {
    fn next(&mut self, min: u32, max: u32) -> u32 {
        self.0 = self.0.wrapping_add(0x9e3779b97f4a7c15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xbf58476d1ce4e5b9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94d049bb133111eb);
        min + ((z ^ (z >> 31)) % u64::from(max - min + 1)) as u32
    }
}

fn to_tile(lon: f64, lat: f64, z: u8) -> (u32, u32) {
    let count = f64::from(1u32 << z);
    let sin = lat.to_radians().sin();
    let y = 0.5 - ((1.0 + sin) / (1.0 - sin)).ln() / (4.0 * std::f64::consts::PI);
    (((lon / 360.0 + 0.5) * count) as u32, (y * count) as u32)
}

#[tokio::main]
async fn main() -> Result<()> {
    let args = Arc::new(Args::parse());
    anyhow::ensure!(args.bounds.len() == 4 && args.min_zoom <= args.max_zoom, "wrong area");
    let bytes = Arc::new(AtomicU64::new(0));
    let errors = Arc::new(AtomicU64::new(0));
    let start = Instant::now();
    let end = start + Duration::from_secs(args.seconds);

    let mut tasks = Vec::new();
    for seed in 0..args.connections {
        let (args, bytes, errors) = (args.clone(), bytes.clone(), errors.clone());
        // Every client has its own connection.
        let client = Client::builder(TokioExecutor::new()).http2_only(args.http2).build_http::<Empty<Bytes>>();
        tasks.push(tokio::spawn(async move {
            let mut random = Random(seed as u64);
            let mut times = Vec::new();
            while Instant::now() < end {
                let z = random.next(args.min_zoom.into(), args.max_zoom.into()) as u8;
                let (min_x, min_y) = to_tile(args.bounds[0], args.bounds[3], z);
                let (max_x, max_y) = to_tile(args.bounds[2], args.bounds[1], z);
                let url = format!("{}/{z}/{}/{}", args.url, random.next(min_x, max_x), random.next(min_y, max_y));
                let request = Request::get(url).header(header::ACCEPT_ENCODING, "gzip, br, zstd").body(Empty::new())?;
                let time = Instant::now();
                let response = client.request(request).await.context("can't connect")?;
                if !response.status().is_success() {
                    errors.fetch_add(1, Ordering::Relaxed);
                }
                let size = response.into_body().collect().await?.to_bytes().len();
                times.push(time.elapsed());
                bytes.fetch_add(size as u64, Ordering::Relaxed);
            }
            anyhow::Ok(times)
        }));
    }

    let mut times = Vec::new();
    for task in tasks {
        times.extend(task.await??);
    }
    let elapsed = start.elapsed().as_secs_f64();
    times.sort_unstable();
    anyhow::ensure!(!times.is_empty(), "there are no responses");
    let percentile = |p: f64| times[((times.len() - 1) as f64 * p) as usize];
    println!(
        "requests: {} ({:.0}/s), errors: {}",
        times.len(),
        times.len() as f64 / elapsed,
        errors.load(Ordering::Relaxed)
    );
    println!("traffic: {:.0} MB/s", bytes.load(Ordering::Relaxed) as f64 / elapsed / 1e6);
    println!("latency: p50 {:?}, p99 {:?}, p99.9 {:?}", percentile(0.5), percentile(0.99), percentile(0.999));
    Ok(())
}
