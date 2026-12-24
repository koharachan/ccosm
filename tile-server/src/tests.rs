use std::io::Write;
use std::path::Path;
use std::sync::Arc;

use axum::body::Body;
use axum::http::{header, Request, Response, StatusCode};
use http_body_util::BodyExt;
use tower::ServiceExt;

use crate::archive::{self, gzip, Encoding, TileId};
use crate::config::Config;
use crate::server::{admin_router, public_router, App};
use crate::source::Store;

const CONTENT: &[u8] = b"content of the tile";

fn brotli(data: &[u8]) -> Vec<u8> {
    let mut res = Vec::new();
    brotli::CompressorWriter::new(&mut res, 4096, 5, 20).write_all(data).unwrap();
    res
}

fn varints(values: &[u64]) -> Vec<u8> {
    let mut res = Vec::new();
    for &value in values {
        let mut value = value;
        while value >= 0x80 {
            res.push(value as u8 | 0x80);
            value >>= 7;
        }
        res.push(value as u8);
    }
    res
}

/// Tiles 1/0/0 and 1/0/1 have the same data and are in a leaf directory.
fn write_pmtiles(path: &Path, content: &[u8]) {
    let tile = gzip(content).unwrap();
    let leaf = gzip(&varints(&[1, 1, 2, tile.len() as u64, 1])).unwrap();
    let root = gzip(&varints(&[1, 1, 0, leaf.len() as u64, 1])).unwrap();
    let json = gzip(br#"{"name":"test"}"#).unwrap();

    let mut offset = 127;
    let mut header = b"PMTiles\x03".to_vec();
    for part in [&root, &json, &leaf, &tile] {
        header.extend_from_slice(&(offset as u64).to_le_bytes());
        header.extend_from_slice(&(part.len() as u64).to_le_bytes());
        offset += part.len();
    }
    header.extend_from_slice(&[0; 24]);
    header.extend_from_slice(&[1, 2, 2, 1, 0, 1]);
    for degrees in [-180, -85, 180, 85] {
        header.extend_from_slice(&(degrees * 10_000_000i32).to_le_bytes());
    }
    header.resize(127, 0);
    std::fs::write(path, [header, root, json, leaf, tile].concat()).unwrap();
}

/// There is the only tile 14/13387/7149.
fn write_versatiles(path: &Path) {
    let tile = brotli(CONTENT);
    let json = brotli(br#"{"name":"test"}"#);
    let tile_index = brotli(&[0u64.to_be_bytes().as_slice(), &(tile.len() as u32).to_be_bytes()].concat());

    let json_offset = 66u64;
    let block_offset = json_offset + json.len() as u64;
    let mut block = vec![14];
    block.extend_from_slice(&(13387u32 >> 8).to_be_bytes());
    block.extend_from_slice(&(7149u32 >> 8).to_be_bytes());
    block.extend_from_slice(&[13387u32 as u8, 7149u32 as u8, 13387u32 as u8, 7149u32 as u8]);
    block.extend_from_slice(&block_offset.to_be_bytes());
    block.extend_from_slice(&(tile.len() as u64).to_be_bytes());
    block.extend_from_slice(&(tile_index.len() as u32).to_be_bytes());
    let block_index = brotli(&block);

    let mut header = b"versatiles_v02".to_vec();
    header.extend_from_slice(&[0x20, 2, 14, 14]);
    for degrees in [113, 22, 115, 23] {
        header.extend_from_slice(&(degrees * 10_000_000i32).to_be_bytes());
    }
    let index_offset = block_offset + (tile.len() + tile_index.len()) as u64;
    for value in [json_offset, json.len() as u64, index_offset, block_index.len() as u64] {
        header.extend_from_slice(&value.to_be_bytes());
    }
    std::fs::write(path, [header, json, tile, tile_index, block_index].concat()).unwrap();
}

fn write_mbtiles(path: &Path) {
    let connection = rusqlite::Connection::open(path).unwrap();
    connection
        .execute_batch(
            "CREATE TABLE metadata (name TEXT, value TEXT);
             CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB);
             INSERT INTO metadata VALUES ('format', 'pbf'), ('minzoom', '1'), ('maxzoom', '1'), ('json', '{\"vector_layers\":[]}');",
        )
        .unwrap();
    connection.execute("INSERT INTO tiles VALUES (1, 0, 1, ?1)", [gzip(CONTENT).unwrap()]).unwrap();
}

fn read(path: &Path, z: u8, x: u32, y: u32) -> Option<Vec<u8>> {
    let archive = archive::open(path).unwrap();
    let data = archive.get(TileId::new(z, x, y).unwrap()).unwrap()?;
    Some(archive.metadata().encoding.decompress(&data).unwrap())
}

#[test]
fn archives() {
    let directory = tempfile::tempdir().unwrap();
    let path = directory.path().join("a.pmtiles");
    write_pmtiles(&path, CONTENT);
    assert_eq!(read(&path, 1, 0, 0).unwrap(), CONTENT);
    assert_eq!(read(&path, 1, 0, 1).unwrap(), CONTENT);
    assert_eq!(read(&path, 1, 1, 1), None);
    assert_eq!(read(&path, 0, 0, 0), None);

    let path = directory.path().join("a.versatiles");
    write_versatiles(&path);
    assert_eq!(read(&path, 14, 13387, 7149).unwrap(), CONTENT);
    assert_eq!(read(&path, 14, 13388, 7149), None);
    assert_eq!(read(&path, 13, 0, 0), None);

    let path = directory.path().join("a.mbtiles");
    write_mbtiles(&path);
    assert_eq!(read(&path, 1, 0, 0).unwrap(), CONTENT);
    assert_eq!(read(&path, 1, 0, 1), None);
}

#[test]
fn broken_archives() {
    let directory = tempfile::tempdir().unwrap();
    for (name, write) in
        [("a.pmtiles", (|p: &Path| write_pmtiles(p, CONTENT)) as fn(&Path)), ("a.versatiles", write_versatiles)]
    {
        let path = directory.path().join(name);
        write(&path);
        let data = std::fs::read(&path).unwrap();
        for size in 0..data.len() {
            // The file is not mapped here, because it's a new one.
            let path = directory.path().join(format!("{size}-{name}"));
            std::fs::write(&path, &data[..size]).unwrap();
            // There should be no panic.
            if let Ok(archive) = archive::open(&path) {
                let _ = archive.get(TileId::new(1, 0, 0).unwrap());
                let _ = archive.get(TileId::new(14, 13387, 7149).unwrap());
            }
        }
    }
}

struct Server {
    directory: tempfile::TempDir,
    app: Arc<App>,
}

impl Server {
    fn new() -> Self {
        let directory = tempfile::tempdir().unwrap();
        let path = directory.path().join("a.pmtiles");
        write_pmtiles(&path, CONTENT);
        let text = format!(
            "[sources.map]\npath = {path:?}\n[[warm]]\nsource = \"map\"\nbounds = [-180, -85, 180, 85]\nmin_zoom = 0\nmax_zoom = 1"
        );
        let config: Config = toml::from_str(&text).unwrap();
        let app = Arc::new(App { store: Store::new(16), config });
        app.store.reload(&app.config).unwrap();
        Self { directory, app }
    }

    async fn get(&self, uri: &str, headers: &[(header::HeaderName, &str)]) -> Response<Body> {
        let mut request = Request::get(uri).header(header::HOST, "example.com");
        for (name, value) in headers {
            request = request.header(name, *value);
        }
        public_router(self.app.clone()).oneshot(request.body(Body::empty()).unwrap()).await.unwrap()
    }

    fn version(&self) -> String {
        self.app.store.source("map").unwrap().version.clone()
    }
}

async fn body(response: Response<Body>) -> Vec<u8> {
    response.into_body().collect().await.unwrap().to_bytes().to_vec()
}

#[tokio::test]
async fn tile_responses() {
    let server = Server::new();
    let response = server.get("/map/1/0/0", &[(header::ACCEPT_ENCODING, "br, gzip")]).await;
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(response.headers()[header::CONTENT_ENCODING], "gzip");
    let etag = response.headers()[header::ETAG].to_str().unwrap().to_owned();
    assert_eq!(Encoding::Gzip.decompress(&body(response).await).unwrap(), CONTENT);

    let headers = [(header::ACCEPT_ENCODING, "gzip"), (header::IF_NONE_MATCH, etag.as_str())];
    let response = server.get("/map/1/0/0.pbf", &headers).await;
    assert_eq!(response.status(), StatusCode::NOT_MODIFIED);

    let response = server.get("/map/1/0/0.mvt", &[(header::ACCEPT_ENCODING, "gzip;q=0")]).await;
    assert!(!response.headers().contains_key(header::CONTENT_ENCODING));
    assert_eq!(body(response).await, CONTENT);

    assert_eq!(server.get("/map/1/1/1", &[]).await.status(), StatusCode::NO_CONTENT);
    for uri in ["/map/1/2/0", "/map/40/0/0", "/other/1/0/0", "/map/1/0/x"] {
        assert_eq!(server.get(uri, &[]).await.status(), StatusCode::NOT_FOUND, "{uri}");
    }
}

#[tokio::test]
async fn hot_update() {
    let server = Server::new();
    let old = format!("/map/v/{}/1/0/0", server.version());
    let response = server.get(&old, &[]).await;
    assert!(response.headers()[header::CACHE_CONTROL].to_str().unwrap().contains("immutable"));

    // A wrong file does not stop the server.
    let path = server.directory.path().join("a.pmtiles");
    let next = server.directory.path().join("next");
    std::fs::write(&next, "wrong").unwrap();
    std::fs::rename(&next, &path).unwrap();
    let request = Request::post("/reload").body(Body::empty()).unwrap();
    let response = admin_router(server.app.clone()).oneshot(request).await.unwrap();
    assert_eq!(response.status(), StatusCode::INTERNAL_SERVER_ERROR);
    assert_eq!(body(server.get(&old, &[]).await).await, CONTENT);

    write_pmtiles(&next, b"new content");
    std::fs::rename(&next, &path).unwrap();
    server.app.store.reload(&server.app.config).unwrap();
    let response = server.get(&old, &[]).await;
    assert!(!response.headers()[header::CACHE_CONTROL].to_str().unwrap().contains("immutable"));
    assert_eq!(body(response).await, b"new content");

    let json: serde_json::Value = serde_json::from_slice(&body(server.get("/map.json", &[]).await).await).unwrap();
    assert_eq!(json["tiles"][0], format!("http://example.com/map/v/{}/{{z}}/{{x}}/{{y}}", server.version()));
    assert_eq!(json["name"], "test");

    let request = Request::get("https://http2.example.com:8443/").body(Body::empty()).unwrap();
    let response = public_router(server.app.clone()).oneshot(request).await.unwrap();
    let json: serde_json::Value = serde_json::from_slice(&body(response).await).unwrap();
    assert_eq!(json["sources"][0], "http://http2.example.com:8443/map.json");
}
