import CoreGraphics
import XCTest

// SessionDecisions.swift 直接編進這個測試 target（見 project.yml），所以不用 import App。
// 這些測試寫完之後沒有跑過：寫的那台機器沒有 Xcode。

final class SessionDecisionsTests: XCTestCase {
    /// 假的重連排程：Serve 從 0.5 秒起每次加倍，Direct 最少 2 秒，最多 30 秒；
    /// 第 `giveUpAt` 次（從 0 算）起回 -1。真正的排程在 Rust 那邊，這裡只要可預期。
    private func makePolicy(giveUpAt: UInt32 = 5) -> SessionPolicy {
        SessionPolicy(reconnectDelayMs: { attempt, isDirectMode in
            if attempt >= giveUpAt {
                return -1
            }
            let doubled = min(Int64(30_000), Int64(500) << Int64(min(attempt, 10)))
            return isDirectMode ? max(Int64(2_000), doubled) : doubled
        })
    }

    private func situation(
        direct: Bool = false,
        established: Bool = false,
        attempt: UInt32 = 0,
        displayRetryUsed: Bool = false
    ) -> SessionSituation {
        SessionSituation(
            isDirectMode: direct,
            everEstablished: established,
            reconnectAttempt: attempt,
            displayRetryUsed: displayRetryUsed
        )
    }

    // MARK: 事件解析

    func testParseEventKinds() {
        XCTAssertEqual(CoreEvent.parse(kind: -1, detail: "boom"), .error("boom"))
        XCTAssertEqual(CoreEvent.parse(kind: 1, detail: ""), .connected)
        XCTAssertEqual(CoreEvent.parse(kind: 2, detail: ""), .disconnected)
        XCTAssertEqual(CoreEvent.parse(kind: 3, detail: "text"), .cursorShape("text"))
        XCTAssertEqual(CoreEvent.parse(kind: 3, detail: ""), .cursorShape("default"))
        XCTAssertEqual(CoreEvent.parse(kind: 4, detail: "display-changed"), .displayChanged)
        XCTAssertEqual(CoreEvent.parse(kind: 5, detail: "sas-ok"), .sasResult(ok: true))
        XCTAssertEqual(CoreEvent.parse(kind: 6, detail: "sas-failed"), .sasResult(ok: false))
        XCTAssertEqual(CoreEvent.parse(kind: 7, detail: "connection-lost"), .connectionLost)
        XCTAssertEqual(CoreEvent.parse(kind: 10, detail: "1"), .cursorEmbedded(true))
        XCTAssertEqual(CoreEvent.parse(kind: 10, detail: "0"), .cursorEmbedded(false))
        XCTAssertEqual(CoreEvent.parse(kind: 10, detail: ""), .cursorEmbedded(false))
        XCTAssertEqual(CoreEvent.parse(kind: 0, detail: ""), .unknown(kind: 0))
        XCTAssertEqual(CoreEvent.parse(kind: 42, detail: "x"), .unknown(kind: 42))
    }

    func testParseTextNotSentCount() {
        XCTAssertEqual(CoreEvent.parse(kind: 8, detail: "3"), .textNotSent(count: 3))
        XCTAssertEqual(CoreEvent.parse(kind: 8, detail: " 4 "), .textNotSent(count: 4))
        XCTAssertEqual(CoreEvent.parse(kind: 8, detail: "abc"), .textNotSent(count: 0))
        XCTAssertEqual(CoreEvent.parse(kind: 8, detail: "-2"), .textNotSent(count: 0))
        XCTAssertEqual(CoreEvent.parse(kind: 8, detail: ""), .textNotSent(count: 0))
    }

    func testParseVideoSize() {
        XCTAssertEqual(CoreEvent.parse(kind: 9, detail: "1920x1080"), .videoSize(width: 1920, height: 1080))
        for bad in ["", "x", "1920", "1920x", "x1080", "0x1080", "1920x0", "-1x5", "axb", "1920x1080x1", "1920X1080"] {
            XCTAssertEqual(CoreEvent.parse(kind: 9, detail: bad), .unknown(kind: 9), "detail: \(bad)")
        }
    }

    // MARK: 事件 → 處理

    func testEffectOfEvents() {
        let policy = makePolicy()
        XCTAssertEqual(policy.effect(of: .connected), .showConnected)
        XCTAssertEqual(policy.effect(of: .disconnected), .showUnstable)
        XCTAssertEqual(policy.effect(of: .error("boom")), .sessionEnded(.engineError("boom")))
        XCTAssertEqual(policy.effect(of: .connectionLost), .sessionEnded(.connectionLost))
        XCTAssertEqual(policy.effect(of: .cursorShape("pointer")), .setCursorShape("pointer"))
        XCTAssertEqual(policy.effect(of: .cursorEmbedded(true)), .setCursorEmbedded(true))
        XCTAssertEqual(policy.effect(of: .videoSize(width: 1280, height: 720)), .setVideoSize(width: 1280, height: 720))
        XCTAssertEqual(policy.effect(of: .displayChanged), .refreshHostStatus)
        XCTAssertEqual(policy.effect(of: .sasResult(ok: true)), .notify(.sasSent))
        XCTAssertEqual(policy.effect(of: .sasResult(ok: false)), .notify(.sasFailed))
        XCTAssertEqual(policy.effect(of: .textNotSent(count: 2)), .notify(.textNotSent(count: 2)))
        XCTAssertEqual(policy.effect(of: .unknown(kind: 99)), .ignore)
    }

