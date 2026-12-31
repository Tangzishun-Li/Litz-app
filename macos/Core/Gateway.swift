import Foundation

enum DesktopError: Error, Equatable {
    case address, token, unauthorized, unsupported, temporarilyUnavailable, invalidData, keychain
    case pairAddress, badCode, rejectedCode, pairResponseLost, pairNotSaved

    var message: String {
        switch self {
        case .address: return "请填写 HTTPS 域名，可带 /pulse-edge，不能包含账号、参数或其他路径。"
        case .token: return "请使用服务器生成的 43 位 Mac 专用令牌。"
        case .unauthorized: return "令牌已失效，请重新连接。手机绑定不受影响。"
        case .unsupported: return "这个地址未提供 Mac 只读接口，请检查网关版本和地址。"
        case .temporarilyUnavailable: return "暂时连不上服务器，请检查网络或稍后刷新。"
        case .invalidData: return "服务器返回了无法识别的数据，请检查网关版本。"
        case .keychain: return "无法访问本机钥匙串，请解锁后再试。"
        case .pairAddress: return "当前支持 /pulse-edge，未发送配对码。请核对手机上的 HTTPS 地址，不能包含账号、参数或其他路径。"
        case .badCode: return "请填写 20 位旧式配对码，或粘贴两行配对信息。"
        case .rejectedCode: return "请核对旧式配对码是否有效。手机选择权限后生成的码请在 Litz Desktop 使用。"
        case .pairResponseLost: return "未收到有效配对结果，未自动重试。请先检查网络并核对旧绑定状态。"
        case .pairNotSaved: return "服务器已配对，但钥匙串未能保存。请在手机上撤销本次访问，解锁钥匙串后用新码再试。"
        }
    }
}

private enum Endpoint {
    static func validate(_ address: String) throws -> String {
        let text = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.utf8.count <= 1024,
              !text.contains("\\"),
              text.unicodeScalars.allSatisfy({ !CharacterSet.whitespacesAndNewlines.union(.controlCharacters).contains($0) }),
              var parts = URLComponents(string: text),
              parts.scheme?.lowercased() == "https",
              let host = parts.host, !host.isEmpty, !host.contains("%"),
              parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil,
              !(parts.percentEncodedHost ?? "").contains("%"),
              ["", "/", "/pulse-edge", "/pulse-edge/"].contains(parts.percentEncodedPath),
              (1...65535).contains(parts.port ?? 443),
              let originalURL = parts.url, originalURL.host != nil
        else { throw DesktopError.address }
        parts.scheme = "https"
        parts.path = ""
        guard let absolute = parts.url?.absoluteString else { throw DesktopError.address }
        return absolute
    }

    static func request(_ origin: String, pairing: Bool) throws -> URLRequest {
        let path = pairing ? "/pulse-edge/desktop/pair" : "/pulse-edge/desktop"
        guard let url = URL(string: origin + path) else { throw DesktopError.address }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        request.httpShouldHandleCookies = false
        return request
    }
}

/// Codes are deliberately never Codable. Their only use is one explicit, fresh POST.
struct Pairing {
    let origin: String
    private let code: String

    init(address: String, code: String) throws {
        do { origin = try Endpoint.validate(address) }
        catch { throw DesktopError.pairAddress }
        guard code.utf8.count <= 96 else { throw DesktopError.badCode }
        let ascii = code.utf8.filter { $0 != 45 && $0 != 32 }
        guard ascii.count == 20, ascii.allSatisfy({
            (65...90).contains($0) || (97...122).contains($0) || (50...55).contains($0)
        }) else { throw DesktopError.badCode }
        self.code = String(decoding: ascii, as: UTF8.self).uppercased()
    }

    static func paste(_ value: String) throws -> (address: String, code: String) {
        guard value.utf8.count <= 1200 else { throw DesktopError.badCode }
        let lines = value.trimmingCharacters(in: .whitespacesAndNewlines).split(
            omittingEmptySubsequences: false, whereSeparator: { $0.isNewline })
        guard lines.count == 2 else { throw DesktopError.badCode }
        let item = try Pairing(address: String(lines[0]), code: String(lines[1]))
        return (item.origin, item.code)
    }

    func request() throws -> URLRequest {
        var result = try Endpoint.request(origin, pairing: true)
        result.httpMethod = "POST"
        result.httpBody = try JSONEncoder().encode(["code": code])
        result.setValue("application/json", forHTTPHeaderField: "Content-Type")
        return result
    }

    func accept(_ data: Data) throws -> Credentials {
        struct Receipt: Decodable { let token: String }
        guard data.count <= 1024, let receipt = try? JSONDecoder().decode(Receipt.self, from: data),
              receipt.token.utf8.count == 43,
              let login = try? Credentials(address: origin, token: receipt.token)
        else { throw DesktopError.pairResponseLost }
        return login
    }
}

/// Only ever persisted as a single Keychain item so an address change cannot reuse a previous secret.
struct Credentials: Codable {
    let origin: String
    private let token: String

