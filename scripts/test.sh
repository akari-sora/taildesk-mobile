#!/usr/bin/env bash
# Everything that can be checked without an Android SDK, a phone or a host.
#   scripts/test.sh            Rust tests, clippy, type check of the Android modules, translations
#   scripts/test.sh --msrv     also compiles with the oldest Rust named in Cargo.toml
set -euo pipefail
cd "$(dirname "$0")/.."

step() { printf '\n== %s\n' "$1"; }
command -v cargo >/dev/null || { echo "test: Rust is missing: https://rustup.rs (docs/BUILDING.md lists everything needed)" >&2; exit 1; }

step "Rust tests"
cargo test --workspace --locked
step "clippy (warnings are errors)"
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo clippy -p test-host --features picture --locked -- -D warnings
step "type check of the Android-only modules on this computer"
cargo clippy -p tr-ffi --features host-typecheck --locked -- -D warnings
step "translations"
python3 tools/l10n/check.py

if [[ "${1:-}" == "--msrv" ]]; then
  msrv=$(sed -n 's/^rust-version = "\(.*\)"/\1/p' Cargo.toml)
  step "oldest supported Rust ($msrv)"
  rustup toolchain install "$msrv" --profile minimal
  cargo "+$msrv" check --workspace --locked --target-dir target/msrv
fi

printf '\nscripts/test.sh: all passed\n'
