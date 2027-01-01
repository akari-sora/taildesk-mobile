import XCTest

/// 裝置發現純邏輯：和 Rust discovery.rs、Android Discovery.kt 同一套規則
final class DiscoveryTests: XCTestCase {

    func testSuffixLearnedOnlyFromTsNetStatusUrl() {
        XCTAssertEqual(
            Discovery.tailnetSuffix(fromStatusUrl: "https://desk1.tail1234.ts.net:7443"),
            "tail1234.ts.net"
        )
        XCTAssertNil(Discovery.tailnetSuffix(fromStatusUrl: "https://example.com:7443"))
        XCTAssertNil(Discovery.tailnetSuffix(fromStatusUrl: ""))
    }

    func testCandidateOriginValidatesShortName() {
        XCTAssertEqual(
            Discovery.candidateOrigin(shortName: "Desk2", suffix: "tail1234.ts.net"),
            "https://desk2.tail1234.ts.net:7443"
        )
        XCTAssertNil(Discovery.candidateOrigin(shortName: "a.b", suffix: "tail1234.ts.net"))
        XCTAssertNil(Discovery.candidateOrigin(shortName: "-bad", suffix: "tail1234.ts.net"))
        XCTAssertNil(Discovery.candidateOrigin(shortName: "desk2", suffix: "example.com"))
        XCTAssertNil(Discovery.candidateOrigin(shortName: "desk2", suffix: "tail..ts.net"))
        XCTAssertNil(Discovery.candidateOrigin(shortName: "desk2", suffix: "-tail.ts.net"))
        XCTAssertNil(Discovery.candidateOrigin(shortName: "desk2", suffix: "tail-.ts.net"))
    }

