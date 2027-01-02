# R8 只拿掉用不到的東西和合併程式，不改名：這是開放原始碼的 App，改名藏不了什麼，
# 使用者回報的當機紀錄卻會讀不懂。
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# libtr_ffi.so 用名稱找這些：JNI 函式的類別和方法，以及 Listener 的每一個方法（名稱加簽名）。
# Kotlin 這邊看不到有誰呼叫 Listener，沒有這幾行會被當成用不到。
-keep class com.taildesk.mobile.NativeBridge {
    native <methods>;
    public static void ensureLoaded();
}
-keep interface com.taildesk.mobile.NativeBridge$Listener { *; }
-keepclassmembers class * implements com.taildesk.mobile.NativeBridge$Listener { *; }
