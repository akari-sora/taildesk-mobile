//! 連結 Android 的動態函式庫時多給 lld 幾個選項，省的都是檔案大小，執行起來一樣。iOS 和桌面不受影響。

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("android") {
        return;
    }
    for arg in [
        // 重定位表用壓縮過的格式。packed 從 API 23、RELR 從 API 28 開始有，App 的 minSdk 就是 28
        "-Wl,--pack-dyn-relocs=android+relr",
        "-Wl,--use-android-relr-tags",
        // 內容完全一樣的函式只留一份
        "-Wl,--icf=all",
    ] {
        println!("cargo:rustc-cdylib-link-arg={arg}");
    }
}