    // 測試不帶字串表，所以比的是字串表的鍵和參數，不是某個語言的文字（文字跟著裝置語言變）。
    // 按鍵模式的說明寫在 notice_text_not_typed 和 notice_text_not_typed_some 這兩句的翻譯裡。
    func testTextNotSentNoticeMentionsCount() {
        XCTAssertEqual(
            UserNotice.textNotSent(count: 3).message,
            LocalizedMessage("notice_text_not_typed", "3")
        )
        // 不知道幾個字元時換一句不帶數字的，不會顯示成「0 個字元」
        let unknownCount: LocalizedMessage = UserNotice.textNotSent(count: 0).message
        XCTAssertEqual(unknownCount, LocalizedMessage("notice_text_not_typed_some"))
        XCTAssertTrue(unknownCount.args.isEmpty)
    }

    // MARK: HTTP 狀態

    func testUnauthorizedAlwaysAsksForToken() {
        let policy = makePolicy()
        let failure = AttemptFailure.http(status: 401, code: nil)
        XCTAssertEqual(policy.nextStep(after: failure, situation: situation()), .askForToken(.tokenRequired))
        // 連線中途 Cookie 失效也一樣，不自動重試
        XCTAssertEqual(
            policy.nextStep(after: failure, situation: situation(direct: true, established: true, attempt: 2)),
            .askForToken(.tokenRequired)
        )
    }

