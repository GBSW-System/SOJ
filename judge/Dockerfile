FROM debian:trixie-slim AS core

RUN apt-get update && apt-get install -y --no-install-recommends \
        ca-certificates git gcc g++ libseccomp-dev python3-dev python3-venv tini \
    && rm -rf /var/lib/apt/lists/*

RUN git clone --branch v5.0.0 --depth 1 https://github.com/DMOJ/judge-server.git /tmp/dmoj-src \
    && python3 -m venv /opt/dmoj \
    && DMOJ_REDIST=1 /opt/dmoj/bin/pip install --no-cache-dir /tmp/dmoj-src \
    && rm -rf /tmp/dmoj-src

RUN useradd --create-home --shell /usr/sbin/nologin --uid 10001 judge \
    && mkdir /problems

FROM core AS worker

RUN apt-get update && apt-get install -y --no-install-recommends cargo openjdk-21-jdk-headless \
    && rm -rf /var/lib/apt/lists/*
USER judge
WORKDIR /home/judge

# DMOJ compiles Rust submissions offline, so prepare its own executor dependencies at image build time.
RUN mkdir -p /tmp/soj-rust-cache/src \
    && /opt/dmoj/bin/python -c 'from pathlib import Path; from dmoj.executors.RUST import CARGO_TOML; Path("/tmp/soj-rust-cache/Cargo.toml").write_bytes(CARGO_TOML)' \
    && printf 'fn main() { }\n' > /tmp/soj-rust-cache/src/main.rs \
    && cargo fetch --manifest-path /tmp/soj-rust-cache/Cargo.toml \
    && rm -rf /tmp/soj-rust-cache

COPY judge.yml run.py /etc/soj/
ENTRYPOINT ["/usr/bin/tini", "--", "/opt/dmoj/bin/python", "/etc/soj/run.py", "-c", "/etc/soj/judge.yml", "--no-ansi"]
