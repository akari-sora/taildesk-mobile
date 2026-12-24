import XCTest

/// 另一台裝置接管之後不能搶回來。跟 Android 的 TakeoverTest.kt 同一套規則
final class TakeoverTests: XCTestCase {
    private let policy = SessionPolicy(reconnectDelayMs: { _, _ in 500 })

    private func live() -> SessionSituation {
        SessionSituation(isDirectMode: false, everEstablished: true, reconnectAttempt: 0, displayRetryUsed: false)
    }

    // MARK: 主機說了

    func testTheHostSaysWhyItEndsTheSession() {
        XCTAssertEqual(CoreEvent.parse(kind: 14, detail: ""), .takenOver)
        XCTAssertEqual(CoreEvent.parse(kind: 15, detail: ""), .directionSwitched)
        XCTAssertEqual(policy.effect(of: .takenOver), .sessionEnded(.takenOver))
        XCTAssertEqual(policy.effect(of: .directionSwitched), .sessionEnded(.directionSwitched))
    }

    func testATakeoverStopsInsteadOfReconnecting() {
        XCTAssertEqual(policy.nextStep(after: .takenOver, situation: live()), .stop(.takenOver))
        XCTAssertEqual(policy.nextStep(after: .directionSwitched, situation: live()), .stop(.directionSwitched))
        XCTAssertEqual(UserNotice.takenOver.message, LocalizedMessage("end_taken_over"))
        XCTAssertEqual(UserNotice.directionSwitched.message, LocalizedMessage("end_direction_switched"))
    }

    // MARK: 主機的話沒送到

    func testOwnSessionGoneAndAForeignOneThereIsATakeover() {
        var takeover = Takeover()
        takeover.answered("mine")
        XCTAssertTrue(takeover.tookOver(hostVersion: "2.4.0", listed: ["theirs"]))
        XCTAssertTrue(takeover.tookOver(hostVersion: "2.3.0", listed: ["theirs"]))
        XCTAssertTrue(takeover.tookOver(hostVersion: "v2.10.1", listed: ["theirs"]))
    }

    func testAPlainLossIsNotATakeover() {
        var takeover = Takeover()
        takeover.answered("mine")
        XCTAssertFalse(takeover.tookOver(hostVersion: "2.4.0", listed: ["mine"]))
        XCTAssertFalse(takeover.tookOver(hostVersion: "2.4.0", listed: []))
        XCTAssertFalse(takeover.tookOver(hostVersion: "2.4.0", listed: ["mine", "theirs"]))
    }

    func testAnOlderSessionOfOursIsNotForeign() {
        var takeover = Takeover()
        takeover.answered("first")
        takeover.answered("second")
        XCTAssertFalse(takeover.tookOver(hostVersion: "2.4.0", listed: ["first"]))
        XCTAssertTrue(takeover.tookOver(hostVersion: "2.4.0", listed: ["first", "theirs"]))
    }

    /// offer 送出去、回應沒收到：主機上可能有一個我們不知道編號的自己的工作階段
    func testAnOfferWithoutAnAnswerMakesAnUnknownSessionPossiblyOurs() {
        var takeover = Takeover()
        takeover.answered("mine")
        takeover.offering()
        XCTAssertFalse(takeover.tookOver(hostVersion: "2.4.0", listed: ["unknown"]))
        takeover.answered("next")
        XCTAssertFalse(takeover.tookOver(hostVersion: "2.4.0", listed: ["unknown"]))
        XCTAssertTrue(takeover.tookOver(hostVersion: "2.4.0", listed: ["theirs"]))
    }

    /// 主機明確拒絕的 offer 沒有留下工作階段，下一次照常判斷
    func testARefusedOfferLeavesNothingBehind() {
        var takeover = Takeover()
        takeover.answered("mine")
        takeover.offering()
        takeover.refused()
        XCTAssertTrue(takeover.tookOver(hostVersion: "2.4.0", listed: ["theirs"]))
    }

    func testTheFirstConnectionNeverAsks() {
        var takeover = Takeover()
        XCTAssertFalse(takeover.tookOver(hostVersion: "2.4.0", listed: ["theirs"]))
    }

    // MARK: 2.3.0 之前的主機讓好幾台一起看

    func testAnOlderHostIsNotChecked() {
        var takeover = Takeover()
        takeover.answered("mine")
        for version in ["2.2.0", "v2.1.0", "1.9.9", "", "unknown", "2"] {
            XCTAssertFalse(takeover.tookOver(hostVersion: version, listed: ["theirs"]), version)
        }
    }

    func testVersionsAreComparedAsNumbers() {
        XCTAssertTrue(Takeover.replacesOtherViewers("2.3.0"))
        XCTAssertTrue(Takeover.replacesOtherViewers(" V2.4.0-beta.1 "))
        XCTAssertTrue(Takeover.replacesOtherViewers("3.0"))
        XCTAssertTrue(Takeover.replacesOtherViewers("2.10"))
        XCTAssertFalse(Takeover.replacesOtherViewers("2.2.9"))
        XCTAssertFalse(Takeover.replacesOtherViewers("x.4.0"))
    }
}
