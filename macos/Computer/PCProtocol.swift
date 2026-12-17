import Foundation

/// Only the device that issued the invitation can receive these credentials.
/// No URL, command string, proxy, path or port is supplied by the UI.
struct PCLink: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable, Sendable {
    static let port: UInt16 = 47126
    let host: String
    let fingerprint: String
    private let token: String

    init(_ text: String) throws {
        guard text.utf8.count <= 192, text.utf8.allSatisfy({ $0 < 128 }) else { throw PCProblem.invalidLink }
        let fields = text.trimmingCharacters(in: .whitespacesAndNewlines)
            .split(separator: "|", omittingEmptySubsequences: false).map(String.init)
        func hex(_ value: String) -> Bool {
            value.utf8.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
        }
        guard fields.count == 5, fields[0] == "LITZPC1", fields[2] == String(Self.port),
              hex(fields[3]), hex(fields[4]) else { throw PCProblem.invalidLink }
        let parts = fields[1].split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4, parts[0] == "100", let second = UInt8(parts[1]), (64...127).contains(second),
              parts.allSatisfy({ raw in
                  guard let n = UInt8(raw) else { return false }
                  return String(n) == String(raw)
              }) else { throw PCProblem.invalidLink }
        host = fields[1]
        fingerprint = fields[3]
        token = fields[4]
    }

    var description: String { "PCLink(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, unlabeledChildren: [Any]()) }

    var serialized: Data {
        Data("LITZPC1|\(host)|\(Self.port)|\(fingerprint)|\(token)".utf8)
    }

    /// Called only after the TLS verifier and Network.framework have both accepted this connection.
    func request(_ command: PCCommand) -> Data {
        let method = command == .status ? "GET" : "POST"
        let size = command == .status ? "" : "Content-Length: 0\r\n"
        let head = "\(method) \(command.rawValue) HTTP/1.1\r\nHost: \(host):\(Self.port)\r\n"
        return Data((head + "Authorization: Bearer \(token)\r\nAccept: application/json\r\n"
            + size + "Connection: close\r\n\r\n").utf8)
    }
}

enum PCCommand: String, CaseIterable, Sendable {
    case status = "/v1/status"
    case start = "/v1/rustdesk/start"
    case system = "/v1/bettbox/system"
    case tun = "/v1/bettbox/tun"

    var timeout: Int { self == .status ? 4 : 12 }
}

enum PCProblem: Error, Equatable, Sendable {
    case invalidLink, keychain, offline, timeout, certificate, invalidReply, unauthorized, denied
    case busy, unavailable, failed, rolledBack, unconfirmed, modeUnconfirmed, unknownMode, hidden

    var message: String {
        switch self {
        case .invalidLink: return "请使用「Litz 电脑助手」为这台 Mac 生成的连接串或二维码图片。"
        case .keychain: return "无法访问这台 Mac 的电脑凭据，请检查钥匙串权限。"
        case .offline: return "电脑未响应，请检查两端的 Tailscale 和「Litz 电脑助手」。"
        case .timeout: return "读取超时，请检查 Tailscale 连接。"
        case .certificate: return "电脑证书或地址不匹配，未发送凭据。请在「Litz 电脑助手」中重新核对。"
        case .invalidReply: return "电脑回复无法识别，请核对两端的版本。"
        case .unauthorized: return "这台 Mac 的授权已失效，请在电脑上重新登记。"
        case .denied: return "电脑拒绝了这项操作，请检查该设备的权限。"
        case .busy: return "电脑正在处理其他操作，请稍后刷新。"
        case .unavailable: return "电脑无法执行此操作，请检查对应服务是否可用。"
        case .failed: return "电脑未能完成操作，请在 Windows 上检查服务。"
        case .rolledBack: return "切换未完成，电脑已回退，请刷新状态。"
        case .unconfirmed: return "操作结果尚未确认，未重发。请先刷新状态。"
        case .modeUnconfirmed: return "模式未确认，请先刷新"
        case .unknownMode: return "未识别 Bettbox 模式，请在电脑工具中指定目标模式。"
        case .hidden: return "请先在电脑工具中开启此快捷操作。"
        }
    }
}

enum PCService: String, Decodable, Sendable {
    case running, stopped, disabled, missing, unknown

