import XCTest
import CoreImage
import CryptoKit
import Foundation
import Security
@testable import LitzComputer

private func invitation(_ host: String = "100.64.0.42",
                        pin: String = String(repeating: "a", count: 64)) -> String {
    "LITZPC1|\(host)|47126|\(pin)|" + String(repeating: "b", count: 64)
}

final class ComputerTests: XCTestCase {
    func testInvitationsAreCanonicalPrivateEndpointsAndRedacted() throws {
        for host in ["100.64.0.0", "100.127.255.255", "100.64.0.42"] {
            let link = try PCLink("  " + invitation(host) + "\r\n")
            XCTAssertEqual(link.host, host)
            XCTAssertEqual(link.serialized, Data(invitation(host).utf8))
            XCTAssertEqual(String(reflecting: link), "PCLink(redacted)")
            XCTAssertTrue(Mirror(reflecting: link).children.isEmpty)
        }
        for host in ["100.63.255.255", "100.128.0.0", "192.0.2.1", "127.0.0.1", "100.64.0.01",
                     "100.64.256.2", "100.64.0.+1", "::1", "computer.invalid", "100.64.0.1:47126",
                     "100.64.0.1\n", "100.64.0.1/path", "100.64.0.1@host", "１００.64.1.2"] {
            XCTAssertThrowsError(try PCLink(invitation(host)))
        }
        let value = invitation()
        for text in [value + "|", String(value.dropLast()), value.uppercased(),
                     value.replacingOccurrences(of: "47126", with: "443"),
                     value.replacingOccurrences(of: "LITZPC1", with: "LITZPC2"),
                     invitation(pin: String(repeating: "Z", count: 64)), value + "\r\nExtra: value"] {
            XCTAssertThrowsError(try PCLink(text))
        }
    }

    func testOnlyFourEmptyRequestsAndNoToggle() throws {
        let link = try PCLink(invitation())
        let expected = ["/v1/status", "/v1/rustdesk/start", "/v1/bettbox/system", "/v1/bettbox/tun"]
        XCTAssertEqual(PCCommand.allCases.map(\.rawValue), expected)
        for command in PCCommand.allCases {
            let method = command == .status ? "GET" : "POST"
            let length = command == .status ? "" : "Content-Length: 0\r\n"
            let request = "\(method) \(command.rawValue) HTTP/1.1\r\nHost: 100.64.0.42:47126\r\n"
                + "Authorization: Bearer " + String(repeating: "b", count: 64)
                + "\r\nAccept: application/json\r\n" + length + "Connection: close\r\n\r\n"
            XCTAssertEqual(link.request(command), Data(request.utf8))
            XCTAssertEqual(command.timeout, command == .status ? 4 : 12)
        }
    }

    func testAuthenticatedCiphertextCannotBeMovedOrModified() throws {
        let key = SymmetricKey(size: .bits256)
        let link = try PCLink(invitation())
        var bytes = try PCVault.seal(link, using: key)
        XCTAssertNil(bytes.range(of: link.serialized))
        XCTAssertNotEqual(bytes, try PCVault.seal(link, using: key))
        XCTAssertEqual(try PCVault.open(bytes, using: key).serialized, link.serialized)
        XCTAssertThrowsError(try PCVault.open(bytes, using: SymmetricKey(size: .bits256)))
        bytes[6] ^= 1
        XCTAssertThrowsError(try PCVault.open(bytes, using: key))
    }

    func testQRImageInputHasSizeLimitsAndAcceptsOneSyntheticCode() throws {
        let generator = try XCTUnwrap(CIFilter(name: "CIQRCodeGenerator"))
        generator.setValue(Data(invitation().utf8), forKey: "inputMessage")
        let code = try XCTUnwrap(generator.outputImage)
        let enlarged = code.transformed(by: CGAffineTransform(scaleX: 8, y: 8))
        let background = CIImage(color: .white).cropped(to: enlarged.extent.insetBy(dx: -40, dy: -40))
        let picture = enlarged.composited(over: background)
        let context = CIContext(options: [.useSoftwareRenderer: true])
        let data = try XCTUnwrap(context.pngRepresentation(of: picture, format: .RGBA8,
                                                          colorSpace: CGColorSpaceCreateDeviceRGB()))
        XCTAssertEqual(PCCodeImage.read(data), invitation())
        XCTAssertNil(PCCodeImage.read(Data(invitation().utf8)))
        XCTAssertNil(PCCodeImage.read(Data(count: 8 * 1024 * 1024 + 1)))
    }

