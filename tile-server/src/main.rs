mod archive;
mod config;
mod metrics;
mod server;
mod source;
#[cfg(test)]
mod tests;

use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::pin::pin;
use std::sync::Arc;
use std::time::Duration;

use anyhow::{ensure, Context, Result};
use axum::Router;
use clap::{Parser, Subcommand};
use hyper_util::rt::{TokioExecutor, TokioIo, TokioTimer};
use hyper_util::server::conn::auto::Builder;
use hyper_util::server::graceful::GracefulShutdown;
use hyper_util::service::TowerToHyperService;
use socket2::{Domain, Protocol, Socket, Type};
use tokio::net::{TcpListener, TcpStream};
use tokio::signal::unix::{signal, SignalKind};
use tokio::sync::watch;
use tokio_rustls::rustls::crypto::aws_lc_rs::default_provider;
use tokio_rustls::rustls::ServerConfig;
use tokio_rustls::TlsAcceptor;
use tracing::{debug, info, warn};

use crate::archive::TileId;
use crate::config::{Config, Tls};
use crate::server::{admin_router, public_router, reload_sources, App};
use crate::source::Store;

#[global_allocator]
static ALLOCATOR: mimalloc::MiMalloc = mimalloc::MiMalloc;

const BACKLOG: i32 = 65535;
const HEADERS_TIMEOUT: Duration = Duration::from_secs(10);
const TLS_TIMEOUT: Duration = Duration::from_secs(10);
const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(20);

#[derive(Parser)]
#[command(version, about)]
struct Args {
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Runs the server. SIGHUP opens updated archives.
    Serve {
        #[arg(short, long, default_value = "config.toml")]
        config: PathBuf,
    },
    /// Checks that an archive can be used, the exit code is not 0 for wrong archives.
    Check {
        archive: PathBuf,
        /// These tiles should exist, e.g. 14/13387/7149.
        #[arg(long)]
        tile: Vec<String>,
    },
}

fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::try_from_default_env().unwrap_or_else(|_| "info".into()))
        .init();
    match Args::parse().command {
        Command::Check { archive, tile } => check(&archive, &tile),
        Command::Serve { config } => {
            let config = Config::load(&config)?;
            let mut runtime = tokio::runtime::Builder::new_multi_thread();
            if let Some(threads) = config.threads {
                runtime.worker_threads(threads);
            }
            runtime.enable_all().build()?.block_on(serve(config))
        }
    }
}

fn check(path: &Path, tiles: &[String]) -> Result<()> {
    let archive = archive::open(path)?;
    let metadata = archive.metadata();
    println!("zoom levels: {}-{}", metadata.min_zoom, metadata.max_zoom);
    println!("bounds: {:?}", metadata.bounds);
    println!("encoding: {}", metadata.encoding.name());
    for name in tiles {
        let numbers: Vec<u32> = name.split('/').map(str::parse).collect::<Result<_, _>>().context("wrong tile")?;
        ensure!(numbers.len() == 3, "wrong tile {name}");
        let id = TileId::new(numbers[0].try_into()?, numbers[1], numbers[2]).context("wrong tile")?;
        let data = archive.get(id)?.with_context(|| format!("there is no tile {name}"))?;
        let size = metadata.encoding.decompress(&data)?.len();
        ensure!(size > 0, "the tile {name} is empty");
        println!("{name}: {} bytes, {size} decompressed", data.len());
    }
    Ok(())
}

async fn serve(config: Config) -> Result<()> {
    let tls = config.tls.as_ref().map(load_tls).transpose()?;
    let app = Arc::new(App { store: Store::new(config.cache_mb), config });

    let admin = TcpListener::bind(app.config.admin_listen).await?;
    info!("admin address: {}", admin.local_addr()?);
    let admin_task = tokio::spawn({
        let router = admin_router(app.clone());
        async move { axum::serve(admin, router).await }
    });

    // The balancer checks /ready while the cache is being filled.
    reload_sources(app.clone()).await?;

    let (stop_sender, stop) = watch::channel(());
    let router = public_router(app.clone());
    // Every listener has its own queue of connections in the kernel.
    let listeners = tokio::runtime::Handle::current().metrics().num_workers();
    let mut tasks = Vec::new();
    for _ in 0..listeners {
        let listener = listen(app.config.listen)?;
        tasks.push(tokio::spawn(accept(listener, router.clone(), tls.clone(), stop.clone())));
    }
    drop(stop);
    info!(listeners, "listening on {}", app.config.listen);

    let mut hangup = signal(SignalKind::hangup())?;
    let mut terminate = signal(SignalKind::terminate())?;
    loop {
        tokio::select! {
            _ = hangup.recv() => {
                // Errors are logged, previous archives are still used.
                let _ = reload_sources(app.clone()).await;
            }
            _ = terminate.recv() => break,
            _ = tokio::signal::ctrl_c() => break,
        }
    }
    info!("stopping");
    drop(stop_sender);
    for task in tasks {
        task.await?;
    }
    admin_task.abort();
    Ok(())
}