    func testNormalizeOriginDedupesSameHost() {
        let expected = "https://desk1.tail1234.ts.net:7443"
        XCTAssertEqual(
            Discovery.normalizeOrigin("https://DESK1.tail1234.ts.net:7443/"), expected
        )
        XCTAssertEqual(
            Discovery.normalizeOrigin("https://desk1.tail1234.ts.net:7443/?token=secret"),
            expected
        )
        XCTAssertEqual(Discovery.normalizeOrigin("desk1.tail1234.ts.net:7443"), expected)
        XCTAssertEqual(
            Discovery.normalizeOrigin("https://desk1.tail1234.ts.net:443"),
            "https://desk1.tail1234.ts.net"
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
        XCTAssertNil(Discovery.extractToken("https://desk1.tail1234.ts.net:7443"))
        XCTAssertNil(Discovery.extractToken("http://192.168.1.10:7444/?token="))
        XCTAssertEqual(
            Discovery.extractToken("http://192.168.1.10:7444/t/A3K9M7"), "A3K9M7"
        )
        XCTAssertEqual(
            Discovery.extractToken("http://192.168.1.10:7444/T/A3K9M7?id=test#frag"), "A3K9M7"
        )
        XCTAssertEqual(
            Discovery.extractToken("192.168.1.10:7444/t/ao-klm7"), "ao-klm7"
        )
        XCTAssertNil(Discovery.extractToken("http://192.168.1.10:7444/t/pair"))
        XCTAssertNil(Discovery.extractToken("http://192.168.1.10:7444/T/pair"))
        XCTAssertNil(Discovery.extractToken("http://192.168.1.10:7444/t/"))
        XCTAssertNil(Discovery.extractToken("http://192.168.1.10:7444/t/A3K9M7/"))
        XCTAssertNil(Discovery.extractToken("http://192.168.1.10:7444/T/A3K9M7/extra"))
        XCTAssertNil(Discovery.extractToken("/t/A3K9M7"))
    }

    func testConnectionLabelOmitsThePairingQueryAndKeepsTokenPriority() {
        let origin = "http://192.168.1.8:8443"
        let url = origin + "/?x=1&ToKeN=sample%20value"
        let pasted = Discovery.connectionInput(address: url, savedToken: nil, fieldToken: " ")
        XCTAssertTrue(pasted.hostText == origin)
        XCTAssertTrue(pasted.token == "sample value")
        let typed = Discovery.connectionInput(address: url, savedToken: nil, fieldToken: " typed ")
        XCTAssertTrue(typed.hostText == origin && typed.token == "typed")
        let saved = Discovery.connectionInput(address: url, savedToken: "saved", fieldToken: "typed")
        XCTAssertTrue(saved.hostText == origin && saved.token == "saved")
    }

    override func setUp() {
        super.setUp()
        SavedDevices.all = []
    }

    override func tearDown() {
        SavedDevices.all = []
        super.tearDown()
    }

    private func address(_ n: Int) -> String { "https://host\(n).tail1234.ts.net:7443" }

    func testFifteenComputersAllStay() {
        for n in 1...15 { SavedDevices.upsert(name: "Mac \(n)", address: address(n)) }
        XCTAssertEqual(SavedDevices.all.count, 15)
        XCTAssertEqual(SavedDevices.all.last?.name, "Mac 1")
    }

    func testAFullListRefusesANewComputerAndKeepsTheOldOnes() {
        SavedDevices.all = (1...SavedDevices.maxDevices).map {
            SavedDevice(name: "Mac \($0)", address: address($0))
        }
        XCTAssertTrue(SavedDevices.isFull(for: address(500)))
        XCTAssertFalse(SavedDevices.isFull(for: address(1)))
        SavedDevices.upsert(name: "New", address: address(500))
        XCTAssertEqual(SavedDevices.all.count, SavedDevices.maxDevices)
        XCTAssertEqual(SavedDevices.all.first?.name, "Mac 1")
        SavedDevices.upsert(name: "", address: address(100))
        XCTAssertEqual(SavedDevices.all.first?.name, "Mac 100")
        XCTAssertEqual(SavedDevices.all.count, SavedDevices.maxDevices)
    }

    /// 喚醒要用的位址以前每次讀清單都掉了，再存一次就永遠不見
    func testTheWakeAddressSurvivesASecondSave() {
        SavedDevices.upsert(name: "Mac 1", address: address(1))
        SavedDevices.updateWolInfo(
            address: "HTTPS://HOST1.tail1234.ts.net:7443/?token=secret", mac: "3c:22:fb:aa:bb:02",
            broadcast: "192.168.1.255", subnet: "192.168.1.9/24"
        )
        SavedDevices.upsert(name: "Mac 2", address: address(2))
        SavedDevices.upsert(name: "Mac 1", address: address(1))
        SavedDevices.rename(address: address(1), to: "Studio")
        XCTAssertEqual(SavedDevices.all.first, SavedDevice(
            name: "Studio", address: address(1), mac: "3C:22:FB:AA:BB:02",
            broadcast: "192.168.1.255", subnet: "192.168.1.0/24"
        ))
    }

    func testOnlineComputersComeFirstInTheirOldOrder() {
        let devices = (1...4).map { SavedDevice(name: "\($0)", address: address($0)) }
        XCTAssertEqual(
            Discovery.onlineFirst(devices, online: [address(4), address(2)]).map(\.name),
            ["2", "4", "1", "3"]
        )
    }

    func testOnlyTheRefusedCredentialIsCleared() {
        let used = (id: "id", secret: "new")
        for status in [400, 401] {
            XCTAssertTrue(Discovery.shouldClearCredential(status: status, used: used, stored: (id: "id", secret: "new")))
            XCTAssertFalse(Discovery.shouldClearCredential(status: status, used: used, stored: (id: "id", secret: "old")))
            XCTAssertFalse(Discovery.shouldClearCredential(status: status, used: used, stored: (id: nil, secret: nil)))
        }
        XCTAssertFalse(Discovery.shouldClearCredential(status: 403, used: used, stored: (id: "id", secret: "new")))
    }

    private actor Busy {
        private(set) var most = 0
        private(set) var started = 0
        private var now = 0
        func start() { started += 1; now += 1; most = max(most, now) }
        func end() { now -= 1 }
    }

    @MainActor
    func testCancelledDiscoveryStartsNoMoreRequests() async {
        let busy = Busy()
        let scan = Task {
            await Discovery.probeAll(["first", "second", "third"], limit: 1, probe: { _ in
                await busy.start()
                await busy.end()
                return Discovery.ProbeResult(online: true)
            }, onResult: { _, _ in
                withUnsafeCurrentTask { $0?.cancel() }
            })
        }
        await scan.value
        let started = await busy.started
        XCTAssertEqual(started, 1)
    }

    @MainActor
    func testAtMostSixteenComputersAreAskedAtOnce() async {
        let busy = Busy()
        var answered = Set<String>()
        await Discovery.probeAll((1...40).map(address), probe: { _ in
            await busy.start()
            try? await Task.sleep(nanoseconds: 2_000_000)
            await busy.end()
            return Discovery.ProbeResult(online: true)
        }, onResult: { address, _ in answered.insert(address) })
        XCTAssertEqual(answered.count, 40)
        let most = await busy.most
        XCTAssertLessThanOrEqual(most, 16)
        XCTAssertGreaterThan(most, 1)
    }

    func testMergeImportedSkipsUnconfirmedAndRespectsCap() {
        let imported = (1...120).map {
            Discovery.ApiDevice(
                name: "mac\($0).tail1234.ts.net", hostname: "mac\($0)",
                os: "macOS", connectedToControl: true
            )
        }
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
    }

    func testApiDevicesFilterDesktopAndDedupe() {
        let devices = [
            Discovery.ApiDevice(
                name: "desk2.tail1234.ts.net", hostname: "desk2",
                os: "macOS", connectedToControl: true
            ),
            Discovery.ApiDevice(
                name: "phone.tail1234.ts.net", hostname: "phone",
                os: "iOS", connectedToControl: true
            ),
            Discovery.ApiDevice(
                name: "desk1.tail1234.ts.net", hostname: "desk1",
                os: "macos", connectedToControl: true
            ),
            Discovery.ApiDevice(
                name: "desk1.tail1234.ts.net", hostname: "desk1",
                os: "macos", connectedToControl: true
            ),
        ]
        XCTAssertEqual(
            Discovery.desktopCandidates(devices).map(\.displayName),
            ["desk1", "desk2"]
        )
        XCTAssertTrue(Discovery.isTailRemoteDevice(service: "tailremote"))
        XCTAssertFalse(Discovery.isTailRemoteDevice(service: "other"))
    }

    func testStripToken() {
        XCTAssertEqual(
            SavedDevices.stripToken("https://desk1.tail1234.ts.net:7443?token=secret"),
            "https://desk1.tail1234.ts.net:7443"
        )
        XCTAssertEqual(
            SavedDevices.stripToken("http://192.168.1.10:7444/?x=1&token=secret"),
            "http://192.168.1.10:7444/?x=1"
        )
        XCTAssertEqual(
            SavedDevices.stripToken("http://192.168.1.10:7444/t/A3K9M7"),
            "http://192.168.1.10:7444"
        )
        XCTAssertEqual(
            SavedDevices.stripToken("http://192.168.1.10:7444/T/A3K9M7?x=1"),
            "http://192.168.1.10:7444?x=1"
        )
    }

    func testNormalizeMacAcceptsColonAndDash() {
        XCTAssertEqual(Discovery.normalizeMac("aa:bb:cc:dd:ee:01"), "AA:BB:CC:DD:EE:01")
        XCTAssertEqual(Discovery.normalizeMac("AA-BB-CC-DD-EE-01"), "AA:BB:CC-DD:EE:01".replacingOccurrences(of: "-", with: ":"))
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
            name: "desk1", address: "https://desk1.tail1.ts.net:7443",
            mac: "3C:22:FB:AA:BB:02", broadcast: "192.168.1.255",
            subnet: "192.168.1.0/24"
        )
        let devices = [
            target,
            SavedDevice(
                name: "work", address: "https://work.tail1.ts.net:7443",
                broadcast: "10.9.0.255", subnet: "10.9.0.0/24"
            ),
            SavedDevice(name: "lan", address: "http://192.168.1.9:7443"),
            SavedDevice(
                name: "home", address: "HTTPS://home.tail1.ts.net:7443",
                broadcast: "192.168.1.255", subnet: "192.168.1.9/24"
            ),
            // 同機另一個 entry：MAC 相同，不能當自己的 relay
            SavedDevice(
                name: "desk1 lan", address: "https://desk1-lan.tail1.ts.net:7443",
                mac: "3c-22-fb-aa-bb-02"
            ),
            SavedDevice(name: "down", address: "https://down.tail1.ts.net:7443"),
        ]
        var results: [String: Discovery.ProbeResult] = [:]
        for device in devices {
            results[device.address] = Discovery.ProbeResult(
                online: device.name != "desk1" && device.name != "down",
                deviceName: device.name == "desk1 lan" ? "desk1" : device.name,
                needsPairing: device.name == "lan"
            )
        }
        XCTAssertEqual(
            Discovery.pickRelayHosts(
                devices: devices, results: results, target: target
            ).map(\.name),
            ["home", "work"]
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
        XCTAssertEqual(Discovery.wakeSentVia(ok: true, via: "desk2"), "desk2")
        XCTAssertNil(Discovery.wakeSentVia(ok: false, via: "desk2"))
        XCTAssertNil(Discovery.wakeSentVia(ok: nil, via: "desk2"))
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
