//! JNI 那一層裡不需要 JNI 型別的部分：Listener 的方法名稱和簽名、Java 整數的換算。
//! 所有平台都會編譯，在桌面主機上用單元測試檢查。

use std::time::Duration;
use tr_proto::signaling::VALID_HEVC_LEVELS;
use tr_proto::viewport::{video_rect_in_view, view_point_to_video};
use tr_rtc::engine::SessionStats;

/// `com.taildesk.mobile.NativeBridge.Listener` 的方法：(名稱, JNI 簽名)。
/// Kotlin 那邊的介面要和這裡一字不差，不然呼叫時會找不到方法（錯誤會被吃掉，只留一行例外紀錄）。
pub mod listener {
    /// `fun onConnectionState(connected: Boolean)`
    pub const ON_CONNECTION_STATE: (&str, &str) = ("onConnectionState", "(Z)V");
    /// `fun onHostMessage(kind: Int, detail: String)`，kind 見 `crate::event_kind`（3、4、5、6、10）
    pub const ON_HOST_MESSAGE: (&str, &str) = ("onHostMessage", "(ILjava/lang/String;)V");
    /// `fun onError(kind: Int, message: String)`，kind 見 `crate::decoder_logic::error_kind`
    pub const ON_ERROR: (&str, &str) = ("onError", "(ILjava/lang/String;)V");
    /// `fun onSessionEnded(reason: Int)`：0 本地關閉、1 連線中斷、2 引擎錯誤。之後不會再有回呼
    pub const ON_SESSION_ENDED: (&str, &str) = ("onSessionEnded", "(I)V");
    /// `fun onVideoSize(width: Int, height: Int)`
    pub const ON_VIDEO_SIZE: (&str, &str) = ("onVideoSize", "(II)V");
    /// `fun onTextNotSent(count: Int)`
    pub const ON_TEXT_NOT_SENT: (&str, &str) = ("onTextNotSent", "(I)V");
    /// `fun onStats(roundTripMs: Int, framesPerSecond: Int, kilobitsPerSecond: Int, lossPermille: Int, decodeTenthsMs: Int)`，
    /// 還沒量到的是 -1
    pub const ON_STATS: (&str, &str) = ("onStats", "(IIIII)V");
    /// `fun onDecoderStats(queued: Int, shown: Int, skipped: Int, held: Int, keyframeRequests: Int, decoder: String)`，
    /// 整個工作階段的累計，跟在 `onStats` 後面
    pub const ON_DECODER_STATS: (&str, &str) = ("onDecoderStats", "(IIIIILjava/lang/String;)V");

    /// `fun onSound(opus: ByteArray)`：一個 Opus 封包，只有 `prepareSession` 要了聲音才會來
    pub const ON_SOUND: (&str, &str) = ("onSound", "([B)V");

    pub const ALL: [(&str, &str); 9] = [
        ON_CONNECTION_STATE,
        ON_HOST_MESSAGE,
        ON_ERROR,
        ON_SESSION_ENDED,
        ON_VIDEO_SIZE,
        ON_TEXT_NOT_SENT,
        ON_STATS,
        ON_DECODER_STATS,
        ON_SOUND,
    ];
}

/// `onStats` 的五個整數，順序照那個方法的參數。沒量到的是 -1
pub fn stats_for_java(stats: &SessionStats, decode: Option<Duration>) -> [i32; 5] {
    let ms = |d: Duration, scale: f32| (d.as_secs_f32() * 1_000.0 * scale).round() as i32;
    [
        stats.round_trip.map_or(-1, |d| ms(d, 1.0)),
        stats.frames_per_second.round() as i32,
        (stats.video_bits_per_second / 1_000.0).round() as i32,
        stats.loss.map_or(-1, |share| (share * 1_000.0).round() as i32),
        decode.map_or(-1, |d| ms(d, 10.0)),
    ]
}

/// Java 的 int 換成重連次數；負數當成 0
pub fn attempt_from_java(attempt: i32) -> u32 {
    u32::try_from(attempt).unwrap_or(0)
}

/// Java 的 int 換成 u32；負數變成 0（後面會被當成不合理的大小）
pub fn dimension_from_java(value: i32) -> u32 {
    u32::try_from(value).unwrap_or(0)
}

/// Java 的 int 換成 HEVC 的 level_id。只收 `VALID_HEVC_LEVELS` 裡的值，其餘（負數、超過 u8 的數、不認得的 level）
/// 都回 0，也就是只用 H.264。不能直接截成 u8：346 截掉高位元會變成 90，憑空多出一個有效的 level。
pub fn hevc_level_from_java(level: i32) -> u8 {
    u8::try_from(level).ok().filter(|l| VALID_HEVC_LEVELS.contains(l)).unwrap_or(0)
}

/// `prepareSession` 回給 Kotlin 的字串：`"<handle>|<offer SDP>"`。handle 是指標值的無號十進位，0 代表失敗。
/// SDP 原樣接在後面、不跳脫：Kotlin 只切第一個 `|`。
pub fn prepare_result_for_java(handle: u64, offer_sdp: &str) -> String {
    format!("{handle}|{offer_sdp}")
}

