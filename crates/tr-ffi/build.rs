//! 連結 Android 的動態函式庫時多給 lld 幾個選項，並補齊 NDK compiler-rt 內建函式庫。
//!
//! `scripts/build-android.sh` 用 `-Z build-std=std,panic_unwind` 重編標準庫以縮減體積；
//! 但 Rust 的 `aarch64-linux-android` target 預設未開 `+outline-atomics`，純 Rust 版
//! `compiler_builtins` 不會編出 `__aarch64_cas4_acq_rel` 等 LSE outline atomic 輔助函式，
//! 而 NDK Clang 編譯 `aws-lc-sys` C 程式碼預設開啟 `-moutline-atomics` 會呼叫它。
//! `rustc` 連結 `cdylib` 帶 `-nodefaultlibs` 不會自動鏈入 NDK 的 `libclang_rt.builtins`，
//! 若不顯式補上並加 `--no-undefined`，`lld` 會把缺少的符號留成動態 `UND`，在 ARM64 真機
//! `System.loadLibrary("tr_ffi")` 時觸發 `UnsatisfiedLinkError`。iOS 和桌面不受影響。

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    if env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("android") {
        return;
    }

    let target = env::var("TARGET").unwrap_or_default();
    let arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap_or_default();
    let target_under = target.replace('-', "_");
    let target_upper = target_under.to_ascii_uppercase();

    for var in [
        "ANDROID_NDK_HOME".to_string(),
        "ANDROID_NDK_ROOT".to_string(),
        "NDK_HOME".to_string(),
        format!("CARGO_TARGET_{target_upper}_LINKER"),
        format!("CC_{target_under}"),
        format!("CC_{target}"),
    ] {
        println!("cargo:rerun-if-env-changed={var}");
    }

    for arg in [
        // 禁止留下任何非 weak 的未定義符號（例如缺少 compiler-rt builtin），連結期直接攔截
        "-Wl,--no-undefined",
        // 重定位表用壓縮過的格式。packed 從 API 23、RELR 從 API 28 開始有，App 的 minSdk 就是 28
        "-Wl,--pack-dyn-relocs=android+relr",
        "-Wl,--use-android-relr-tags",
        // 內容完全一樣的函式只留一份
        "-Wl,--icf=all",
    ] {
        println!("cargo:rustc-cdylib-link-arg={arg}");
    }

    if let Some(builtins) = find_android_builtins(&target, &arch, &target_under, &target_upper) {
        println!("cargo:rustc-cdylib-link-arg={}", builtins.display());
    } else {
        println!(
            "cargo:warning=could not locate Android NDK libclang_rt.builtins for {target}; link may fail with undefined builtins"
        );
    }
}

fn find_android_builtins(
    target: &str,
    arch: &str,
    target_under: &str,
    target_upper: &str,
) -> Option<PathBuf> {
    let mut clangs: Vec<PathBuf> = Vec::new();
    for var in [
        format!("CARGO_TARGET_{target_upper}_LINKER"),
        format!("CC_{target_under}"),
        format!("CC_{target}"),
    ] {
        if let Some(val) = env::var_os(&var).filter(|v| !v.is_empty()) {
            clangs.push(PathBuf::from(val));
        }
    }

    let mut ndk_roots: Vec<PathBuf> = Vec::new();
    for var in ["ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"] {
        if let Some(val) = env::var_os(var).filter(|v| !v.is_empty()) {
            ndk_roots.push(PathBuf::from(val));
        }
    }
    // 也從 cargo-ndk 傳入的 linker 路徑（<ndk>/toolchains/llvm/prebuilt/<host>/bin/...）反推 NDK 根目錄
    for clang in &clangs {
        if let Some(prebuilt_host) = clang.parent().and_then(Path::parent)
            && let Some(ndk_root) = prebuilt_host
                .parent()
                .and_then(Path::parent)
                .and_then(Path::parent)
        {
            ndk_roots.push(ndk_root.to_path_buf());
        }
    }

    for ndk in &ndk_roots {
        let prebuilt = ndk.join("toolchains/llvm/prebuilt");
        if let Ok(entries) = fs::read_dir(prebuilt) {
            for entry in entries.flatten() {
                let bin = entry.path().join("bin");
                for name in ["clang", "clang.exe"] {
                    let candidate = bin.join(name);
                    if candidate.is_file() {
                        clangs.push(candidate);
                    }
                }
            }
        }
    }

    for clang in &clangs {
        if let Some(found) = query_clang_builtins(clang, target) {
            return Some(found);
        }
    }

    let ndk_arch = match arch {
        "aarch64" => "aarch64",
        "x86_64" => "x86_64",
        "arm" => "arm",
        "x86" => "i686",
        other => other,
    };
    for ndk in &ndk_roots {
        if let Some(found) = scan_ndk_builtins(ndk, ndk_arch) {
            return Some(found);
        }
    }
    None
}

fn query_clang_builtins(clang: &Path, target: &str) -> Option<PathBuf> {
    let target_flag = format!("--target={target}");
    let attempts: [&[&str]; 2] = [
        &[&target_flag, "--rtlib=compiler-rt", "--print-libgcc-file-name"],
        &["--rtlib=compiler-rt", "--print-libgcc-file-name"],
    ];
    for args in attempts {
        let Ok(out) = Command::new(clang).args(args).output() else {
            continue;
        };
        if !out.status.success() {
            continue;
        }
        let text = String::from_utf8_lossy(&out.stdout);
        let path = PathBuf::from(text.trim());
        let is_builtins = path
            .file_name()
            .and_then(|n| n.to_str())
            .is_some_and(|n| n.contains("builtins") && n.ends_with(".a"));
        if is_builtins && path.is_file() {
            return Some(path);
        }
    }
    None
}

fn scan_ndk_builtins(ndk: &Path, ndk_arch: &str) -> Option<PathBuf> {
    let prebuilt = ndk.join("toolchains/llvm/prebuilt");
    for host in fs::read_dir(prebuilt).ok()?.flatten() {
        let clang_dir = host.path().join("lib/clang");
        let Ok(versions) = fs::read_dir(clang_dir) else {
            continue;
        };
        for ver in versions.flatten() {
            let lib = ver.path().join("lib");
            for rel in [
                format!("linux/libclang_rt.builtins-{ndk_arch}-android.a"),
                format!("{ndk_arch}-unknown-linux-android/libclang_rt.builtins.a"),
                format!("linux/{ndk_arch}/libclang_rt.builtins.a"),
            ] {
                let candidate = lib.join(rel);
                if candidate.is_file() {
                    return Some(candidate);
                }
            }
        }
    }
    None
}
