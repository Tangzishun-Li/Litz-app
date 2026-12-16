import Foundation
import XCTest
@testable import LitzCore

private final class Offline: URLProtocol {
    static let lock = NSLock()
    private static var calls = [URLRequest]()
    private static var responseCode = 200
    private static var payload = Data()
    private static var interrupted = false

    static func prepare(_ code: Int, data: Data = Data(), disconnect: Bool = false) {
        lock.lock()
        defer { lock.unlock() }
        calls = []
        responseCode = code
        payload = data
        interrupted = disconnect
    }

    static func requests() -> [URLRequest] {
        lock.lock()
        defer { lock.unlock() }
        return calls
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        Self.lock.lock()
        Self.calls.append(request)
        let code = Self.responseCode, data = Self.payload, lost = Self.interrupted
        Self.lock.unlock()
        guard !lost, let url = request.url,
              let response = HTTPURLResponse(url: url, statusCode: code, httpVersion: "HTTP/1.1",
                                             headerFields: ["Content-Type": "application/json"]) else {
            client?.urlProtocol(self, didFailWithError: URLError(.networkConnectionLost))
            return
        }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        if !data.isEmpty { client?.urlProtocol(self, didLoad: data) }
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}

final class ExchangeTests: XCTestCase {
    private let placeholder = String(repeating: "M", count: 43)
    private let address = "https://desktop.invalid/pulse-edge"
    private let code = "ABCD-EFGH-IJKL-MNOP-QRST"

    override func setUp() {
        super.setUp()
        Gateway.fixtureProtocol = Offline.self
    }

    override func tearDown() {
        Gateway.fixtureProtocol = nil
        super.tearDown()
    }

    func testExchangeThenReadUsesDifferentCredentials() async throws {
        Offline.prepare(200, data: try JSONEncoder().encode(["token": placeholder]))
        let pairing = try Pairing(address: address, code: code)
        let credentials = try await Gateway.pair(pairing)
        let post = try XCTUnwrap(Offline.requests().first)
        XCTAssertEqual(Offline.requests().count, 1)
        XCTAssertEqual(post.httpMethod, "POST")
        XCTAssertEqual(post.url?.absoluteString, address + "/desktop/pair")
        XCTAssertNil(post.value(forHTTPHeaderField: "Authorization"))

        let fixture = #"{"version":1,"generatedAt":1700000000,"nodes":[],"subscriptions":[],"rssUnread":12}"#
        Offline.prepare(200, data: Data(fixture.utf8))
        let content = try await Gateway.fetch(credentials)
        XCTAssertEqual(content.rssUnread, 12)
        let get = try XCTUnwrap(Offline.requests().first)
        XCTAssertEqual(get.url?.absoluteString, address + "/desktop")
        XCTAssertEqual(get.httpMethod, "GET")
        XCTAssertEqual(get.value(forHTTPHeaderField: "Authorization"), "Bearer " + placeholder)
        XCTAssertNil(get.value(forHTTPHeaderField: "Cookie"))
    }

    func testLostOrRejectedPairingNeverResends() async throws {
        let request = try Pairing(address: address, code: code)
        for status in [0, 401, 404, 500, 200] {
            Offline.prepare(status, data: Data(repeating: 65, count: 1025), disconnect: status == 0)
            do {
                _ = try await Gateway.pair(request)
                XCTFail("Should not accept a failed redemption")
            } catch {
                let expected: DesktopError = status == 401 ? .rejectedCode : status == 404 ? .unsupported : .pairResponseLost
                XCTAssertEqual(error as? DesktopError, expected)
            }
            XCTAssertEqual(Offline.requests().count, 1)
        }
    }
}