    func testForbiddenStops() {
        let policy = makePolicy()
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 403, code: nil), situation: situation(established: true)),
            .stop(.forbidden)
        )
    }

    func testNotFoundRefreshesStatusOnce() {
        let policy = makePolicy()
        let failure = AttemptFailure.http(status: 404, code: nil)
        XCTAssertEqual(policy.nextStep(after: failure, situation: situation()), .retryNowAfterStatusRefresh)
        XCTAssertEqual(
            policy.nextStep(after: failure, situation: situation(displayRetryUsed: true)),
            .stop(.displayNotFound)
        )
    }

    func testConflictAndBusy() {
        let policy = makePolicy()
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 409, code: "reverse-control"), situation: situation(established: true)),
            .stop(.reverseControl)
        )
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 409, code: nil), situation: situation()),
            .stop(.hostBusy)
        )
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 429, code: nil), situation: situation(established: true)),
            .stop(.hostBusy)
        )
    }

    func testOtherClientErrorsStop() {
        let policy = makePolicy()
        XCTAssertEqual(
            policy.nextStep(after: .http(status: 400, code: nil), situation: situation(established: true)),
            .stop(.rejected(status: 400))
        )
    }

    func testServerErrorIsTransient() {
        let policy = makePolicy()
        let failure = AttemptFailure.http(status: 503, code: nil)
        XCTAssertEqual(
            policy.nextStep(after: failure, situation: situation()),
            .stop(.connectFailed(.httpStatus(503)))
        )
        XCTAssertEqual(
            policy.nextStep(after: failure, situation: situation(established: true)),
            .retry(afterMs: 500, attempt: 0)
        )
    }

    // MARK: 第一次就失敗

    func testFirstAttemptFailuresDoNotRetry() {
        let policy = makePolicy()
        let fresh = situation()
        XCTAssertEqual(policy.nextStep(after: .network, situation: fresh), .stop(.connectFailed(.unreachable)))
        XCTAssertEqual(
            policy.nextStep(after: .prepareFailed(tailscaleRequired: true), situation: fresh),
            .stop(.noLocalInterface(tailscale: true))
        )
        XCTAssertEqual(
            policy.nextStep(after: .prepareFailed(tailscaleRequired: false), situation: fresh),
            .stop(.noLocalInterface(tailscale: false))
        )
        XCTAssertEqual(
            policy.nextStep(after: .engineError("boom"), situation: fresh),
            .stop(.connectFailed(.engine("boom")))
        )
        // 核心給的錯誤訊息原樣接在「連線失敗」後面；其他原因接的是另一句要翻譯的話
        XCTAssertEqual(
            UserNotice.connectFailed(.engine("boom")).message,
            LocalizedMessage(key: "end_connect_failed_detail", args: [LocalizedMessage.Argument.text("boom")])
        )
        XCTAssertEqual(
            UserNotice.connectFailed(.httpStatus(503)).message,
            LocalizedMessage(
                key: "end_connect_failed_detail",
                args: [LocalizedMessage.Argument.message(LocalizedMessage("fail_http_status", "503"))]
            )
        )
        XCTAssertEqual(UserNotice.connectFailed(.unspecified).message, LocalizedMessage("end_connect_failed"))
        XCTAssertEqual(UserNotice.connectFailed(.engine("")).message, LocalizedMessage("end_connect_failed"))
        XCTAssertEqual(policy.nextStep(after: .badResponse, situation: fresh), .stop(.connectFailed(.badResponse)))
        XCTAssertEqual(
            policy.nextStep(after: .startFailed(code: -4), situation: fresh),
            .stop(.connectFailed(.startFailed(code: -4)))
        )
        XCTAssertEqual(policy.nextStep(after: .connectTimeout, situation: fresh), .stop(.connectFailed(.timeout)))
        XCTAssertEqual(
            policy.nextStep(after: .connectionLost, situation: fresh),
            .stop(.connectFailed(.lostBeforePicture))
        )
        for failure in [AttemptFailure.badResponse, .startFailed(code: -4), .connectTimeout, .connectionLost] {
            guard case .stop(.connectFailed) = policy.nextStep(after: failure, situation: fresh) else {
                XCTFail("\(failure) 應該直接停下來")
                continue
            }
        }
    }

    func testSetupProblemsStopEvenAfterEstablished() {
        let policy = makePolicy()
        let live = situation(established: true)
        XCTAssertEqual(policy.nextStep(after: .invalidAddress, situation: live), .stop(.invalidAddress))
        XCTAssertEqual(policy.nextStep(after: .hostNotReady, situation: live), .stop(.hostPermissionsMissing))
        XCTAssertEqual(policy.nextStep(after: .noDisplay, situation: live), .stop(.noDisplay))
    }

    // MARK: 重連

    func testReconnectUsesDelayFunctionWithAttemptAndMode() {
        var asked: [(UInt32, Bool)] = []
        let policy = SessionPolicy(reconnectDelayMs: { attempt, isDirectMode in
            asked.append((attempt, isDirectMode))
            return 1234
        })
        let step = policy.nextStep(
            after: .connectionLost,
            situation: situation(direct: true, established: true, attempt: 3)
        )
        XCTAssertEqual(step, .retry(afterMs: 1234, attempt: 3))
        XCTAssertEqual(asked.count, 1)
        XCTAssertEqual(asked.first?.0, 3)
        XCTAssertEqual(asked.first?.1, true)
    }

    func testReconnectScheduleAndGiveUp() {
        let policy = makePolicy(giveUpAt: 3)
        let failures: [AttemptFailure] = [
            .connectionLost, .engineError("boom"), .network, .connectTimeout, .startFailed(code: -4),
            .prepareFailed(tailscaleRequired: true), .badResponse
        ]
        for failure in failures {
            XCTAssertEqual(
                policy.nextStep(after: failure, situation: situation(established: true, attempt: 0)),
                .retry(afterMs: 500, attempt: 0),
                "\(failure)"
            )
        }
        XCTAssertEqual(
            policy.nextStep(after: .connectionLost, situation: situation(established: true, attempt: 1)),
            .retry(afterMs: 1000, attempt: 1)
        )
        XCTAssertEqual(
            policy.nextStep(after: .connectionLost, situation: situation(direct: true, established: true, attempt: 0)),
            .retry(afterMs: 2000, attempt: 0)
        )
        // 排程說不要再試了：停下來並告訴使用者
        XCTAssertEqual(
            policy.nextStep(after: .connectionLost, situation: situation(established: true, attempt: 3)),
            .stop(.gaveUpReconnecting)
        )
    }

    func testZeroDelayStillRetries() {
        let policy = SessionPolicy(reconnectDelayMs: { _, _ in 0 })
        XCTAssertEqual(
            policy.nextStep(after: .connectionLost, situation: situation(established: true)),
            .retry(afterMs: 0, attempt: 0)
        )
    }

    // MARK: 解碼失敗

    func testDecodeFailureSteps() {
        let policy = makePolicy()
        // HEVC 解不出來：退一次 H.264
        XCTAssertEqual(
            policy.stepAfterDecodeFailure(isHevc: true, hevcFallbackUsed: false, failuresWithoutPicture: 1),
            .fallbackToH264
        )
        // 已經退過了就不再退
        XCTAssertEqual(
            policy.stepAfterDecodeFailure(isHevc: true, hevcFallbackUsed: true, failuresWithoutPicture: 1),
            .requestKeyframe
        )
        XCTAssertEqual(
            policy.stepAfterDecodeFailure(isHevc: false, hevcFallbackUsed: false, failuresWithoutPicture: 2),
            .requestKeyframe
        )
        XCTAssertEqual(
            policy.stepAfterDecodeFailure(
                isHevc: false,
                hevcFallbackUsed: true,
                failuresWithoutPicture: SessionPolicy.maxDecodeFailuresWithoutPicture
            ),
            .stop(.cannotDecode)
        )
    }

    // MARK: 螢幕配置

    func testDisplayChange() {
        let policy = makePolicy()
        XCTAssertEqual(policy.stepAfterDisplayChange(currentDisplayId: "2", availableDisplayIds: ["1", "2"]), .keepSession)
        XCTAssertEqual(policy.stepAfterDisplayChange(currentDisplayId: "2", availableDisplayIds: ["1"]), .reoffer)
        XCTAssertEqual(policy.stepAfterDisplayChange(currentDisplayId: "2", availableDisplayIds: []), .keepSession)
    }

    // MARK: 主機

    func testIsWindowsHost() {
        XCTAssertTrue(SessionPolicy.isWindowsHost(platform: "windows"))
        XCTAssertTrue(SessionPolicy.isWindowsHost(platform: " Windows "))
        XCTAssertTrue(SessionPolicy.isWindowsHost(platform: "WINDOWS"))
        for other in ["linux", "macos", "unknown", "", "windows11"] {
            XCTAssertFalse(SessionPolicy.isWindowsHost(platform: other), other)
        }
    }

    func testHostVersionNotice() {
        XCTAssertNil(SessionPolicy.hostVersionNotice(SessionPolicy.verifiedHostVersion))
        XCTAssertNil(SessionPolicy.hostVersionNotice("v" + SessionPolicy.verifiedHostVersion))
        XCTAssertNil(SessionPolicy.hostVersionNotice(""))
        XCTAssertEqual(SessionPolicy.hostVersionNotice("2.2.0"), .protocolCheckedHostVersion("2.2.0"))
        XCTAssertEqual(SessionPolicy.hostVersionNotice("v2.3.0"), .protocolCheckedHostVersion("v2.3.0"))
        XCTAssertEqual(SessionPolicy.hostVersionNotice("2.3.1"), .protocolCheckedHostVersion("2.3.1"))
        XCTAssertEqual(SessionPolicy.hostVersionNotice(" 9.9.9 "), .untestedHostVersion("9.9.9"))
        XCTAssertEqual(SessionPolicy.hostVersionNotice("vv2.3.0"), .untestedHostVersion("vv2.3.0"))
    }

    // MARK: 編碼格式和大小

    private func level(_ width: Int, _ height: Int, _ fps: Int, host: Bool = true, device: Bool = true, force: Bool = false) -> UInt8 {
        SessionPolicy.hevcLevelId(
            hostSupportsHevc: host,
            deviceHasHardwareHevc: device,
            forceH264: force,
            width: width,
            height: height,
            fps: fps
        )
    }

    func testHevcLevelIsZeroWhenHevcCannotBeUsed() {
        XCTAssertEqual(level(1920, 1080, 60, host: false), 0)
        XCTAssertEqual(level(1920, 1080, 60, device: false), 0)
        XCTAssertEqual(level(1920, 1080, 60, force: true), 0)
        XCTAssertEqual(level(0, 1080, 60), 0)
        XCTAssertEqual(level(1920, 0, 60), 0)
        XCTAssertEqual(level(1920, 1080, 0), 0)
    }

    func testHevcLevelFitsRequestedPicture() {
        XCTAssertEqual(level(1280, 720, 30), 93)    // 3.1
        XCTAssertEqual(level(1280, 720, 60), 120)   // 4：3.1 的每秒取樣數不夠
        XCTAssertEqual(level(1920, 1080, 60), 123)  // 4.1
        XCTAssertEqual(level(2556, 1178, 60), 150)  // 5
        XCTAssertEqual(level(2732, 2048, 60), 153)  // 5.1
        XCTAssertEqual(level(8000, 8000, 60), 153)  // 超過表上的最大值：封頂在 5.1
    }

    func testOfferPixelSize() {
        let phone = SessionPolicy.offerPixelSize(nativeWidth: 1179, nativeHeight: 2556)
        XCTAssertEqual(phone.width, 2556)
        XCTAssertEqual(phone.height, 1178)

        let tiny = SessionPolicy.offerPixelSize(nativeWidth: 100, nativeHeight: 200)
        XCTAssertEqual(tiny.width, 320)
        XCTAssertEqual(tiny.height, 320)

        let huge = SessionPolicy.offerPixelSize(nativeWidth: 20_000, nativeHeight: 30_000)
        XCTAssertEqual(huge.width, 16_384)
        XCTAssertEqual(huge.height, 16_384)
    }

    // MARK: 游標

    func testCursorGain() {
        XCTAssertEqual(TrackpadCursor.gain(distance: 0), 1.0, accuracy: 0.0001)
        XCTAssertEqual(TrackpadCursor.gain(distance: 16), 2.0, accuracy: 0.0001)
        XCTAssertEqual(TrackpadCursor.gain(distance: 1000), 2.6, accuracy: 0.0001)
    }

    func testCursorAdvanceScalesByPictureSize() {
        let start = CGPoint(x: 0.5, y: 0.5)
        // 手指移 8 點：倍率 1.5，所以是 12 點
        let wide = TrackpadCursor.advance(start, dx: 8, dy: 0, pictureSize: CGSize(width: 400, height: 300))
        XCTAssertEqual(wide.x, 0.53, accuracy: 0.0001)
        XCTAssertEqual(wide.y, 0.5, accuracy: 0.0001)
        // 畫面只佔一半寬：同樣的手指距離，比例上走兩倍
        let narrow = TrackpadCursor.advance(start, dx: 8, dy: 0, pictureSize: CGSize(width: 200, height: 300))
        XCTAssertEqual(narrow.x, 0.56, accuracy: 0.0001)

        let down = TrackpadCursor.advance(start, dx: 0, dy: -8, pictureSize: CGSize(width: 400, height: 300))
        XCTAssertEqual(down.y, 0.46, accuracy: 0.0001)
    }

    func testCursorAdvanceClampsAndRejectsBadInput() {
        let size = CGSize(width: 100, height: 100)
        let right = TrackpadCursor.advance(CGPoint(x: 0.99, y: 0.5), dx: 500, dy: 0, pictureSize: size)
        XCTAssertEqual(right.x, 1.0, accuracy: 0.0001)
        let top = TrackpadCursor.advance(CGPoint(x: 0.5, y: 0.01), dx: 0, dy: -500, pictureSize: size)
        XCTAssertEqual(top.y, 0.0, accuracy: 0.0001)

        let start = CGPoint(x: 0.25, y: 0.75)
        XCTAssertEqual(TrackpadCursor.advance(start, dx: 5, dy: 5, pictureSize: .zero), start)
        XCTAssertEqual(TrackpadCursor.advance(start, dx: .nan, dy: 5, pictureSize: size), start)
        XCTAssertEqual(TrackpadCursor.advance(start, dx: 5, dy: .infinity, pictureSize: size), start)
    }

    func testCursorPositionInsidePictureRect() {
        // 上下有黑邊的畫面：游標畫在畫面矩形裡，不是整個 View
        let rect = CGRect(x: 10, y: 40, width: 200, height: 100)
        let point = TrackpadCursor.position(of: CGPoint(x: 0.5, y: 0.25), in: rect)
        XCTAssertEqual(point.x, 110, accuracy: 0.0001)
        XCTAssertEqual(point.y, 65, accuracy: 0.0001)
        XCTAssertEqual(TrackpadCursor.position(of: .zero, in: rect), CGPoint(x: 10, y: 40))
    }

    // MARK: 黏滯修飾鍵

    func testStickyModifierIsHeldUntilNextKeyThenReleased() {
        var sticky = StickyModifiers()
        let down = sticky.toggle(.control)
        XCTAssertEqual(down, [StickyModifiers.KeyEvent(code: "ControlLeft", down: true, mask: 2)])
        XCTAssertTrue(sticky.isHeld(.control))
        XCTAssertEqual(sticky.mask, 2)

        let events = sticky.tap(code: "KeyC")
        XCTAssertEqual(events, [
            StickyModifiers.KeyEvent(code: "KeyC", down: true, mask: 2),
            StickyModifiers.KeyEvent(code: "KeyC", down: false, mask: 2),
            StickyModifiers.KeyEvent(code: "ControlLeft", down: false, mask: 0),
        ])
        XCTAssertTrue(sticky.isEmpty)
        XCTAssertEqual(sticky.mask, 0)
    }

    func testStickyModifierSecondTapReleasesIt() {
        var sticky = StickyModifiers()
        _ = sticky.toggle(.shift)
        let up = sticky.toggle(.shift)
        XCTAssertEqual(up, [StickyModifiers.KeyEvent(code: "ShiftLeft", down: false, mask: 0)])
        XCTAssertFalse(sticky.isHeld(.shift))
        // 沒有按住任何修飾鍵時，一般按鍵就只是按一下
        XCTAssertEqual(sticky.tap(code: "Escape"), [
            StickyModifiers.KeyEvent(code: "Escape", down: true, mask: 0),
            StickyModifiers.KeyEvent(code: "Escape", down: false, mask: 0),
        ])
    }

    func testStickyModifiersReleaseInReverseOrder() {
        var sticky = StickyModifiers()
        _ = sticky.toggle(.control)
        let altDown = sticky.toggle(.alt)
        XCTAssertEqual(altDown, [StickyModifiers.KeyEvent(code: "AltLeft", down: true, mask: 6)])

        let events = sticky.tap(code: "Delete")
        XCTAssertEqual(events, [
            StickyModifiers.KeyEvent(code: "Delete", down: true, mask: 6),
            StickyModifiers.KeyEvent(code: "Delete", down: false, mask: 6),
            StickyModifiers.KeyEvent(code: "AltLeft", down: false, mask: 2),
            StickyModifiers.KeyEvent(code: "ControlLeft", down: false, mask: 0),
        ])
        XCTAssertTrue(sticky.isEmpty)
    }

    func testStickyReleaseAllAndForget() {
        var sticky = StickyModifiers()
        _ = sticky.toggle(.meta)
        _ = sticky.toggle(.shift)
        XCTAssertEqual(sticky.releaseAll(), [
            StickyModifiers.KeyEvent(code: "ShiftLeft", down: false, mask: 8),
            StickyModifiers.KeyEvent(code: "MetaLeft", down: false, mask: 0),
        ])
        XCTAssertEqual(sticky.releaseAll(), [])

        _ = sticky.toggle(.alt)
        sticky.forget()
        XCTAssertTrue(sticky.isEmpty)
        XCTAssertEqual(sticky.mask, 0)
    }

    func testStickyTapWithModifierCodeToggles() {
        var sticky = StickyModifiers()
        XCTAssertEqual(sticky.tap(code: "MetaLeft"), [
            StickyModifiers.KeyEvent(code: "MetaLeft", down: true, mask: 8),
        ])
        XCTAssertTrue(sticky.isHeld(.meta))
        XCTAssertEqual(sticky.tap(code: ""), [])
        XCTAssertTrue(sticky.isHeld(.meta))
    }

    func testCursorAdvanceAppliesSpeedMultiplier() {
        let start = CGPoint(x: 0.5, y: 0.5)
        let size = CGSize(width: 400, height: 300)
        let standard = TrackpadCursor.advance(start, dx: 8, dy: 0, pictureSize: size)
        let fast = TrackpadCursor.advance(start, dx: 8, dy: 0, pictureSize: size, speed: 1.4)
        let slow = TrackpadCursor.advance(start, dx: 8, dy: 0, pictureSize: size, speed: 0.7)
        XCTAssertEqual(fast.x - 0.5, (standard.x - 0.5) * 1.4, accuracy: 0.0001)
        XCTAssertEqual(slow.x - 0.5, (standard.x - 0.5) * 0.7, accuracy: 0.0001)
        // 不合理的倍率當成 1
        XCTAssertEqual(TrackpadCursor.advance(start, dx: 8, dy: 0, pictureSize: size, speed: 0), standard)
        XCTAssertEqual(TrackpadCursor.advance(start, dx: 8, dy: 0, pictureSize: size, speed: .nan), standard)
    }

    // MARK: 手勢門檻（跟 Android 同一組數值）

    func testDoubleTapCandidateWindowAndDistance() {
        XCTAssertTrue(GestureTiming.isDoubleTapCandidate(elapsed: 0.2, distance: 4))
        XCTAssertTrue(GestureTiming.isDoubleTapCandidate(elapsed: 0.30, distance: 16))
        XCTAssertFalse(GestureTiming.isDoubleTapCandidate(elapsed: 0.31, distance: 4))
        XCTAssertFalse(GestureTiming.isDoubleTapCandidate(elapsed: 0.2, distance: 17))
        XCTAssertFalse(GestureTiming.isDoubleTapCandidate(elapsed: 0, distance: 0))
    }

    func testMultiTapDurationLimit() {
        XCTAssertTrue(GestureTiming.isMultiTap(duration: 0.1))
        XCTAssertTrue(GestureTiming.isMultiTap(duration: 0.40))
        XCTAssertFalse(GestureTiming.isMultiTap(duration: 0.41))
        XCTAssertFalse(GestureTiming.isMultiTap(duration: -0.1))
    }

    func testSecondMultiTapWindow() {
        XCTAssertTrue(GestureTiming.isSecondMultiTap(elapsedSinceLast: 0.25))
        XCTAssertFalse(GestureTiming.isSecondMultiTap(elapsedSinceLast: 0.35))
        XCTAssertFalse(GestureTiming.isSecondMultiTap(elapsedSinceLast: 0))
    }

    // MARK: 雙指模式判別

    func testTwoFingerUndecidedUnderThresholds() {
        XCTAssertEqual(TwoFingerMode.decide(spanDelta: 0, centerDelta: 0), .undecided)
        XCTAssertEqual(TwoFingerMode.decide(spanDelta: 10, centerDelta: 6), .undecided)
    }

    func testTwoFingerScrollWhenCenterMovesFirst() {
        XCTAssertEqual(TwoFingerMode.decide(spanDelta: 2, centerDelta: 20), .scroll)
    }

    func testTwoFingerPinchWhenSpanChangesFirst() {
        XCTAssertEqual(TwoFingerMode.decide(spanDelta: 30, centerDelta: 2), .pinch)
    }

    func testTwoFingerSlowPinchNotLockedToScroll() {
        // 中心漂了 10 點（已過捲動門檻 8），但指距變了 20 點（過門檻 12 的倍數更大）：
        // 慢速 pinch 不能被誤鎖成捲動
        XCTAssertEqual(TwoFingerMode.decide(spanDelta: 20, centerDelta: 10), .pinch)
        // 反過來：中心漂移的倍數明顯大於指距，就是捲動
        XCTAssertEqual(TwoFingerMode.decide(spanDelta: 13, centerDelta: 20), .scroll)
    }

    // MARK: 縮放和平移

    private var gestureBaseRect: CGRect { CGRect(x: 0, y: 100, width: 400, height: 200) }

    func testZoomSnapBackToOne() {
        let snapped = ZoomPan(scale: 1.04, pan: CGPoint(x: 30, y: 10)).clamped(baseRect: gestureBaseRect)
        XCTAssertEqual(snapped, ZoomPan())
        let kept = ZoomPan(scale: 1.05, pan: .zero).clamped(baseRect: gestureBaseRect)
        XCTAssertEqual(kept.scale, 1.05, accuracy: 0.0001)
    }

    func testZoomScaleClampedToMax() {
        let clamped = ZoomPan(scale: 9, pan: .zero).clamped(baseRect: gestureBaseRect)
        XCTAssertEqual(clamped.scale, 4, accuracy: 0.0001)
    }

    func testZoomPanClampedSoPictureCoversBaseRect() {
        // 2 倍時畫面 800x400，中心最多偏 (200, 100)，再多就露出黑邊
        let clamped = ZoomPan(scale: 2, pan: CGPoint(x: 999, y: -999)).clamped(baseRect: gestureBaseRect)
        XCTAssertEqual(clamped.pan.x, 200, accuracy: 0.0001)
        XCTAssertEqual(clamped.pan.y, -100, accuracy: 0.0001)
        let rect = clamped.zoomedRect(baseRect: gestureBaseRect)
        XCTAssertLessThanOrEqual(rect.minX, gestureBaseRect.minX)
        XCTAssertGreaterThanOrEqual(rect.maxX, gestureBaseRect.maxX)
        XCTAssertLessThanOrEqual(rect.minY, gestureBaseRect.minY)
        XCTAssertGreaterThanOrEqual(rect.maxY, gestureBaseRect.maxY)
    }

    func testPinchKeepsAnchorContentUnderFingers() {
        // 在畫面中心捏合放大 2 倍：中心下的內容（比例 0.5, 0.5）還在中心
        let center = CGPoint(x: 200, y: 200)
        let zoomed = ZoomPan().pinched(
            spanRatio: 2, fromCenter: center, toCenter: center, baseRect: gestureBaseRect
        )
        XCTAssertEqual(zoomed.scale, 2, accuracy: 0.0001)
        XCTAssertEqual(zoomed.pan.x, 0, accuracy: 0.0001)
        XCTAssertEqual(zoomed.pan.y, 0, accuracy: 0.0001)
        let rect = zoomed.zoomedRect(baseRect: gestureBaseRect)
        XCTAssertEqual(rect, CGRect(x: -200, y: 0, width: 800, height: 400))
    }

    func testPinchOffCenterAnchorAndCenterMovePans() {
        // 錨點在畫面左四分之一處放大，錨點下的內容要留在錨點下
        let anchor = CGPoint(x: 100, y: 200)
        let zoomed = ZoomPan().pinched(
            spanRatio: 2, fromCenter: anchor, toCenter: anchor, baseRect: gestureBaseRect
        )
        let rect = zoomed.zoomedRect(baseRect: gestureBaseRect)
        XCTAssertEqual(rect.minX + 0.25 * rect.width, anchor.x, accuracy: 0.0001)
        // 中心同時往右移 40 點，畫面跟著平移 40 點
        let moved = ZoomPan().pinched(
            spanRatio: 2,
            fromCenter: anchor,
            toCenter: CGPoint(x: anchor.x + 40, y: anchor.y),
            baseRect: gestureBaseRect
        )
        XCTAssertEqual(moved.pan.x, zoomed.pan.x + 40, accuracy: 0.0001)
    }

    func testPinchOutPastOneSnapsAndResetsPan() {
        let start = ZoomPan(scale: 1.2, pan: CGPoint(x: 20, y: 0))
        let center = CGPoint(x: 200, y: 200)
        let zoomed = start.pinched(
            spanRatio: 0.5, fromCenter: center, toCenter: center, baseRect: gestureBaseRect
        )
        XCTAssertEqual(zoomed, ZoomPan())
    }

    func testPinchRejectsBadSpanRatio() {
        let start = ZoomPan(scale: 2, pan: CGPoint(x: 10, y: 0))
        let center = CGPoint(x: 200, y: 200)
        for ratio: CGFloat in [0, -1, .nan, .infinity] {
            let result = start.pinched(
                spanRatio: ratio, fromCenter: center, toCenter: center, baseRect: gestureBaseRect
            )
            XCTAssertEqual(result.scale, 2, accuracy: 0.0001)
        }
    }

    // MARK: 放大時游標邊緣跟隨

    func testFollowDoesNothingWhenNotZoomed() {
        let state = ZoomPan()
        XCTAssertEqual(state.following(cursor: CGPoint(x: 1, y: 1), baseRect: gestureBaseRect), state)
    }

    func testFollowDoesNothingInsideMargin() {
        // 2 倍置中，游標在畫面正中間：邊距內不搶畫面，手動平移的位置不會被拉回來
        let state = ZoomPan(scale: 2, pan: CGPoint(x: 50, y: 0))
        XCTAssertEqual(
            state.following(cursor: CGPoint(x: 0.5, y: 0.5), baseRect: gestureBaseRect),
            state
        )
    }

    func testFollowShiftsJustBackToMarginLine() {
        // 可視寬 400，邊距取 max(56, 48) = 56；2 倍置中時游標 x=0.9 在
        // -200 + 0.9*800 = 520，超出右邊距線 400-56=344，畫面左移 176 補回邊距線
        let state = ZoomPan(scale: 2, pan: .zero)
        let followed = state.following(cursor: CGPoint(x: 0.9, y: 0.5), baseRect: gestureBaseRect)
        XCTAssertEqual(followed.pan.x, -176, accuracy: 0.0001)
        XCTAssertEqual(followed.pan.y, 0, accuracy: 0.0001)
        let point = TrackpadCursor.position(
            of: CGPoint(x: 0.9, y: 0.5),
            in: followed.zoomedRect(baseRect: gestureBaseRect)
        )
        XCTAssertEqual(point.x, 344, accuracy: 0.0001)
    }

    func testFollowMarginUsesFractionOnLargeScreen() {
        // 可視寬 1000，邊距取 max(56, 120) = 120；游標越過右邊距線時補回 1000-120=880
        let base = CGRect(x: 0, y: 0, width: 1000, height: 500)
        let state = ZoomPan(scale: 2, pan: .zero)
        let followed = state.following(cursor: CGPoint(x: 0.8, y: 0.5), baseRect: base)
        let point = TrackpadCursor.position(
            of: CGPoint(x: 0.8, y: 0.5),
            in: followed.zoomedRect(baseRect: base)
        )
        XCTAssertEqual(point.x, 880, accuracy: 0.0001)
    }

    func testFollowClampsAtPictureCorner() {
        // 游標在畫面右下角：pan 到上限就停，游標貼邊，不露出黑邊
        let state = ZoomPan(scale: 2, pan: .zero)
        let followed = state.following(cursor: CGPoint(x: 1, y: 1), baseRect: gestureBaseRect)
        XCTAssertEqual(followed.pan.x, -200, accuracy: 0.0001)
        XCTAssertEqual(followed.pan.y, -100, accuracy: 0.0001)
        let rect = followed.zoomedRect(baseRect: gestureBaseRect)
        XCTAssertEqual(rect.maxX, gestureBaseRect.maxX, accuracy: 0.0001)
        XCTAssertEqual(rect.maxY, gestureBaseRect.maxY, accuracy: 0.0001)
    }

    func testFollowLeftAndTopEdges() {
        let state = ZoomPan(scale: 2, pan: .zero)
        let followed = state.following(cursor: CGPoint(x: 0.1, y: 0.1), baseRect: gestureBaseRect)
        // x：-200+80=-120，補回左邊距線 56 → pan 右移 176；y：0+40=40，
        // 上邊距線 100+56=156（高 200，邊距取 max(56,24)=56）→ pan 下移 116，
        // 但 pan 上限 100，夾住
        XCTAssertEqual(followed.pan.x, 176, accuracy: 0.0001)
        XCTAssertEqual(followed.pan.y, 100, accuracy: 0.0001)
    }

    func testPinchSmallStepsAccumulateFromOne() {
        // 指距從 200 點慢慢張到 400 點、每次只多 2 點（每步不到 5%）：
        // 手勢進行中不能 snap，不然增量被吃掉、永遠停在 1 倍
        var state = ZoomPan()
        let center = CGPoint(x: 200, y: 200)
        var span: CGFloat = 200
        while span < 400 {
            let next = span + 2
            state = state.pinched(
                spanRatio: next / span, fromCenter: center, toCenter: center, baseRect: gestureBaseRect
            )
            span = next
        }
        XCTAssertEqual(state.scale, 2, accuracy: 0.01)
    }

    func testPinchSnapOnlyWhenGestureEnds() {
        // pinch 只放大到 1.03 倍：進行中留著，結束時 clamped 才吸附歸位
        let center = CGPoint(x: 200, y: 200)
        let state = ZoomPan().pinched(
            spanRatio: 1.03, fromCenter: center, toCenter: center, baseRect: gestureBaseRect
        )
        XCTAssertEqual(state.scale, 1.03, accuracy: 0.0001)
        XCTAssertEqual(state.clamped(baseRect: gestureBaseRect), ZoomPan())
        XCTAssertEqual(
            state.clamped(baseRect: gestureBaseRect, snap: false).scale, 1.03, accuracy: 0.0001
        )
    }

    func testStylusNormMappingClampsToPicture() {
        let rect = CGRect(x: 100, y: 50, width: 800, height: 400)
        XCTAssertEqual(
            StylusDecisions.norm(point: CGPoint(x: 500, y: 250), in: rect),
            CGPoint(x: 0.5, y: 0.5)
        )
        XCTAssertEqual(
            StylusDecisions.norm(point: CGPoint(x: 0, y: 9999), in: rect),
            CGPoint(x: 0, y: 1)
        )
        XCTAssertNil(StylusDecisions.norm(point: CGPoint(x: 10, y: 10), in: .zero))
        XCTAssertNil(
            StylusDecisions.norm(point: CGPoint(x: CGFloat.nan, y: 10), in: rect)
        )
    }

    func testStylusInsidePictureExcludesLetterbox() {
        let rect = CGRect(x: 100, y: 50, width: 800, height: 400)
        XCTAssertTrue(StylusDecisions.isInside(point: CGPoint(x: 100, y: 50), in: rect))
        XCTAssertTrue(StylusDecisions.isInside(point: CGPoint(x: 900, y: 450), in: rect))
        XCTAssertFalse(StylusDecisions.isInside(point: CGPoint(x: 99, y: 250), in: rect))
        XCTAssertFalse(StylusDecisions.isInside(point: CGPoint(x: 500, y: 451), in: rect))
        XCTAssertFalse(StylusDecisions.isInside(point: CGPoint(x: 500, y: 250), in: .zero))
        XCTAssertFalse(
            StylusDecisions.isInside(point: CGPoint(x: CGFloat.nan, y: 250), in: rect)
        )
    }

    func testStylusHoverDoesNotStealCursor() {
        XCTAssertTrue(StylusDecisions.hoverShouldMove(
            pencilDown: false, fingerGestureActive: false, recognizerActive: true))
        XCTAssertFalse(StylusDecisions.hoverShouldMove(
            pencilDown: true, fingerGestureActive: false, recognizerActive: true))
        XCTAssertFalse(StylusDecisions.hoverShouldMove(
            pencilDown: false, fingerGestureActive: true, recognizerActive: true))
        // recognizer ended／cancelled 不補移
        XCTAssertFalse(StylusDecisions.hoverShouldMove(
            pencilDown: false, fingerGestureActive: false, recognizerActive: false))
    }
}
