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
        XCTAssertNil(Discovery.candidateOrigin(shortName: "mac9", suffix: "tail..ts.net"))
        XCTAssertNil(Discovery.candidateOrigin(shortName: "mac9", suffix: "-tail.ts.net"))
        XCTAssertNil(Discovery.candidateOrigin(shortName: "mac9", suffix: "tail-.ts.net"))
    }

    func testNormalizeOriginDedupesSameHost() {
        let expected = "https://mac8.tail1234.ts.net:7443"
        XCTAssertEqual(
            Discovery.normalizeOrigin("https://MAC8.tail1234.ts.net:7443/"), expected
        )
        XCTAssertEqual(
            Discovery.normalizeOrigin("https://mac8.tail1234.ts.net:7443/?token=secret"),
            expected
        )
        XCTAssertEqual(Discovery.normalizeOrigin("mac8.tail1234.ts.net:7443"), expected)
        XCTAssertEqual(
            Discovery.normalizeOrigin("https://mac8.tail1234.ts.net:443"),
            "https://mac8.tail1234.ts.net"
        )
        XCTAssertEqual(
            Discovery.normalizeOrigin("192.168.1.10:7444/"),
            "http://192.168.1.10:7444"
        )
        XCTAssertNil(Discovery.normalizeOrigin(""))
    }

    func testExtractTokenParsesQuery() {
        XCTAssertEqual(
            Discovery.extractToken("http://192.168.1.10:7444/?Token=a%20b%2Bc"),
            "a b+c"
        )
        XCTAssertNil(Discovery.extractToken("http://192.168.1.10:7444/?xtoken=nope"))
        XCTAssertEqual(
            Discovery.extractToken("http://192.168.1.10:7444/?x=1&token=t&y=2"), "t"
        )
        XCTAssertNil(Discovery.extractToken("https://mac8.tail1234.ts.net:7443"))
        XCTAssertNil(Discovery.extractToken("http://192.168.1.10:7444/?token="))
    }

    func testMergeImportedSkipsUnconfirmedAndRespectsCap() {
        let imported = (1...20).map {
            Discovery.ApiDevice(
                name: "mac\($0).tail1234.ts.net", hostname: "mac\($0)",
                os: "macOS", connectedToControl: true
            )
        }
        SavedDevices.all = []
        XCTAssertEqual(
            SavedDevices.mergeImported(imported, confirmedOrigins: []).count, 0
        )
        SavedDevices.all = [SavedDevice(
            name: "Mine", address: "https://mine.tail1234.ts.net:7443"
        )]
        let confirmed = Set(imported.compactMap(\.probeOrigin))
        let merged = SavedDevices.mergeImported(imported, confirmedOrigins: confirmed)
        XCTAssertEqual(merged.count, SavedDevices.maxDevices)
        XCTAssertEqual(merged.first?.name, "Mine")
        SavedDevices.all = []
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
    func testClientIdRule() {
        for _ in 0..<20 {
            let id = ClientId.generate()
            XCTAssertEqual(id.count, 32)
            XCTAssertTrue(ClientId.isValid(id))
        }
        XCTAssertTrue(ClientId.isValid("taildesk-desktop-smoke"))
        XCTAssertFalse(ClientId.isValid("short"))
        XCTAssertFalse(ClientId.isValid("has space in it"))
        XCTAssertFalse(ClientId.isValid(String(repeating: "a", count: 65)))
    }

    func testClientIdGetOrCreateReusesStored() {
        ClientId.resetCacheForTest()
        var puts = 0
        let id = ClientId.getOrCreate(get: { "stored-id-1234" }, put: { _ in puts += 1 })
        XCTAssertEqual(id, "stored-id-1234")
        XCTAssertEqual(puts, 0)
        XCTAssertEqual(ClientId.getOrCreate(get: { nil }, put: { _ in puts += 1 }), id)
        ClientId.resetCacheForTest()
    }

    func testClientIdGetOrCreatePersistsAndStaysStableWhenPutFails() {
        ClientId.resetCacheForTest()
        var stored: String? = "bad id!"
        let first = ClientId.getOrCreate(get: { stored }, put: { stored = $0 })
        XCTAssertTrue(ClientId.isValid(first))
        XCTAssertEqual(stored, first)
        ClientId.resetCacheForTest()
        let a = ClientId.getOrCreate(get: { nil }, put: { _ in })
        let b = ClientId.getOrCreate(get: { nil }, put: { _ in })
        XCTAssertEqual(a, b)
        ClientId.resetCacheForTest()
    }
}
