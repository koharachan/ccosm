use std::sync::Arc;
use std::time::Instant;

use axum::body::Body;
use axum::extract::{Path, State};
use axum::http::header::{self, HeaderMap, HeaderName, HeaderValue};
use axum::http::{StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde_json::json;
use tower_http::cors::CorsLayer;
use tower_http::services::ServeDir;
use tower_http::set_header::SetResponseHeaderLayer;
use tracing::error;

use crate::archive::{Encoding, TileId};
use crate::config::Config;
use crate::source::{Source, Store, Tile};

/// Addresses with versions always have the same data.
const IMMUTABLE: HeaderValue = HeaderValue::from_static("public, max-age=31536000, immutable");
const TEMPORARY: HeaderValue = HeaderValue::from_static("public, max-age=3600, stale-while-revalidate=86400");
const REVALIDATED: HeaderValue = HeaderValue::from_static("public, max-age=60, stale-while-revalidate=3600");
const VECTOR_TILE: HeaderValue = HeaderValue::from_static("application/vnd.mapbox-vector-tile");

pub struct App {
    pub store: Store,
    pub config: Config,
}

pub fn public_router(app: Arc<App>) -> Router {
    let assets = app.config.assets.clone();
    let mut router = Router::new()
        .route("/", get(index))
        .route("/{source}", get(tile_json))
        .route("/{source}/{z}/{x}/{y}", get(tile))
        .route("/{source}/v/{version}/{z}/{x}/{y}", get(versioned_tile))
        .with_state(app);
    if let Some(assets) = assets {
        let mut files = Router::new();
        for name in ["fonts", "sprites", "styles"] {
            let directory = ServeDir::new(assets.join(name)).precompressed_br().precompressed_gzip();
            files = files.nest_service(&format!("/{name}"), directory);
        }
        router = router.merge(files.layer(SetResponseHeaderLayer::if_not_present(header::CACHE_CONTROL, TEMPORARY)));
    }
    router.layer(CorsLayer::permissive().expose_headers([header::ETAG]))
}

pub fn admin_router(app: Arc<App>) -> Router {
    Router::new()
        .route("/health", get(|| async { "ok" }))
        .route("/ready", get(ready))
        .route("/metrics", get(metrics))
        .route("/reload", post(reload))
        .with_state(app)
}

async fn index(State(app): State<Arc<App>>, uri: Uri, headers: HeaderMap) -> Response {
    let url = public_url(&app, &uri, &headers);
    let sources: Vec<_> = app.config.sources.keys().map(|name| format!("{url}/{name}.json")).collect();
    Json(json!({ "sources": sources })).into_response()
}

async fn tile_json(State(app): State<Arc<App>>, Path(file): Path<String>, uri: Uri, headers: HeaderMap) -> Response {
    let name = file.strip_suffix(".json").unwrap_or(&file);
    let Some(source) = app.store.source(name) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let url = format!("{}/{name}", public_url(&app, &uri, &headers));
    ([(header::CACHE_CONTROL, REVALIDATED)], Json(source.tile_json(&url))).into_response()
}

fn public_url(app: &App, uri: &Uri, headers: &HeaderMap) -> String {
    if let Some(url) = &app.config.public_url {
        return url.trim_end_matches('/').to_owned();
    }
    let get = |name: HeaderName| headers.get(name).and_then(|v| v.to_str().ok());
    let default_scheme = if app.config.tls.is_some() { "https" } else { "http" };
    let scheme = get(HeaderName::from_static("x-forwarded-proto")).unwrap_or(default_scheme);
    // There is no Host header in HTTP/2.
    let host = get(header::HOST).or(uri.authority().map(|a| a.as_str())).unwrap_or("localhost");
    format!("{scheme}://{host}")
}

async fn tile(
    State(app): State<Arc<App>>,
    Path((name, z, x, y)): Path<(String, u8, u32, String)>,
    headers: HeaderMap,
) -> Response {
    get_tile(app, name, None, (z, x, y), headers).await
}

async fn versioned_tile(
    State(app): State<Arc<App>>,
    Path((name, version, z, x, y)): Path<(String, String, u8, u32, String)>,
    headers: HeaderMap,
) -> Response {
    get_tile(app, name, Some(version), (z, x, y), headers).await
}

async fn get_tile(
    app: Arc<App>,
    name: String,
    version: Option<String>,
    (z, x, y): (u8, u32, String),
    headers: HeaderMap,
) -> Response {
    let start = Instant::now();
    let y = y.strip_suffix(".pbf").or(y.strip_suffix(".mvt")).unwrap_or(&y);
    let id = y.parse().ok().and_then(|y| TileId::new(z, x, y));
    let (Some(source), Some(id)) = (app.store.source(&name), id) else {
        app.store.metrics.add_response(404, 0, start.elapsed());
        return StatusCode::NOT_FOUND.into_response();
    };

    // Clients with an old version get new tiles, but they should not keep them for the old address.
    let is_immutable = version.is_some_and(|v| v == source.version);
    let accepted = AcceptedEncodings::new(&headers);
    let result = match app.store.cached(&source, id, |e| accepted.has(e)) {
        Some(tile) => {
            app.store.metrics.cache_hits.inc();
            Ok(tile)
        }
        None => {
            app.store.metrics.cache_misses.inc();
            load_tile(app.clone(), source, id, accepted).await
        }
    };
    let (response, size) = match result {
        Ok((tile, encoding)) => make_response(tile, encoding, is_immutable, &headers),
        Err(e) => {
            error!("can't read {name} {id:?}: {e:#}");
            (StatusCode::INTERNAL_SERVER_ERROR.into_response(), 0)
        }
    };
    app.store.metrics.add_response(response.status().as_u16(), size, start.elapsed());
    response
}

async fn load_tile(
    app: Arc<App>,
    source: Arc<Source>,
    id: TileId,
    accepted: AcceptedEncodings,
) -> anyhow::Result<(Option<Tile>, Encoding)> {
    tokio::task::spawn_blocking(move || app.store.load(&source, id, |e| accepted.has(e))).await?
}

fn make_response(tile: Option<Tile>, encoding: Encoding, is_immutable: bool, headers: &HeaderMap) -> (Response, u64) {
    let cache_control = if is_immutable { IMMUTABLE } else { TEMPORARY };
    let vary = HeaderValue::from_name(header::ACCEPT_ENCODING);
    let Some(tile) = tile else {
        // There is nothing in the area, clients should not draw a tile of a previous zoom level instead.
        return ((StatusCode::NO_CONTENT, [(header::CACHE_CONTROL, cache_control)]).into_response(), 0);
    };

    let common = [(header::CACHE_CONTROL, cache_control), (header::VARY, vary), (header::ETAG, tile.etag.clone())];
    if is_not_modified(headers, &tile.etag) {
        return ((StatusCode::NOT_MODIFIED, common).into_response(), 0);
    }
    let size = tile.data.len() as u64;
    let mut response = (common, Body::from(tile.data)).into_response();
    response.headers_mut().insert(header::CONTENT_TYPE, VECTOR_TILE);
    response.headers_mut().insert(header::CONTENT_LENGTH, size.into());
    if encoding != Encoding::Identity {
        response.headers_mut().insert(header::CONTENT_ENCODING, HeaderValue::from_static(encoding.name()));
    }
    (response, size)
}

fn is_not_modified(headers: &HeaderMap, etag: &HeaderValue) -> bool {
    let Some(value) = headers.get(header::IF_NONE_MATCH).and_then(|v| v.to_str().ok()) else {
        return false;
    };
    value.split(',').map(|v| v.trim().trim_start_matches("W/")).any(|v| v == "*" || v.as_bytes() == etag.as_bytes())
}

#[derive(Clone, Copy, Default)]
struct AcceptedEncodings {
    gzip: bool,
    brotli: bool,
    zstd: bool,
}

impl AcceptedEncodings {
    fn new(headers: &HeaderMap) -> Self {
        let mut res = Self::default();
        for value in headers.get_all(header::ACCEPT_ENCODING).iter().filter_map(|v| v.to_str().ok()) {
            for item in value.split(',') {
                let mut parts = item.split(';').map(str::trim);
                let name = parts.next().unwrap_or_default();
                let is_disabled = parts.any(|p| p.strip_prefix("q=").and_then(|q| q.parse().ok()) == Some(0.0));
                match name {
                    "gzip" | "x-gzip" => res.gzip = !is_disabled,
                    "br" => res.brotli = !is_disabled,
                    "zstd" => res.zstd = !is_disabled,
                    _ => {}
                }
            }
        }
        res
    }

    fn has(self, encoding: Encoding) -> bool {
        match encoding {
            Encoding::Identity => true,
            Encoding::Gzip => self.gzip,
            Encoding::Brotli => self.brotli,
            Encoding::Zstd => self.zstd,
        }
    }
}

async fn ready(State(app): State<Arc<App>>) -> StatusCode {
    if app.store.is_ready() {
        StatusCode::OK
    } else {
        StatusCode::SERVICE_UNAVAILABLE
    }
}

async fn metrics(State(app): State<Arc<App>>) -> Response {
    let content_type = "application/openmetrics-text; version=1.0.0; charset=utf-8";
    ([(header::CONTENT_TYPE, content_type)], app.store.metrics.encode(app.store.cache_weight())).into_response()
}

async fn reload(State(app): State<Arc<App>>) -> Response {
    match reload_sources(app).await {
        Ok(()) => "ok\n".into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, format!("{e:#}\n")).into_response(),
    }
}

pub async fn reload_sources(app: Arc<App>) -> anyhow::Result<()> {
    let result = tokio::task::spawn_blocking({
        let app = app.clone();
        move || app.store.reload(&app.config)
    })
    .await?;
    match &result {
        Ok(()) => app.store.metrics.reloads.inc(),
        Err(e) => {
            error!("can't reload: {e:#}");
            app.store.metrics.reload_errors.inc()
        }
    };
    result
}
