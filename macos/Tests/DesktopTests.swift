import XCTest
@testable import LitzCore

final class DesktopTests: XCTestCase {
    private let token = String(repeating: "a", count: 41) + "-_"
    private let sample = """
        {"version":1,"generatedAt":1700000000,
         "nodes":[{"id":"test","name":"Test Host","online":true,"cpuPercent":12.3,
         "memoryPercent":43.2,"measuredAt":1700000000},{"id":"idle","name":"Idle","online":false}],
         "subscriptions":[{"id":"sample","name":"Test Service","measuredAt":1700000000,
         "windows":[{"label":"5h","remaining":87.4,"resetsAt":1700003000},{"label":"7d","remaining":0}]}],
         "rssUnread":0}
        """
    private var report: Report { get throws { try Report.decode(Data(sample.utf8)) } }

    func testOneHTTPSPathAndNoTokenInAddress() throws {
        for address in ["https://example.org", "https://example.org/", "https://example.org/pulse-edge", "https://example.org/pulse-edge/"] {
            let login = try Credentials(address: address, token: "  " + token + "\n")
            let req = try login.request()
            XCTAssertEqual(req.url?.absoluteString, "https://example.org/pulse-edge/desktop")
            XCTAssertEqual(req.httpMethod, "GET")
            XCTAssertEqual(req.value(forHTTPHeaderField: "Authorization"), "Bearer " + token)
            XCTAssertFalse(req.httpShouldHandleCookies)
        }
        XCTAssertEqual(try Credentials(address: "https://example.org:8443", token: token).request().url?.port, 8443)
    }

    func testInvalidEndpointsAndPhoneTokens() {
        for url in ["http://example.org", "https:///pulse-edge", "https://name@example.org", "https://example.org/path",
                    "https://example.org/../pulse-edge", "https://example.org/pulse-edge#test",
                    "https://example.org?x=1", "https://example.org:0", "https://example.org\\@invalid.example",
                    "https://example.org:99999", "https://example.org/%70ulse-edge"] {
            XCTAssertThrowsError(try Credentials(address: url, token: token), url)
        }
        for value in [String(token.dropFirst()), token + "X", "z" + String(token.dropLast(2)) + "\nA", "123456789012345678901234"] {
            XCTAssertThrowsError(try Credentials(address: "https://example.org", token: value))
        }
    }

    func testRedirectsAndErrorClasses() throws {
        XCTAssertNoThrow(try Gateway.check(200))
        for code in [301, 302, 303, 307, 308, 404, 405] {
            XCTAssertThrowsError(try Gateway.check(code)) { XCTAssertEqual($0 as? DesktopError, .unsupported) }
        }
        for code in [401, 403] {
            XCTAssertThrowsError(try Gateway.check(code)) { XCTAssertEqual($0 as? DesktopError, .unauthorized) }
        }
        XCTAssertThrowsError(try Gateway.check(503)) { XCTAssertEqual($0 as? DesktopError, .temporarilyUnavailable) }
    }

