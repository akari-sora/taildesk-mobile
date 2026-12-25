import XCTest

/// 主機說自己少了什麼權限、為什麼拒絕、是哪個版本。跟 Android 的 HostReportTest.kt 同一套規則
final class HostReportTests: XCTestCase {
    private let policy = SessionPolicy(reconnectDelayMs: { _, _ in 500 })
    private let live = SessionSituation(isDirectMode: false, everEstablished: true, reconnectAttempt: 0, displayRetryUsed: false)
    private let fresh = SessionSituation(isDirectMode: false, everEstablished: false, reconnectAttempt: 0, displayRetryUsed: false)

    func testSwitchingComputersCannotSaveThePreviousStatusBeforeAuthentication() {
        var host = SessionHost(
            platform: "windows", name: "Studio", statusUrl: "https://studio.example",
            lan: [.init(mac: "02:00:00:00:00:01")], wakeablePeers: [.init(name: "Laptop")]
        )
        XCTAssertTrue(host.canSave)
        host.beginConnection()
        XCTAssertFalse(host.canSave)
        XCTAssertEqual(host.platform, "unknown")
        XCTAssertTrue(host.name.isEmpty)
        XCTAssertTrue(host.statusUrl.isEmpty)
        XCTAssertTrue(host.lan.isEmpty)
        XCTAssertTrue(host.wakeablePeers.isEmpty)
    }

    // MARK: 權限

    func testOnlyAMacWithoutScreenRecordingIsStopped() {
        XCTAssertEqual(HostReport.access(platform: "macos", screenRecording: true, accessibility: true), .control)
        XCTAssertEqual(HostReport.access(platform: "macos", screenRecording: true, accessibility: false), .viewOnly)
        XCTAssertEqual(HostReport.access(platform: " macOS ", screenRecording: false, accessibility: true), .nothingToSee)
        XCTAssertEqual(HostReport.access(platform: "macos", screenRecording: false, accessibility: false), .nothingToSee)
        // Windows 和 Linux 沒有這兩種權限；沒有螢幕由螢幕清單去判斷
        for platform in ["windows", "linux", "unknown"] {
            XCTAssertEqual(HostReport.access(platform: platform, screenRecording: false, accessibility: true), .control, platform)
            XCTAssertEqual(HostReport.access(platform: platform, screenRecording: true, accessibility: false), .control, platform)
        }
        XCTAssertEqual(UserNotice.viewOnly.message, LocalizedMessage("notice_view_only"))
    }

    // MARK: 拒絕的理由

    func testTheHostsOwnWordsReachTheUser() {
        let text = "This is your own Mac. Choose another desktop from the TailRemote menu."
        for status in [400, 403, 409, 429] {
            XCTAssertEqual(
                policy.nextStep(after: .http(status: status, code: nil, hostWords: text), situation: live),
                .stop(.hostSaid(text)), "\(status)"
            )
        }
        XCTAssertEqual(UserNotice.hostSaid(text).message, LocalizedMessage("end_host_said", text))
        // 第一次連線遇到 5xx 也說主機的理由；連線中途的 5xx 照樣重試
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 503, code: nil, hostWords: text), situation: fresh), .stop(.hostSaid(text))
        )
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 503, code: nil, hostWords: text), situation: live),
            .retry(afterMs: 500, attempt: 0)
        )
    }

    func testWhatTheAppKnowsBetterStays() {
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 401, code: nil, hostWords: "x"), situation: live), .askForToken(.tokenRequired)
        )
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 409, code: "reverse-control", hostWords: "x"), situation: live),
            .stop(.reverseControl)
        )
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 404, code: nil, hostWords: "x"), situation: live), .retryNowAfterStatusRefresh
        )
    }

    func testTheHostsWordsAreKeptShortAndOnOneLine() {
        XCTAssertEqual(HostReport.words("  Host session\n limit   reached "), "Host session limit reached")
        XCTAssertNil(HostReport.words(nil))
        XCTAssertNil(HostReport.words(" \n "))
        let long = HostReport.words(String(repeating: "x", count: 1000)) ?? ""
        XCTAssertEqual(long.count, HostReport.maxWords)
        XCTAssertTrue(long.hasSuffix("…"))
    }

    // MARK: 版本提醒

    func testAVersionIsMentionedOnce() {
        XCTAssertEqual(HostReport.versionNotice("2.4.0", warned: []), .protocolCheckedHostVersion("2.4.0"))
        let warned = HostReport.remember("2.4.0", warned: [])
        XCTAssertNil(HostReport.versionNotice(" v2.4.0 ", warned: warned))
        XCTAssertEqual(HostReport.versionNotice("2.5.0", warned: warned), .untestedHostVersion("2.5.0"))
        XCTAssertEqual(Set(HostReport.remember("v2.5.0", warned: warned)), ["2.4.0", "2.5.0"])
        XCTAssertEqual(HostReport.remember("", warned: []), [])
    }
}