    var title: String {
        switch self {
        case .running: return "运行中"
        case .stopped: return "已停止"
        case .disabled: return "已禁用"
        case .missing: return "未安装服务"
        case .unknown: return "待确认"
        }
    }
}

enum PCMode: String, Decodable, Sendable {
    case system, tun, unknown

    var title: String {
        switch self {
        case .system: return "系统代理"
        case .tun: return "虚拟网卡"
        case .unknown: return "待确认"
        }
    }
}

struct PCStatus: Equatable, Sendable {
    let rustDesk: PCService
    let mode: PCMode

    private struct Envelope: Decodable {
        let v: Int
        let code: String
        let rustdesk: PCService?
        let mode: PCMode?
    }

    static func decode(_ bytes: Data, http: Int, for command: PCCommand) throws -> PCStatus {
        guard bytes.count <= 2048,
              let reply = try? JSONDecoder().decode(Envelope.self, from: bytes),
              reply.v == 1 else { throw PCProblem.invalidReply }
        switch (http, reply.code) {
        case (401, "unauthorized"): throw PCProblem.unauthorized
        case (403, "denied"): throw PCProblem.denied
        case (409, "busy"): throw PCProblem.busy
        case (409, "rolled_back"): throw PCProblem.rolledBack
        case (503, "unavailable"): throw PCProblem.unavailable
        case (504, "timeout"): throw PCProblem.timeout
        case (502, "failed"): throw PCProblem.failed
        case (200, "ok"), (200, "already"): break
        default: throw PCProblem.invalidReply
        }
        guard let rust = reply.rustdesk, let mode = reply.mode else { throw PCProblem.invalidReply }
        return try PCStatus(rustDesk: rust, mode: mode).confirming(command)
    }

    func confirming(_ command: PCCommand) throws -> PCStatus {
        guard command != .start || rustDesk == .running,
              command != .system || mode == .system,
              command != .tun || mode == .tun else { throw PCProblem.unconfirmed }
        return self
    }
}

/// PC1 sends one bounded, non-compressed JSON document with a fixed Content-Length.
/// There is no general HTTP client, redirect, cookie handler, retry, or streaming body.
struct PCResponse {
    private var data = Data()
    private let boundary = Data([13, 10, 13, 10])

    mutating func append(_ bytes: Data, for command: PCCommand) throws -> PCStatus? {
        guard data.count + bytes.count <= 8192 + 2048 else { throw PCProblem.invalidReply }
        data.append(bytes)
        guard let end = data.range(of: boundary) else {
            guard data.count < 8192 else { throw PCProblem.invalidReply }
            return nil
        }
        guard end.upperBound <= 8192,
              let header = String(data: data[..<end.lowerBound], encoding: .ascii) else { throw PCProblem.invalidReply }
        let lines = header.components(separatedBy: "\r\n")
        let line = lines[0].split(separator: " ", maxSplits: 2, omittingEmptySubsequences: false)
        guard line.count >= 2, line[0] == "HTTP/1.1", line[1].count == 3,
              let http = Int(line[1]) else { throw PCProblem.invalidReply }
        var fields = [String: String]()
        for entry in lines.dropFirst() {
            guard let split = entry.firstIndex(of: ":") else { throw PCProblem.invalidReply }
            let name = entry[..<split].lowercased()
            guard !name.isEmpty, name.utf8.allSatisfy({ (97...122).contains($0) || (48...57).contains($0) || $0 == 45 }),
                  fields[name] == nil else { throw PCProblem.invalidReply }
            fields[name] = entry[entry.index(after: split)...].trimmingCharacters(in: .whitespaces)
        }
        guard fields["transfer-encoding"] == nil, fields["content-encoding"] == nil,
              fields["location"] == nil, fields["upgrade"] == nil,
              fields["connection"]?.lowercased() == "close",
              fields["content-type"]?.lowercased().split(separator: ";").first == "application/json",
              let text = fields["content-length"], let count = Int(text),
              (1...2048).contains(count), String(count) == text else { throw PCProblem.invalidReply }
        let available = data.count - end.upperBound
        guard available <= count else { throw PCProblem.invalidReply }
        guard available == count else { return nil }
        return try PCStatus.decode(Data(data.suffix(count)), http: http, for: command)
    }
}