    init(address: String, token: String) throws {
        self.origin = try Endpoint.validate(address)
        let cleaned = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard cleaned.utf8.count == 43, cleaned.utf8.allSatisfy({
            (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 95
        }) else { throw DesktopError.token }
        self.token = cleaned
    }

    private enum CodingKeys: String, CodingKey { case origin, token }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        try self.init(address: values.decode(String.self, forKey: .origin), token: values.decode(String.self, forKey: .token))
    }

    func request() throws -> URLRequest {
        var request = try Endpoint.request(origin, pairing: false)
        request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        return request
    }
}

struct MeterNode: Codable, Identifiable, Equatable {
    let id: String
    let name: String
    let online: Bool
    let cpuPercent: Double?
    let memoryPercent: Double?
    let measuredAt: Date?

    func isLive(at now: Date) -> Bool {
        guard online, let time = measuredAt else { return false }
        return (-35...35).contains(now.timeIntervalSince(time))
    }
}

struct QuotaWindow: Codable, Equatable {
    let label: String
    let remaining: Double
    let resetsAt: Date?
}

struct QuotaAccount: Codable, Identifiable, Equatable {
    let id: String
    let name: String
    let measuredAt: Date
    let windows: [QuotaWindow]
}

struct Report: Codable, Equatable {
    let version: Int
    let generatedAt: Date
    let nodes: [MeterNode]
    let subscriptions: [QuotaAccount]
    let rssUnread: Int?

    private static func validName(_ value: String) -> Bool {
        !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && value.utf8.count <= 512
            && value.rangeOfCharacter(from: .controlCharacters) == nil
    }

    static func decode(_ data: Data) throws -> Report {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .secondsSince1970
        guard data.count <= Gateway.byteLimit,
              let report = try? decoder.decode(Report.self, from: data) else { throw DesktopError.invalidData }
        guard report.version == 1 else { throw DesktopError.unsupported }
        let timeRange: ClosedRange<TimeInterval> = 0...253402300799
        guard timeRange.contains(report.generatedAt.timeIntervalSince1970),
              report.nodes.count <= 256, report.subscriptions.count <= 128,
              Set(report.nodes.map(\.id)).count == report.nodes.count,
              Set(report.subscriptions.map(\.id)).count == report.subscriptions.count,
              (report.rssUnread ?? 0) >= 0 else { throw DesktopError.invalidData }
        for node in report.nodes {
            guard validName(node.id), validName(node.name),
                  (0...100).contains(node.cpuPercent ?? 0), (0...100).contains(node.memoryPercent ?? 0),
                  timeRange.contains(node.measuredAt?.timeIntervalSince1970 ?? 0)
            else { throw DesktopError.invalidData }
        }
        for account in report.subscriptions {
            guard validName(account.id), validName(account.name), account.windows.count <= 32,
                  timeRange.contains(account.measuredAt.timeIntervalSince1970)
            else { throw DesktopError.invalidData }
            for window in account.windows {
                guard validName(window.label), (0...100).contains(window.remaining),
                      timeRange.contains(window.resetsAt?.timeIntervalSince1970 ?? 0)
                else { throw DesktopError.invalidData }
            }
        }
        return report
    }
}

private final class NoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

enum Gateway {
    static let byteLimit = 256 * 1024

    #if SWIFT_PACKAGE
    // The native app is built without SwiftPM. Its transport never accepts a replacement protocol.
    static var fixtureProtocol: AnyClass?
    #endif

    static func check(_ code: Int, pairing: Bool = false) throws {
        switch code {
        case 200: return
        case 401, 403: throw (pairing ? DesktopError.rejectedCode : DesktopError.unauthorized)
        case 300...399, 404, 405: throw DesktopError.unsupported
        default: throw DesktopError.temporarilyUnavailable
        }
    }

    static func fetch(_ credentials: Credentials) async throws -> Report {
        let data = try await perform(credentials.request(), pairing: false)
        return try Report.decode(data)
    }

    static func pair(_ item: Pairing) async throws -> Credentials {
        do {
            let data = try await perform(item.request(), pairing: true)
            return try item.accept(data)
        } catch let error as DesktopError where error == .rejectedCode || error == .unsupported {
            throw error
        } catch { throw DesktopError.pairResponseLost }
    }

    private static func perform(_ request: URLRequest, pairing: Bool) async throws -> Data {
        let limit = pairing ? 1024 : byteLimit
        let configuration = URLSessionConfiguration.ephemeral
        #if SWIFT_PACKAGE
        if let fixtureProtocol { configuration.protocolClasses = [fixtureProtocol] }
        #endif
        configuration.urlCache = nil
        configuration.httpShouldSetCookies = false
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        configuration.timeoutIntervalForResource = 15
        let session = URLSession(configuration: configuration, delegate: NoRedirects(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (bytes, response) = try await session.bytes(for: request)
        guard let http = response as? HTTPURLResponse, http.url == request.url else { throw DesktopError.invalidData }
        try check(http.statusCode, pairing: pairing)
        guard response.expectedContentLength <= Int64(limit) else { throw DesktopError.invalidData }
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { throw DesktopError.invalidData }
            data.append(byte)
        }
        return data
    }
}