fn listen(address: SocketAddr) -> Result<TcpListener> {
    let socket = Socket::new(Domain::for_address(address), Type::STREAM, Some(Protocol::TCP))?;
    socket.set_reuse_address(true)?;
    socket.set_reuse_port(true)?;
    socket.set_nonblocking(true)?;
    socket.bind(&address.into()).with_context(|| format!("can't listen on {address}"))?;
    socket.listen(BACKLOG)?;
    Ok(TcpListener::from_std(socket.into())?)
}

async fn accept(listener: TcpListener, router: Router, tls: Option<TlsAcceptor>, mut stop: watch::Receiver<()>) {
    let connections = GracefulShutdown::new();
    loop {
        let stream = tokio::select! {
            result = listener.accept() => match result {
                Ok((stream, _)) => stream,
                Err(e) => {
                    // E.g. there are too many open files.
                    warn!("can't accept a connection: {e}");
                    tokio::time::sleep(Duration::from_millis(100)).await;
                    continue;
                }
            },
            _ = stop.changed() => break,
        };
        let _ = stream.set_nodelay(true);
        let watcher = connections.watcher();
        tokio::spawn(handle_connection(stream, router.clone(), tls.clone(), watcher));
    }
    drop(listener);
    if tokio::time::timeout(SHUTDOWN_TIMEOUT, connections.shutdown()).await.is_err() {
        warn!("some connections are interrupted");
    }
}

async fn handle_connection(
    stream: TcpStream,
    router: Router,
    tls: Option<TlsAcceptor>,
    watcher: hyper_util::server::graceful::Watcher,
) {
    let mut builder = Builder::new(TokioExecutor::new());
    builder.http1().timer(TokioTimer::new()).header_read_timeout(HEADERS_TIMEOUT);
    builder.http2().timer(TokioTimer::new()).max_concurrent_streams(256).keep_alive_interval(Duration::from_secs(30));
    let service = TowerToHyperService::new(router);
    let result = match tls {
        Some(tls) => match tokio::time::timeout(TLS_TIMEOUT, tls.accept(stream)).await {
            Ok(Ok(stream)) => {
                let connection = builder.serve_connection(TokioIo::new(stream), service).into_owned();
                pin!(watcher.watch(connection)).await
            }
            Ok(Err(e)) => return debug!("wrong TLS connection: {e}"),
            Err(_) => return debug!("TLS timeout"),
        },
        None => {
            let connection = builder.serve_connection(TokioIo::new(stream), service).into_owned();
            pin!(watcher.watch(connection)).await
        }
    };
    if let Err(e) = result {
        debug!("connection error: {e}");
    }
}

fn load_tls(config: &Tls) -> Result<TlsAcceptor> {
    let read = |path: &Path| std::fs::read(path).with_context(|| format!("can't read {}", path.display()));
    let certificates = rustls_pemfile::certs(&mut read(&config.cert)?.as_slice()).collect::<Result<_, _>>()?;
    let key = rustls_pemfile::private_key(&mut read(&config.key)?.as_slice())?.context("there is no private key")?;
    let mut server = ServerConfig::builder_with_provider(Arc::new(default_provider()))
        .with_safe_default_protocol_versions()?
        .with_no_client_auth()
        .with_single_cert(certificates, key)?;
    server.alpn_protocols = vec![b"h2".to_vec(), b"http/1.1".to_vec()];
    Ok(TlsAcceptor::from(Arc::new(server)))
}
