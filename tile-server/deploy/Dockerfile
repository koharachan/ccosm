FROM rust:1-slim-bookworm AS build
RUN apt-get update && apt-get install --yes --no-install-recommends build-essential
WORKDIR /src
COPY Cargo.toml Cargo.lock ./
COPY src src
# 可以用 --build-arg CPU=znver5 为 EPYC 4005 系列生成专用指令。
ARG CPU=x86-64-v3
RUN RUSTFLAGS="-C target-cpu=$CPU" cargo build --release --locked

FROM debian:bookworm-slim
RUN useradd --system --uid 10001 tiles
COPY --from=build /src/target/release/tile-server /usr/local/bin/
USER tiles
EXPOSE 8080 9090
ENTRYPOINT ["tile-server"]
CMD ["serve", "--config", "/etc/tile-server/config.toml"]
