#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
version=0.2.129
export PATH="$PWD/target/bin:$PATH"
if ! rustup target list --installed | grep -qx wasm32-unknown-unknown; then
  rustup target add wasm32-unknown-unknown
fi
if [[ "$(wasm-bindgen --version 2>/dev/null || true)" != "wasm-bindgen $version" ]]; then
  cargo install --locked --root "$PWD/target" wasm-bindgen-cli --version "=$version"
fi
cargo build --release --locked --target wasm32-unknown-unknown
rm -rf dist
wasm-bindgen --target web --no-typescript --remove-name-section --remove-producers-section --out-dir dist --out-name panel \
  target/wasm32-unknown-unknown/release/artisan_web_rune.wasm
cp index.html browser.js ../../../assets/helix.png dist/
