# tile-server

自建矢量瓦片服务端：用 Rust 实现，读取 PMTiles、MBTiles 或 VersaTiles 文件，供本 App 的“在线地图”和 MapLibre 客户端使用。

在 App 中使用：设置 → 地图外观 → 在线地图来源 → 自定义服务器，填写 `https://你的域名/planet.json`，然后在地图的图层菜单里打开“在线地图”。

## 目录

| 路径 | 内容 |
|---|---|
| `src/` | 服务端和压测工具 `tile-bench` |
| `config.example.toml` | 16 核、120 GB 内存服务器的配置 |
| `pipeline/` | OSM 数据更新、瓦片生成、切换和回滚 |
| `styles/` | 日间和夜间样式、字体和图标的生成脚本 |
| `deploy/` | systemd、Docker 和 sysctl 配置 |

## 工作方式

- **读取：** PMTiles 和 VersaTiles 用 `mmap` 读取。瓦片按文件里的压缩格式（gzip、Brotli 或 zstd）直接发送，不复制也不解压。MBTiles 由 SQLite 读取，每个瓦片会复制一次。
- **压缩协商：** 客户端不支持文件里的格式时，改为 gzip 或不压缩，结果也会缓存。
- **缓存：** 按字节数限制的分片缓存（`quick_cache`），常用瓦片不会被一次性请求挤出。每个分片有自己的读写锁，所以它不是完全无锁的。mmap 文件的 `Bytes` 只引用映射，热数据是否在内存由系统页缓存决定，因此要给页缓存留出内存。
- **预热：** 启动和更新时按 `warm` 配置读取全球低级别和中国区瓦片，用到缓存的 90% 时停止。
- **热切换：** 收到 `SIGHUP` 或 `POST /reload` 后先打开所有新文件并预热，再原子替换。任何一个文件有问题时继续使用旧文件。正在处理的请求不受影响。
- **HTTP 缓存：** TileJSON 里的瓦片地址带版本号，可以永久缓存；更新后地址随之改变。不带版本号的地址缓存 1 小时。所有瓦片都有 ETag。
- **协议：** HTTP/1.1 和 HTTP/2。配置 `[tls]` 后客户端会自动协商 HTTP/2。证书更新后需要重启服务。

| 地址 | 说明 |
|---|---|
| `/{来源}.json` | TileJSON |
| `/{来源}/{z}/{x}/{y}` | 瓦片，可以带 `.pbf` 或 `.mvt`。没有数据时返回 204 |
| `/styles/`、`/fonts/`、`/sprites/` | `assets` 目录中的文件 |
| 管理端口 `/health`、`/ready` | 进程存活；瓦片已可用 |
| 管理端口 `/metrics` | Prometheus 指标 |
| 管理端口 `POST /reload` | 重新打开瓦片文件 |

## 本地运行

```bash
cargo test
cargo build --release
./target/release/tile-server check planet.pmtiles --tile 14/13387/7149

cat > config.toml <<'EOF'
listen = "0.0.0.0:8080"
[sources.planet]
path = "planet.pmtiles"
EOF
./target/release/tile-server serve
```

## 部署

以下步骤针对 EPYC 4585PX、120 GB 内存、8 TB 硬盘的服务器。

1. 编译：`RUSTFLAGS="-C target-cpu=native" cargo build --release --locked`，把 `tile-server` 复制到 `/usr/local/bin/`，把本目录复制到 `/opt/tile-server/`。
2. 建立用户和目录：`useradd --system tiles && install -d -o tiles -g tiles /srv/tiles`。
3. 把 `config.example.toml` 复制到 `/etc/tile-server/config.toml` 并修改域名和证书。
4. 安装 Java 25、`osmium-tool` 和 `pip install osmium`，把 [Planetiler](https://github.com/onthegomap/planetiler/releases) 放到 `/srv/tiles/bin/planetiler.jar`。
5. 以 `tiles` 用户先后运行 `pipeline/update.sh planet` 和 `pipeline/update.sh china`。首次运行时服务还没有启动，用 `RELOAD_URL=file:///dev/null` 跳过通知。
6. 复制 `deploy/` 中的 systemd 文件和 sysctl 配置，然后运行：

```bash
sysctl --load /etc/sysctl.d/90-tile-server.conf
systemctl daemon-reload
systemctl enable --now tile-server tile-update-china.timer tile-update-planet.timer
```

使用 Docker 时，在 `deploy/` 中准备好 `config.toml`，运行 `docker compose up -d --build`。

### 内存分配

| 用途 | 大小 |
|---|---|
| 瓦片缓存 `cache_mb` | 72 GB，可以在 64–96 GB 之间调整 |
| 更新时的 Planetiler（`JAVA_MEMORY`） | 24 GB |
| 系统页缓存和其他程序 | 其余部分 |

把缓存调到 96 GB 时，应把 `JAVA_MEMORY` 降到 12 GB 左右，或者在另一台机器上生成瓦片，并同时提高 systemd 的 `MemoryHigh`。

## 更新瓦片

| 文件 | 频率 | 用途 |
|---|---|---|
| `china.pmtiles` | 每天 | 完全位于中国区范围内的瓦片 |
| `planet.pmtiles` | 每周 | 其余瓦片 |

- OSM 数据由 `pyosmium-up-to-date` 增量更新。**Planetiler 不能只更新部分瓦片**，所以每次都会重新生成整个文件。
- 中国区数据从全球文件中按范围截取，不使用按国界截取的数据，所以边境瓦片也是完整的。
- 新文件通过 `tile-server check` 后才会切换。默认保留 14 个历史快照，可用 `KEEP_SNAPSHOTS` 修改。
- 回滚：`pipeline/rollback.sh china` 列出快照，`pipeline/rollback.sh china 20261224-180000.pmtiles` 切换。下一次定时更新会再次换成新数据。

## 样式

`styles/day.json` 和 `styles/night.json` 供 MapLibre 使用，地名优先显示中文。App 使用自己的样式，不需要这些文件。

```bash
styles/assets.sh /srv/tiles/assets
styles/generate.py --url https://tiles.example.com --source planet --output /srv/tiles/assets/styles
```

## 压测

```bash
./target/release/tile-bench http://127.0.0.1:8080/planet --connections 256 --seconds 30
```

以下是在开发用的 2 核、8 GB 内存虚拟机上的结果。服务端和压测工具在同一台机器上，香港地区 6–14 级瓦片，64 个连接，平均每个瓦片 21 KB，全部命中缓存：

| 协议 | 每秒请求 | 流量 | p50 | p99 |
|---|---|---|---|---|
| HTTP/1.1 | 27,862 | 584 MB/s | 2.0 ms | 6.0 ms |
| HTTP/2（无 TLS） | 18,702 | 394 MB/s | 2.9 ms | 8.9 ms |

**没有在 EPYC 4585PX 上测过**，请在目标服务器上运行同一工具确认。瓦片平均 21 KB，10 Gbit/s 网卡每秒最多发送约 6 万个瓦片，所以带宽很可能比 CPU 先达到上限。

## 许可和署名

- 瓦片数据来自 OpenStreetMap，使用 ODbL 许可，地图上必须显示“© OpenStreetMap”。
- 瓦片格式来自 OpenMapTiles，结构使用 CC-BY 许可，还需要显示“© OpenMapTiles”。App 选择自定义服务器时会显示这两项。
- 字体 Noto Sans SC 使用 SIL OFL 1.1，图标 Maki 使用 CC0。
- 在中国境内公开提供地图服务需要遵守当地的地图审核和测绘规定，请在上线前自行确认。
