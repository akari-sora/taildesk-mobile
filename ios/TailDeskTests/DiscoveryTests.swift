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

    func testNormalizeMacAcceptsColonAndDash() {
        XCTAssertEqual(Discovery.normalizeMac("aa:bb:cc:dd:ee:01"), "AA:BB:CC:DD:EE:01")
        XCTAssertEqual(Discovery.normalizeMac("AA-BB-CC-DD-EE-01"), "AA:BB:CC:DD:EE:01")
        XCTAssertNil(Discovery.normalizeMac("00:00:00:00:00:00"))
        XCTAssertNil(Discovery.normalizeMac("FF:FF:FF:FF:FF:FF"))
        XCTAssertNil(Discovery.normalizeMac("aa:bb:cc"))
        // multicast MAC：WoL 無效
        XCTAssertNil(Discovery.normalizeMac("01:00:5e:00:00:01"))
    }

    func testWakeTargetPrefersPhysicalInterfaceWithSubnet() {
        let lan = [
            Discovery.LanInterface(mac: "bad", broadcast: "192.168.1.255"),
            Discovery.LanInterface(mac: "aa:bb:cc:dd:ee:01", broadcast: "127.0.0.1"),
            // Docker 虛擬介面排在實體網卡前面也不能選它
            Discovery.LanInterface(
                mac: "02:42:ac:11:00:02", ip: "172.17.0.1",
                broadcast: "172.17.255.255", subnet: "172.17.0.0/16"
            ),
            Discovery.LanInterface(
                mac: "3c:22:fb:aa:bb:02", ip: "10.0.0.8",
                broadcast: "10.0.0.255", subnet: "10.0.0.0/24"
            ),
        ]
        XCTAssertEqual(
            Discovery.wakeTarget(lan: lan),
            Discovery.WakeTarget(
                mac: "3C:22:FB:AA:BB:02", broadcast: "10.0.0.255",
                subnet: "10.0.0.0/24"
            )
        )
        XCTAssertTrue(Discovery.isValidBroadcast("255.255.255.255"))
        XCTAssertFalse(Discovery.isValidBroadcast("0.0.0.0"))
        XCTAssertFalse(Discovery.isValidBroadcast("0.1.2.255"))
        XCTAssertFalse(Discovery.isValidBroadcast("224.0.0.1"))
        XCTAssertTrue(Discovery.isValidBroadcast("192.168.1.255", subnet: "192.168.1.8/24"))
        XCTAssertFalse(Discovery.isValidBroadcast("192.168.1.8", subnet: "192.168.1.0/24"))
        XCTAssertFalse(Discovery.isValidBroadcast("192.168.2.255", subnet: "192.168.1.0/24"))
        XCTAssertEqual(Discovery.normalizeSubnet("192.168.1.8/24"), "192.168.1.0/24")
    }

    func testPickRelayHostsOrdersSameLanFirstAndExcludesSelf() {
        let target = SavedDevice(
            name: "mac8", address: "https://mac8.tail1.ts.net:7443",
            mac: "3C:22:FB:AA:BB:02", broadcast: "192.168.1.255",
            subnet: "192.168.1.0/24"
        )
        let devices = [
            target,
            SavedDevice(
                name: "office", address: "https://office.tail1.ts.net:7443",
                broadcast: "10.9.0.255", subnet: "10.9.0.0/24"
            ),
            SavedDevice(name: "lan", address: "http://192.168.1.9:7443"),
            SavedDevice(
                name: "home", address: "HTTPS://home.tail1.ts.net:7443",
                broadcast: "192.168.1.255", subnet: "192.168.1.9/24"
            ),
            // 同機另一個 entry：MAC 相同，不能當自己的 relay
            SavedDevice(
                name: "mac8 lan", address: "https://mac8-lan.tail1.ts.net:7443",
                mac: "3c-22-fb-aa-bb-02"
            ),
            SavedDevice(name: "down", address: "https://down.tail1.ts.net:7443"),
        ]
        var results: [String: Discovery.ProbeResult] = [:]
        for device in devices {
            results[device.address] = Discovery.ProbeResult(
                online: device.name != "mac8" && device.name != "down",
                deviceName: device.name == "mac8 lan" ? "mac8" : device.name,
                needsPairing: device.name == "lan"
            )
        }
        XCTAssertEqual(
            Discovery.pickRelayHosts(
                devices: devices, results: results, target: target
            ).map(\.name),
            ["home", "office"]
        )
    }

    func testWakeablePeerMatchRequiresUniqueNameAndNoExistingMac() {
        let peer = Discovery.WakeablePeer(
            name: "MacBook Pro", mac: "3c:22:fb:aa:bb:02",
            broadcast: "192.168.1.255", subnet: "192.168.1.0/24"
        )
        let dup = [
            SavedDevice(name: "MacBook Pro", address: "https://a.ts.net:7443"),
            SavedDevice(name: "macbook pro", address: "https://b.ts.net:7443"),
        ]
        XCTAssertNil(Discovery.wakeablePeerMatch(saved: dup, peers: [peer], peer: peer))
        let saved = [dup[0]]
        XCTAssertEqual(
            Discovery.wakeablePeerMatch(saved: saved, peers: [peer], peer: peer)?.address,
            "https://a.ts.net:7443"
        )
        var withMac = saved
        withMac[0].mac = "AA:BB:CC:DD:EE:01"
        XCTAssertNil(Discovery.wakeablePeerMatch(saved: withMac, peers: [peer], peer: peer))
        XCTAssertNil(Discovery.wakeablePeerMatch(
            saved: saved, peers: [peer], peer: peer,
            excludeAddress: "https://a.ts.net:7443"
        ))
        XCTAssertNil(Discovery.wakeablePeerMatch(
            saved: saved, peers: [peer, peer], peer: peer
        ))
    }

    func testWakeResponseRequiresOkTrue() {
        XCTAssertEqual(Discovery.wakeSentVia(ok: true, via: "mac9"), "mac9")
        XCTAssertNil(Discovery.wakeSentVia(ok: false, via: "mac9"))
        XCTAssertNil(Discovery.wakeSentVia(ok: nil, via: "mac9"))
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