    private var valid: String { #"{"v":1,"code":"ok","rustdesk":"running","mode":"system"}"# }

    private func message(_ body: String, extra: String = "") -> String {
        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
            + extra + "Content-Length: \(body.utf8.count)\r\n\r\n" + body
    }

    func testReplyIsBoundedAndAcceptsFragmentedTLSRecords() throws {
        var parser = PCResponse()
        let data = Data(message(valid).utf8)
        for byte in data.dropLast() {
            XCTAssertNil(try parser.append(Data([byte]), for: .start))
        }
        XCTAssertEqual(try parser.append(Data(data.suffix(1)), for: .start),
                       PCStatus(rustDesk: .running, mode: .system))
        for extra in ["Content-length: 1\r\n", "Transfer-Encoding: chunked\r\n", "Content-Encoding: gzip\r\n",
                      "Location: https://redirect.invalid/\r\n", "Connection: keep-alive\r\n"] {
            var broken = PCResponse()
            XCTAssertThrowsError(try broken.append(Data(message(valid, extra: extra).utf8), for: .status))
        }
        for text in [message(valid) + "x", message(valid).replacingOccurrences(of: "200 OK", with: "302 Found"),
                     message(valid).replacingOccurrences(of: "application/json", with: "text/html"),
                     message(String(repeating: "a", count: 2049)), String(repeating: "a", count: 8192)] {
            var broken = PCResponse()
            XCTAssertThrowsError(try broken.append(Data(text.utf8), for: .status))
        }
    }

    func testStatusRequiresVersionHTTPCodeAndRequestedState() throws {
        let bytes = Data(valid.utf8)
        XCTAssertEqual(try PCStatus.decode(bytes, http: 200, for: .system).rustDesk, .running)
        let already = valid.replacingOccurrences(of: "ok", with: "already")
        XCTAssertEqual(try PCStatus.decode(Data(already.utf8), http: 200, for: .start).mode, .system)
        XCTAssertThrowsError(try PCStatus.decode(bytes, http: 200, for: .tun)) {
            XCTAssertEqual($0 as? PCProblem, .unconfirmed)
        }
        for value in ["stopped", "disabled", "missing", "unknown"] {
            let changed = Data(valid.replacingOccurrences(of: "running", with: value).utf8)
            XCTAssertThrowsError(try PCStatus.decode(changed, http: 200, for: .start))
        }
        for value in [valid.replacingOccurrences(of: "1", with: "2"),
                      valid.replacingOccurrences(of: "system", with: "extra"),
                      #"{"v":1,"code":"ok"}"#] {
            XCTAssertThrowsError(try PCStatus.decode(Data(value.utf8), http: 200, for: .status))
        }
        let failures: [(Int, String, PCProblem)] = [
            (401, "unauthorized", .unauthorized), (403, "denied", .denied), (409, "busy", .busy),
            (409, "rolled_back", .rolledBack), (503, "unavailable", .unavailable), (504, "timeout", .timeout),
            (502, "failed", .failed),
        ]
        for (http, code, error) in failures {
            let failed = Data("{\"v\":1,\"code\":\"\(code)\"}".utf8)
            XCTAssertThrowsError(try PCStatus.decode(failed, http: http, for: .status)) {
                XCTAssertEqual($0 as? PCProblem, error)
            }
            XCTAssertThrowsError(try PCStatus.decode(failed, http: 200, for: .status))
            XCTAssertThrowsError(try PCStatus.decode(bytes, http: http, for: .status))
        }
    }

    func testOnlySentBettboxFailuresLeaveModeUnconfirmed() {
        let failed = Data(#"{"v":1,"code":"failed"}"#.utf8)
        let reverted = Data(#"{"v":1,"code":"rolled_back"}"#.utf8)
        for command in PCCommand.allCases {
            XCTAssertThrowsError(try PCStatus.decode(failed, http: 502, for: command)) { error in
                guard let problem = error as? PCProblem else { return XCTFail("Unexpected error") }
                XCTAssertEqual(PCChannel.report(problem, for: command, sent: false), .failed)
                let issue = PCChannel.report(problem, for: command, sent: true)
                switch command {
                case .system, .tun:
                    XCTAssertEqual(issue, .modeUnconfirmed)
                    XCTAssertEqual(issue.message, "模式未确认，请先刷新")
                case .start, .status:
                    XCTAssertEqual(issue, .failed)
                }
            }
            XCTAssertThrowsError(try PCStatus.decode(reverted, http: 409, for: command)) { error in
                guard let problem = error as? PCProblem else { return XCTFail("Unexpected error") }
                XCTAssertEqual(PCChannel.report(problem, for: command, sent: true), .rolledBack)
            }
        }
    }

    func testTransportFailureIsAmbiguousOnlyAfterAnActionWasSent() {
        for error in [PCProblem.timeout, .offline, .invalidReply] {
            XCTAssertEqual(PCChannel.report(error, for: .status, sent: true), error)
            for action in [PCCommand.start, .tun, .system] {
                XCTAssertEqual(PCChannel.report(error, for: action, sent: false), error)
                XCTAssertEqual(PCChannel.report(error, for: action, sent: true), .unconfirmed)
                XCTAssertEqual(PCChannel.report(.denied, for: action, sent: true), .denied)
            }
        }
    }

    func testPinnedLeafAndIPAddressAreBothRequired() throws {
        // Make a disposable, one-day certificate. No key is retained and no network is used.
        let config = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let settings = """
        [req]
        prompt=no
        distinguished_name=dn
        x509_extensions=ssl
        [dn]
        CN=fixture.invalid
        [ssl]
        basicConstraints=critical,CA:FALSE
        keyUsage=critical,digitalSignature,keyEncipherment
        extendedKeyUsage=serverAuth
        subjectAltName=IP:100.64.0.42
        """
        try Data(settings.utf8).write(to: config)
        defer { try? FileManager.default.removeItem(at: config) }
        let task = Process()
        task.executableURL = URL(fileURLWithPath: "/usr/bin/openssl")
        task.arguments = ["req", "-x509", "-sha256", "-nodes", "-newkey", "rsa:2048", "-days", "1",
                          "-config", config.path, "-keyout", "/dev/null", "-outform", "DER"]
        let pipe = Pipe()
        task.standardOutput = pipe
        task.standardError = FileHandle.nullDevice
        try task.run()
        let der = pipe.fileHandleForReading.readDataToEndOfFile()
        task.waitUntilExit()
        XCTAssertEqual(task.terminationStatus, 0)
        let leaf = try XCTUnwrap(SecCertificateCreateWithData(nil, der as CFData))
        let pin = SHA256.hash(data: der).map { String(format: "%02x", $0) }.joined()
        func accepts(_ invite: String) throws -> Bool {
            var trust: SecTrust?
            let status = SecTrustCreateWithCertificates(leaf, SecPolicyCreateBasicX509(), &trust)
            XCTAssertEqual(status, errSecSuccess)
            return try PCTrust.accepts(XCTUnwrap(trust), for: PCLink(invite))
        }
        XCTAssertTrue(try accepts(invitation(pin: pin)))
        XCTAssertFalse(try accepts(invitation("100.64.0.43", pin: pin)))
        XCTAssertFalse(try accepts(invitation()))
    }
}

@MainActor
private final class SyntheticComputer {
    var stored: PCLink?
    var commands: [PCCommand] = []
    var events = [String]()
    var output = PCStatus(rustDesk: .stopped, mode: .system)
    var failure: PCProblem?
    var locked = false
    var statusPaused: (() async -> Void)?

    func app() -> PCControls {
        PCControls(preferences: nil, exchange: { link, command in
            self.events.append(command.rawValue)
            self.commands.append(command)
            if let failure = self.failure { throw failure }
            if command == .status { await self.statusPaused?() }
            return self.output
        }, storage: { action in
            if self.locked { throw PCProblem.keychain }
            switch action {
            case .read: self.events.append("read")
            case .write(let link):
                self.events.append("write")
                self.stored = link
            case .remove:
                self.events.append("remove")
                self.stored = nil
            }
            return self.stored
        })
    }
}

extension ComputerTests {
    @MainActor
    func testBindingRequiresGETBeforeWriteAndRetainsExistingConnectionOnFailure() async throws {
        let fixture = SyntheticComputer()
        let controls = fixture.app()
        await controls.connect(try PCLink(invitation()))
        XCTAssertTrue(controls.linked)
        XCTAssertEqual(fixture.events, ["/v1/status", "write"])
        XCTAssertEqual(controls.status, fixture.output)
        XCTAssertEqual(controls.maskedAddress, "100.•••.•••.42")

        let other = try PCLink(invitation("100.64.0.43"))
        fixture.failure = .certificate
        await controls.connect(other)
        XCTAssertEqual(controls.issue, .certificate)
        XCTAssertEqual(fixture.stored?.host, "100.64.0.42")
        XCTAssertEqual(fixture.events, ["/v1/status", "write", "/v1/status"])
        fixture.failure = nil
        fixture.locked = true
        await controls.connect(other)
        XCTAssertEqual(controls.issue, .keychain)
        XCTAssertEqual(controls.maskedAddress, "100.•••.•••.42")

        fixture.locked = false
        let reopened = fixture.app()
        await reopened.restore()
        XCTAssertTrue(reopened.linked)
        XCTAssertNil(reopened.status)
        XCTAssertEqual(fixture.commands, [.status, .status, .status])
        await reopened.forget()
        XCTAssertNil(fixture.stored)
        XCTAssertFalse(reopened.linked)
        XCTAssertNil(reopened.checkedAt)
        await reopened.perform(.start)
        await reopened.switchMode()
        XCTAssertEqual(fixture.commands.count, 3)
    }

    @MainActor
    func testLockedVaultDoesNotPermitRequestsAndCanRecoverOrForget() async throws {
        let fixture = SyntheticComputer()
        fixture.stored = try PCLink(invitation())
        fixture.locked = true
        let controls = fixture.app()
        await controls.restore()
        XCTAssertFalse(controls.linked)
        XCTAssertTrue(controls.locked)
        await controls.perform(.status)
        XCTAssertTrue(fixture.commands.isEmpty)
        fixture.locked = false
        await controls.restore()
        XCTAssertTrue(controls.linked)
        fixture.locked = true
        await controls.forget()
        XCTAssertFalse(controls.linked)
        XCTAssertTrue(controls.locked)
        XCTAssertEqual(controls.issue, .keychain)
        fixture.locked = false
        await controls.forget()
        XCTAssertFalse(controls.locked)
        XCTAssertNil(fixture.stored)
    }

    @MainActor
    func testMenuAlwaysUsesNewReadAndExplicitTargetEvenWhenDisplayIsStale() async throws {
        let fixture = SyntheticComputer()
        fixture.stored = try PCLink(invitation())
        let controls = fixture.app()
        await controls.restore()
        // The device has changed mode independently since the previous observation.
        fixture.output = PCStatus(rustDesk: .running, mode: .tun)
        await controls.perform(.status)
        fixture.output = PCStatus(rustDesk: .running, mode: .system)
        await controls.switchMode()
        XCTAssertEqual(fixture.commands, [.status, .status, .tun])
        XCTAssertEqual(controls.issue, .unconfirmed)
        XCTAssertNil(controls.status)
        XCTAssertNil(controls.notice)
        fixture.output = PCStatus(rustDesk: .running, mode: .tun)
        await controls.switchMode()
        XCTAssertEqual(Array(fixture.commands.suffix(2)), [.status, .system])
        fixture.output = PCStatus(rustDesk: .running, mode: .unknown)
        await controls.switchMode()
        XCTAssertEqual(controls.issue, .unknownMode)
        XCTAssertEqual(fixture.commands.count, 6)
        XCTAssertEqual(fixture.commands.last, .status)
        fixture.output = PCStatus(rustDesk: .running, mode: .tun)
        await controls.perform(.tun)
        XCTAssertEqual(controls.status?.mode, .tun)
        XCTAssertNil(controls.issue)
        XCTAssertEqual(fixture.commands.count, 7)
    }

    @MainActor
    func testModeNotConfirmedClearsStaleStatusAndWaitsForManualRefresh() async throws {
        let fixture = SyntheticComputer()
        fixture.stored = try PCLink(invitation())
        let controls = fixture.app()
        await controls.restore()
        // The menu's initial GET succeeds. Only its subsequent POST fails.
        fixture.statusPaused = { [weak fixture] in fixture?.failure = .modeUnconfirmed }
        await controls.switchMode()
        XCTAssertEqual(fixture.commands, [.status, .tun])
        XCTAssertNil(controls.checkedAt)
        XCTAssertNil(controls.status)
        XCTAssertNil(controls.notice)
        XCTAssertEqual(controls.issue?.message, "模式未确认，请先刷新")
        fixture.statusPaused = nil
        fixture.failure = nil
        fixture.output = PCStatus(rustDesk: .stopped, mode: .tun)
        await controls.perform(.status)
        XCTAssertEqual(fixture.commands, [.status, .tun, .status])
        XCTAssertNil(controls.issue)
        XCTAssertEqual(controls.status?.mode, .tun)
        // The window's explicit target uses the same feedback, without a retry.
        fixture.failure = .modeUnconfirmed
        await controls.perform(.system)
        XCTAssertEqual(fixture.commands, [.status, .tun, .status, .system])
        XCTAssertNil(controls.status)
        XCTAssertEqual(controls.issue, .modeUnconfirmed)
    }

    @MainActor
    func testSwitchesAreIndependentAndInterruptedPOSTNeverReplays() async throws {
        let fixture = SyntheticComputer()
        fixture.stored = try PCLink(invitation())
        let controls = fixture.app()
        await controls.restore()
        controls.allowMode = false
        await controls.switchMode()
        await controls.perform(.system)
        await controls.perform(.tun)
        XCTAssertTrue(fixture.commands.isEmpty)
        fixture.output = PCStatus(rustDesk: .running, mode: .system)
        await controls.perform(.start)
        XCTAssertEqual(controls.status?.rustDesk, .running)
        controls.allowStart = false
        await controls.perform(.start)
        XCTAssertEqual(controls.issue, .hidden)
        XCTAssertEqual(fixture.commands, [.start])
        controls.allowMode = true
        fixture.failure = .unconfirmed
        await controls.perform(.tun)
        XCTAssertEqual(fixture.commands, [.start, .tun])
        XCTAssertEqual(controls.issue, .unconfirmed)
        XCTAssertNil(controls.checkedAt)
        fixture.failure = .unauthorized
        await controls.switchMode()
        XCTAssertEqual(controls.issue, .unauthorized)
        XCTAssertEqual(fixture.commands, [.start, .tun, .status])
    }

    @MainActor
    func testConcurrentMenuAndWindowCommandsCannotRaceOrPostAfterDisabling() async throws {
        let fixture = SyntheticComputer()
        fixture.stored = try PCLink(invitation())
        let controls = fixture.app()
        await controls.restore()
        let entered = expectation(description: "GET dispatched")
        var gate: CheckedContinuation<Void, Never>?
        fixture.statusPaused = {
            await withCheckedContinuation { waiter in
                gate = waiter
                entered.fulfill()
            }
        }
        let first = Task { await controls.switchMode() }
        await fulfillment(of: [entered], timeout: 3)
        XCTAssertTrue(controls.busy)
        await controls.perform(.start)
        await controls.switchMode()
        controls.allowMode = false
        gate?.resume()
        await first.value
        XCTAssertEqual(fixture.commands, [.status])
        XCTAssertFalse(controls.busy)
    }
}