    func testExplicitPairingAndReceipt() throws {
        let paste = try Pairing.paste("https://example.org/pulse-edge\r\nabcd-EFGH-2345 mnop-QRST\n")
        XCTAssertEqual(paste.address, "https://example.org")
        XCTAssertEqual(paste.code, "ABCDEFGH2345MNOPQRST")
        let pair = try Pairing(address: paste.address, code: paste.code)
        let request = try pair.request()
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(request.url?.absoluteString, "https://example.org/pulse-edge/desktop/pair")
        XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
        XCTAssertFalse(request.httpShouldHandleCookies)
        XCTAssertEqual(try JSONDecoder().decode([String:String].self, from: XCTUnwrap(request.httpBody)), ["code": paste.code])
        let receipt = try JSONEncoder().encode(["token": token])
        let bound = try pair.accept(receipt)
        XCTAssertEqual(try bound.request().url?.absoluteString, "https://example.org/pulse-edge/desktop")
        XCTAssertThrowsError(try pair.accept(Data(#"{"token":"wrong"}"#.utf8)))
        XCTAssertThrowsError(try pair.accept(receipt + Data(repeating: 32, count: 1024)))
    }

    func testUnsafePairingInputsAndExpiredCodes() {
        let custom = "https://example.org/custom/pulse-edge"
        let code = "ABCD-EFGH-IJKL-MNOP-QRST"
        XCTAssertThrowsError(try Pairing(address: custom, code: code)) {
            XCTAssertEqual($0 as? DesktopError, .pairAddress)
        }
        XCTAssertThrowsError(try Pairing.paste(custom + "\n" + code)) {
            XCTAssertEqual($0 as? DesktopError, .pairAddress)
            XCTAssertTrue(DesktopError.pairAddress.message.contains("未发送配对码"))
        }
        for value in ["", "https://example.org", "https://example.org\n\nABCDEFGHIJKLMNOPQRST",
                      "http://example.org\nABCDEFGHIJKLMNOPQRST", "https://example.org\nABCDEFGHIJKLMNOPQRS0",
                      "https://example.org\nABCDEFGHIJKLMNOPQRS1", "https://example.org\nABCDEFGHIJKLMNOPQRS8",
                      "https://example.org\nABCDEFGHIJKLMNOPQRSß", "https://example.org\nABCDEFGHIJKLMNOPQRST\nextra"] {
            XCTAssertThrowsError(try Pairing.paste(value))
        }
        XCTAssertThrowsError(try Gateway.check(401, pairing: true)) { XCTAssertEqual($0 as? DesktopError, .rejectedCode) }
        XCTAssertThrowsError(try Gateway.check(404, pairing: true)) { XCTAssertEqual($0 as? DesktopError, .unsupported) }
        XCTAssertThrowsError(try Gateway.check(307, pairing: true)) { XCTAssertEqual($0 as? DesktopError, .unsupported) }
    }

    func testNullsAndEmptyAreDistinctFromZero() throws {
        let value = try report
        XCTAssertEqual(value.rssUnread, 0)
        XCTAssertNil(value.nodes[1].measuredAt)
        XCTAssertNil(value.nodes[1].cpuPercent)
        XCTAssertEqual(value.subscriptions.first?.windows[1].remaining, 0)
        XCTAssertNil(value.subscriptions.first?.windows[1].resetsAt)
        XCTAssertTrue(value.nodes[0].isLive(at: value.generatedAt))
        XCTAssertTrue(value.nodes[0].isLive(at: value.generatedAt.addingTimeInterval(35)))
        XCTAssertFalse(value.nodes[0].isLive(at: value.generatedAt.addingTimeInterval(36)))
        let missing = try Report.decode(Data(sample.replacingOccurrences(of: "\"rssUnread\"", with: "\"other\"").utf8))
        XCTAssertNil(missing.rssUnread)
        let empty = try Report.decode(Data(#"{"version":1,"generatedAt":1700000000,"nodes":[],"subscriptions":[],"rssUnread":null}"#.utf8))
        XCTAssertTrue(empty.nodes.isEmpty)
    }

    func testCorruptOversizedAndDuplicatePayloads() {
        for (from, to) in [("12.3","-1"), ("87.4","101"), ("43.2","900"), ("\"idle\"","\"test\""),
                           ("\"version\":1","\"version\":2"), ("\"rssUnread\":0","\"rssUnread\":-1")] {
            XCTAssertThrowsError(try Report.decode(Data(sample.replacingOccurrences(of: from, with: to).utf8)))
        }
        XCTAssertThrowsError(try Report.decode(Data(repeating: 32, count: Gateway.byteLimit + 1)))
    }

    func testLateRepliesCannotCrossAccountOrRevocation() throws {
        var state = Session()
        let v = try report, now = v.generatedAt
        let a = state.start()
        let b = state.start()
        XCTAssertFalse(state.finish(a, .success(v), at: now))
        XCTAssertTrue(state.finish(b, .success(v), at: now))
        XCTAssertTrue(state.isRecent(at: now, interval: 60))
        XCTAssertFalse(state.isRecent(at: now.addingTimeInterval(95), interval: 60))
        let timeout = state.start()
        XCTAssertTrue(state.finish(timeout, .failure(.temporarilyUnavailable), at: now))
        XCTAssertEqual(state.report, v)
        XCTAssertFalse(state.isRecent(at: now, interval: 60))
        let revoked = state.start()
        XCTAssertTrue(state.finish(revoked, .failure(.unauthorized), at: now))
        XCTAssertNil(state.report)
        XCTAssertFalse(state.finish(revoked, .success(v), at: now))
        let stopped = state.start()
        state.stop()
        XCTAssertFalse(state.finish(stopped, .success(v), at: now))
        XCTAssertNil(state.report)
    }

    func testDeltaAndCounterRollover() {
        let old = Counters(time: 1, ticks: [1, 2, 3, 0],
                           links: ["en0": ByteCounts(received: UInt32.max - 1, sent: 10)], memoryPercent: 42)
        let new = Counters(time: 3, ticks: [11, 12, 83, 0],
                           links: ["en0": ByteCounts(received: 8, sent: 50),
                                   "en9": ByteCounts(received: 9000, sent: 8000)], memoryPercent: 49)
        let sample = new.measured(since: old)
        XCTAssertEqual(sample.cpu ?? 0, 20, accuracy: 0.001)
        XCTAssertEqual(sample.incoming, 5)
        XCTAssertEqual(sample.outgoing, 20)
        XCTAssertEqual(sample.memory, 49)
        XCTAssertNil(new.measured(since: nil).cpu)
        XCTAssertNil(new.measured(since: new).incoming)
    }

    func testRealMacSamplingWithoutPersistingDetails() {
        let previous = Counters.read()
        Thread.sleep(forTimeInterval: 0.4)
        let local = Counters.read().measured(since: previous)
        XCTAssertTrue((0...100).contains(local.memory ?? -1))
        XCTAssertTrue((0...100).contains(local.cpu ?? -1))
    }

    func testTrendHasGapsAndBoundedHistory() {
        var trace = Trace()
        let now = Date()
        trace.add(1, at: now)
        trace.add(2, at: now)
        trace.add(3, at: now.addingTimeInterval(50))
        XCTAssertEqual(trace.samples, [1, nil, 3])
        for n in 1...100 { trace.add(3, at: now.addingTimeInterval(Double(n + 50))) }
        XCTAssertEqual(trace.samples.count, 50)
    }

    func testIndependentMenuOrderAndPrivacy() throws {
        var options = Preferences()
        options.enabled = [.servers, .serverCPU, .unread]
        options.move(.serverCPU, by: -1)
        XCTAssertEqual(options.page(0), [.serverCPU, .servers])
        XCTAssertEqual(options.page(1), [.unread])
        XCTAssertEqual(options.page(2), options.page(0))
        options.rotate = false
        XCTAssertEqual(options.page(1), options.page(0))
        let v = try report
        var data = Dashboard(now: v.generatedAt, report: v, recent: true, local: MacSample(),
                             track: NowPlaying(title: "Private Title", playing: true), preferences: options)
        XCTAssertEqual(data.summary(.unread), "0")
        XCTAssertEqual(data.summary(.serverCPU), "12%")
        XCTAssertEqual(data.count, "1/2")
        let json = String(decoding: try JSONEncoder().encode(TileSnapshot(data)), as: UTF8.self)
        for field in ["Test Host", "Test Service", "Private Title", "test", "origin", "token"] {
            XCTAssertFalse(json.contains(field))
        }
        data.preferences.concealNames = false
        XCTAssertEqual(TileSnapshot(data).song, "Private Title")
        data.preferences.nodeID = "idle"
        XCTAssertEqual(data.summary(.serverCPU), "离线")
        let device = Tile(kind: .device, selection: "test")
        XCTAssertEqual(TileSnapshot(data, for: device).cpu, 12.3)
        data.preferences.accountID = "unknown"
        XCTAssertNil(data.bucket())
        data.preferences.windowLabel = "7d"
        let card = Tile(kind: .quota, selection: "sample", windowLabel: "7d")
        XCTAssertEqual(TileSnapshot(data, for: card).quota, 0)
        data.recent = false
        XCTAssertEqual(data.summary(.unread), "待更新")
    }

    func testPinRespectsOtherMenuChoicesAndFixedMode() {
        var settings = Preferences()
        settings.rotate = false
        settings.enabled = [.network, .music]
        settings.followDevice("pin")
        XCTAssertEqual(settings.page(4), [.serverCPU, .serverMemory])
        XCTAssertEqual(settings.active, [.serverCPU, .serverMemory, .network, .music])
        settings.followWindow("quota", label: "5h")
        settings.followWindow("quota", label: "7d")
        XCTAssertEqual(settings.page(0), [.quota, .serverCPU])
        XCTAssertEqual(settings.windowLabel, "7d")
        XCTAssertEqual(settings.order.count, Measure.allCases.count)
        settings.followWindow("", label: "7d")
        XCTAssertEqual(settings.windowLabel, "")
        XCTAssertEqual(settings.nodeID, "pin")
    }

    func testSwitchClearsChoicesWithoutRemovingCards() throws {
        var prefs = Preferences()
        prefs.nodeID = "cloud"
        prefs.accountID = "sample"
        prefs.windowLabel = "7d"
        prefs.widgetSharing = true
        prefs.cards = [Tile(kind: .device, selection: "server"), Tile(kind: .quota, selection: "account")]
        prefs.clearSelections()
        XCTAssertEqual(prefs.cards.map(\.selection), ["", ""])
        XCTAssertFalse(prefs.widgetSharing)
        XCTAssertTrue(prefs.nodeID.isEmpty && prefs.accountID.isEmpty && prefs.windowLabel.isEmpty)
        let data = try JSONEncoder().encode(prefs)
        XCTAssertEqual(Preferences.restore(data), prefs)
        XCTAssertEqual(Preferences.restore(Data([1,2,3])), Preferences())
    }
}