/// u32 換成 Java 的 int，超過就夾在 `Int.MAX_VALUE`
pub fn to_java_int(value: u32) -> i32 {
    i32::try_from(value).unwrap_or(i32::MAX)
}

/// `videoRectInView` 回給 Kotlin 的陣列：`[x, y, width, height]`；參數不合理回 `None`（Kotlin 拿到 null）
pub fn rect_for_java(video_w: i32, video_h: i32, view_w: f32, view_h: f32) -> Option<[f32; 4]> {
    let rect = video_rect_in_view(dimension_from_java(video_w), dimension_from_java(video_h), view_w, view_h)?;
    Some([rect.x, rect.y, rect.width, rect.height])
}

/// `viewPointToVideo` 回給 Kotlin 的陣列：`[xNorm, yNorm, inside]`，inside 是 1.0（在畫面上）或 0.0（在黑邊上，
/// 座標已夾到畫面邊緣）；參數不合理回 `None`
pub fn point_for_java(
    video_w: i32,
    video_h: i32,
    view_w: f32,
    view_h: f32,
    view_x: f32,
    view_y: f32,
) -> Option<[f32; 3]> {
    let rect = video_rect_in_view(dimension_from_java(video_w), dimension_from_java(video_h), view_w, view_h)?;
    let point = view_point_to_video(&rect, view_x, view_y)?;
    Some([point.x_norm, point.y_norm, if point.inside { 1.0 } else { 0.0 }])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn listener_signatures_are_distinct_void_methods() {
        for (i, (name, sig)) in listener::ALL.iter().enumerate() {
            assert!(name.starts_with("on") && name.is_ascii(), "{name}");
            assert!(sig.starts_with('(') && sig.ends_with(")V"), "{name}: {sig}");
            assert!(listener::ALL[..i].iter().all(|(other, _)| other != name), "{name} twice");
        }
    }

    #[test]
    fn stats_become_whole_numbers_and_unknown_is_minus_one() {
        let stats = SessionStats {
            round_trip: Some(Duration::from_micros(23_600)),
            frames_per_second: 59.7,
            video_bits_per_second: 8_250_400.0,
            loss: Some(0.0125),
            ..SessionStats::default()
        };
        assert_eq!(stats_for_java(&stats, Some(Duration::from_micros(7_260))), [24, 60, 8_250, 13, 73]);
        assert_eq!(stats_for_java(&SessionStats::default(), None), [-1, 0, 0, -1, -1]);
    }

    #[test]
    fn java_integers_are_converted_without_wrapping() {
        assert_eq!(attempt_from_java(-1), 0);
        assert_eq!(attempt_from_java(i32::MIN), 0);
        assert_eq!(attempt_from_java(7), 7);
        assert_eq!(dimension_from_java(-1920), 0);
        assert_eq!(dimension_from_java(1920), 1920);
        assert_eq!(to_java_int(1080), 1080);
        assert_eq!(to_java_int(u32::MAX), i32::MAX);
    }

    #[test]
    fn hevc_level_from_java_never_wraps_into_a_valid_level() {
        for level in VALID_HEVC_LEVELS {
            assert_eq!(hevc_level_from_java(i32::from(level)), level);
            // 低 8 位元一樣、但超出 u8 的數不能被當成這個 level
            assert_eq!(hevc_level_from_java(i32::from(level) + 256), 0);
            assert_eq!(hevc_level_from_java(i32::from(level) - 256), 0);
            assert_eq!(hevc_level_from_java(i32::from(level) + 65_536), 0);
        }
        for level in [0, 1, 89, 94, 187, 255, 256, -1, i32::MIN, i32::MAX] {
            assert_eq!(hevc_level_from_java(level), 0, "{level}");
        }
    }

    #[test]
    fn prepare_result_keeps_the_handle_unsigned_and_the_sdp_whole() {
        assert_eq!(prepare_result_for_java(0, ""), "0|");
        let packed = prepare_result_for_java(u64::MAX, "v=0\r\na=x|y\r\n");
        assert_eq!(packed, "18446744073709551615|v=0\r\na=x|y\r\n");
    }

    #[test]
    fn rect_and_point_arrays_for_kotlin() {
        assert_eq!(rect_for_java(1920, 1080, 1000.0, 1000.0), Some([0.0, 218.75, 1000.0, 562.5]));
        assert_eq!(rect_for_java(-1920, 1080, 1000.0, 1000.0), None);
        assert_eq!(rect_for_java(1920, 1080, 0.0, 1000.0), None);
        assert_eq!(point_for_java(1920, 1080, 1000.0, 1000.0, 500.0, 500.0), Some([0.5, 0.5, 1.0]));
        assert_eq!(point_for_java(1920, 1080, 1000.0, 1000.0, 250.0, 990.0), Some([0.25, 1.0, 0.0]));
        assert_eq!(point_for_java(1920, 0, 1000.0, 1000.0, 1.0, 1.0), None);
        assert_eq!(point_for_java(1920, 1080, 1000.0, 1000.0, f32::NAN, 1.0), None);
    }
}
