import XCTest

/// 裝置發現純邏輯：和 Rust discovery.rs、Android Discovery.kt 同一套規則
final class DiscoveryTests: XCTestCase {

    func testSuffixLearnedOnlyFromTsNetStatusUrl() {
        XCTAssertEqual(
            Discovery.tailnetSuffix(fromStatusUrl: "https://mac8.tail1234.ts.net:7443"),
            "tail1234.ts.net"
        )
        XCTAssertNil(Discovery.tailnetSuffix(fromStatusUrl: "https://example.com:7443"))
        XCTAssertNil(Discovery.tailnetSuffix(fromStatusUrl: ""))
    }

    func testCandidateOriginValidatesShortName() {
        XCTAssertEqual(
            Discovery.candidateOrigin(shortName: "Mac9", suffix: "tail1234.ts.net"),
            "https://mac9.tail1234.ts.net:7443"
        )
        XCTAssertNil(Discovery.candidateOrigin(shortName: "a.b", suffix: "tail1234.ts.net"))
        XCTAssertNil(Discovery.candidateOrigin(shortName: "-bad", suffix: "tail1234.ts.net"))
        XCTAssertNil(Discovery.candidateOrigin(shortName: "mac9", suffix: "example.com"))
    }

    func testApiDevicesFilterDesktopAndDedupe() {
        let devices = [
            Discovery.ApiDevice(
                name: "mac9.tail1234.ts.net", hostname: "mac9",
                os: "macOS", connectedToControl: true
            ),
            Discovery.ApiDevice(
                name: "phone.tail1234.ts.net", hostname: "phone",
                os: "iOS", connectedToControl: true
            ),
            Discovery.ApiDevice(
                name: "mac8.tail1234.ts.net", hostname: "mac8",
                os: "macos", connectedToControl: true
            ),
            Discovery.ApiDevice(
                name: "mac8.tail1234.ts.net", hostname: "mac8",
                os: "macos", connectedToControl: true
            ),
        ]
        XCTAssertEqual(
            Discovery.desktopCandidates(devices).map(\.displayName),
            ["mac8", "mac9"]
        )
        XCTAssertTrue(Discovery.isTailRemoteDevice(service: "tailremote"))
        XCTAssertFalse(Discovery.isTailRemoteDevice(service: "other"))
    }

    func testStripToken() {
        XCTAssertEqual(
            SavedDevices.stripToken("https://mac8.tail1234.ts.net:7443?token=secret"),
            "https://mac8.tail1234.ts.net:7443"
        )
        XCTAssertEqual(
            SavedDevices.stripToken("http://192.168.1.10:7444/?x=1&token=secret"),
            "http://192.168.1.10:7444/?x=1"
        )
    }

    func testNormalizeMacAcceptsColonAndDash() {
        XCTAssertEqual(Discovery.normalizeMac("aa:bb:cc:dd:ee:01"), "AA:BB:CC:DD:EE:01")
        XCTAssertEqual(Discovery.normalizeMac("AA-BB-CC-DD-EE-01"), "AA:BB:CC:DD:EE:01")
        XCTAssertNil(Discovery.normalizeMac("00:00:00:00:00:00"))
        XCTAssertNil(Discovery.normalizeMac("FF:FF:FF:FF:FF:FF"))
        XCTAssertNil(Discovery.normalizeMac("aa:bb:cc"))
    }

    func testWakeTargetPicksFirstValidLan() {
        let lan = [
            Discovery.LanInterface(mac: "bad", broadcast: "192.168.1.255"),
            Discovery.LanInterface(mac: "aa:bb:cc:dd:ee:01", broadcast: "127.0.0.1"),
            Discovery.LanInterface(mac: "aa:bb:cc:dd:ee:02", broadcast: "10.0.0.255"),
        ]
        let target = Discovery.wakeTarget(lan: lan)
        XCTAssertEqual(target?.mac, "AA:BB:CC:DD:EE:02")
        XCTAssertEqual(target?.broadcast, "10.0.0.255")
        XCTAssertTrue(Discovery.isValidBroadcast("255.255.255.255"))
        XCTAssertFalse(Discovery.isValidBroadcast("0.0.0.0"))
    }

    func testPickRelayHostSkipsTargetOfflineAndDirect() {
        let devices = [
            SavedDevice(name: "mac8", address: "https://mac8.tail1.ts.net:7443"),
            SavedDevice(name: "lan", address: "http://192.168.1.9:7443"),
            SavedDevice(name: "mac9", address: "https://mac9.tail1.ts.net:7443"),
        ]
        let results: [String: Discovery.ProbeResult] = [
            "https://mac8.tail1.ts.net:7443": .init(online: false),
            "http://192.168.1.9:7443": .init(online: true, needsPairing: true),
            "https://mac9.tail1.ts.net:7443": .init(online: true),
        ]
        XCTAssertEqual(
            Discovery.pickRelayHost(
                devices: devices, results: results,
                targetAddress: "https://mac8.tail1.ts.net:7443"
            )?.name,
            "mac9"
        )
        XCTAssertNil(Discovery.pickRelayHost(
            devices: Array(devices.prefix(2)), results: results,
            targetAddress: devices[0].address
        ))
    }
}
