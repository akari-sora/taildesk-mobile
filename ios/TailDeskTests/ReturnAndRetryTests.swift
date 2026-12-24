import XCTest

/// 回到 App 時的重連、影像（UDP）一直到不了。跟 Android 的 ReturnAndRetryTest.kt 同一套規則
final class ReturnAndRetryTests: XCTestCase {
    private let policy = SessionPolicy(reconnectDelayMs: { attempt, _ in 500 * Int64(attempt + 1) })

    private func situation(established: Bool, attempt: UInt32 = 0, neverCameUp: Int = 0) -> SessionSituation {
        SessionSituation(
            isDirectMode: false,
            everEstablished: established,
            reconnectAttempt: attempt,
            displayRetryUsed: false,
            sessionsThatNeverCameUp: neverCameUp
        )
    }

    // MARK: 回到 App

    func testNoAnswerOnReturnReconnectsAtOnce() {
        XCTAssertEqual(CoreEvent.parse(kind: 7, detail: "no-answer"), .lostOnReturn)
        XCTAssertEqual(CoreEvent.parse(kind: 7, detail: "connection-lost"), .connectionLost)
        XCTAssertEqual(CoreEvent.parse(kind: 7, detail: "never-connected"), .connectionLost)
        XCTAssertEqual(CoreEvent.parse(kind: 7, detail: ""), .connectionLost)
        XCTAssertEqual(policy.effect(of: .lostOnReturn), .sessionEnded(.lostOnReturn))
        // 不等，也從頭算次數
        XCTAssertEqual(
            policy.nextStep(after: .lostOnReturn, situation: situation(established: true, attempt: 4)),
            .retry(afterMs: 0, attempt: 0)
        )
    }

    // MARK: 影像到不了

    func testVideoThatNeverArrivesIsTriedOnceMoreAndThenNamed() {
        for failure in [AttemptFailure.connectionLost, .connectTimeout] {
            // 第一次連線也多試一次，不是直接停
            XCTAssertEqual(
                policy.nextStep(after: failure, situation: situation(established: false, neverCameUp: 1)),
                .retry(afterMs: 500, attempt: 0)
            )
            XCTAssertEqual(
                policy.nextStep(after: failure, situation: situation(established: false, attempt: 1, neverCameUp: 2)),
                .stop(.videoBlocked)
            )
            XCTAssertEqual(
                policy.nextStep(after: failure, situation: situation(established: true, attempt: 1, neverCameUp: 2)),
                .stop(.videoBlocked)
            )
        }
        XCTAssertEqual(UserNotice.videoBlocked.message, LocalizedMessage("end_video_blocked"))
    }

    /// 連上過、只是沒有畫面：照原本的規則，不說是 UDP 被擋
    func testASessionThatCameUpIsNotBlocked() {
        XCTAssertEqual(
            policy.nextStep(after: .connectionLost, situation: situation(established: false)),
            .stop(.connectFailed(.lostBeforePicture))
        )
        XCTAssertEqual(
            policy.nextStep(after: .connectTimeout, situation: situation(established: false)),
            .stop(.connectFailed(.timeout))
        )
    }

    func testOnlySessionsWithoutAnyLinkAreCounted() {
        var count = LinkCount()
        count.ended(cameUp: false)
        XCTAssertEqual(count.neverCameUp, 1)
        count.ended(cameUp: false)
        XCTAssertEqual(count.neverCameUp, 2)
        count.ended(cameUp: true)
        XCTAssertEqual(count.neverCameUp, 0)
        // 連主機都連不到的話是網路斷了，不是有人擋影像
        count.ended(cameUp: false)
        count.hostUnreachable()
        XCTAssertEqual(count.neverCameUp, 0)
    }
}
