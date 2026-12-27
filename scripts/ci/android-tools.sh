# For .gitlab-ci.yml, to be sourced: adds what the Android image lacks. That is Rust, cargo-ndk, the NDK and the SDK platform.
# Accepts no licence: sdkmanager gets no input, so a licence that the image does not carry stops the job.
set -eo pipefail

rustup_version=1.28.2
rustup_sha256=20a06e644b0d9bd2fbdbfd52d42540bdde820ea7df86e92e533c073da0cdd43c
cargo_ndk_version=4.1.2

export PATH="$CARGO_HOME/bin:$PATH"
curl -fsSL --retry 3 -o /tmp/rustup-init "https://static.rust-lang.org/rustup/archive/$rustup_version/x86_64-unknown-linux-gnu/rustup-init"
echo "$rustup_sha256  /tmp/rustup-init" | sha256sum -c -
chmod +x /tmp/rustup-init
/tmp/rustup-init -y --no-modify-path --profile minimal --default-toolchain none
# Takes version, parts and targets from rust-toolchain.toml
rustup toolchain install
cargo ndk --version 2>/dev/null | grep -qx "cargo-ndk $cargo_ndk_version" || cargo install cargo-ndk --locked --version "$cargo_ndk_version"

ndk=$(sed -n 's/^ *ndkVersion = "\(.*\)"/\1/p' android/app/build.gradle.kts)
api=$(sed -n 's/^ *compileSdk = \([0-9]*\)$/\1/p' android/app/build.gradle.kts)
sdkmanager --sdk_root="$ANDROID_HOME" --install "ndk;$ndk" "platforms;android-$api" < /dev/null > /tmp/sdkmanager.log || { tail -n 20 /tmp/sdkmanager.log; exit 1; }
[ -d "$ANDROID_HOME/ndk/$ndk" ] || { echo "the NDK $ndk is not there"; exit 1; }
rustc --version
java -version 2>&1 | head -n 1
