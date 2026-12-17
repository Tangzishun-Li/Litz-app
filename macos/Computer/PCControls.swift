import Combine
import Foundation

@MainActor
final class PCControls: ObservableObject {
    enum Job: String {
        case restore = "读取本机连接"
        case bind = "验证电脑身份"
        case remove = "移除连接"
        case status = "读取电脑状态"
        case start = "启动 RustDesk 服务"
        case mode = "切换 Bettbox"
    }

    typealias Exchange = @MainActor (PCLink, PCCommand) async throws -> PCStatus
    typealias Storage = @MainActor (PCVault.Command) async throws -> PCLink?
    private let exchange: Exchange
    private let storage: Storage
    private let preferences: UserDefaults?
    private var device: PCLink?
    @Published private(set) var job: Job?
    @Published private(set) var status: PCStatus?
    @Published private(set) var checkedAt: Date?
    @Published private(set) var issue: PCProblem?
    @Published private(set) var notice: String?
    @Published private(set) var locked = false

    @Published var showInMenu: Bool {
        didSet { preferences?.set(showInMenu, forKey: "LitzMac.pc.menu") }
    }
    @Published var allowStart: Bool {
        didSet { preferences?.set(allowStart, forKey: "LitzMac.pc.start") }
    }
    @Published var allowMode: Bool {
        didSet { preferences?.set(allowMode, forKey: "LitzMac.pc.mode") }
    }

    init(preferences: UserDefaults? = .standard, exchange: @escaping Exchange = PCChannel.request,
         storage: @escaping Storage = PCVault.perform) {
        self.preferences = preferences
        self.exchange = exchange
        self.storage = storage
        showInMenu = preferences?.object(forKey: "LitzMac.pc.menu") as? Bool ?? true
        allowStart = preferences?.object(forKey: "LitzMac.pc.start") as? Bool ?? true
        allowMode = preferences?.object(forKey: "LitzMac.pc.mode") as? Bool ?? true
    }

    var linked: Bool { device != nil }
    var busy: Bool { job != nil }
    var maskedAddress: String? {
        guard let ip = device?.host.split(separator: ".").last else { return nil }
        return "100.•••.•••." + String(ip)
    }

    private func begin(_ task: Job) -> Bool {
        guard !busy else { return false }
        issue = nil
        notice = nil
        job = task
        return true
    }

    private func display(_ result: PCStatus) {
        status = result
        checkedAt = Date()
    }

    private func clearObservation() {
        status = nil
        checkedAt = nil
    }

    /// Opening the app restores the link only. There is no background polling.
    func restore() async {
        guard begin(.restore) else { return }
        defer { job = nil }
        clearObservation()
        do {
            device = try await storage(.read)
            locked = false
        } catch {
            device = nil
            locked = true
            issue = .keychain
        }
    }

    func connect(_ proposal: PCLink) async {
        guard begin(.bind) else { return }
        defer { job = nil }
        do {
            let fresh = try await exchange(proposal, .status)
            try Task.checkCancellation()
            _ = try await storage(.write(proposal))
            device = proposal
            locked = false
            display(fresh)
            notice = "电脑已验证，连接仅保存在这台 Mac。"
        } catch {
            issue = error as? PCProblem ?? .offline
            if linked { notice = "已保留原电脑连接。" }
        }
    }

    func forget() async {
        guard begin(.remove) else { return }
        defer { job = nil }
        device = nil
        clearObservation()
        do {
            _ = try await storage(.remove)
            locked = false
            notice = "本机连接已移除。请在「Litz 电脑助手」中撤销这台 Mac 的授权。"
        } catch {
            locked = true
            issue = .keychain
        }
    }

    func perform(_ command: PCCommand) async {
        guard let device, !busy else { return }
        guard permitted(command) else { issue = .hidden; return }
        let task: Job = command == .status ? .status : (command == .start ? .start : .mode)
        guard begin(task) else { return }
        defer { job = nil }
        await submit(command, to: device)
    }

    /// Never infer a toggle from an old UI snapshot, even if a status was just displayed.
    func switchMode() async {
        guard let device, !busy else { return }
        guard allowMode else { issue = .hidden; return }
        guard begin(.status) else { return }
        defer { job = nil }
        do {
            let latest = try await exchange(device, .status)
            display(latest)
            guard !Task.isCancelled, allowMode else { return }
            guard latest.mode != .unknown else { issue = .unknownMode; return }
            job = .mode
            await submit(latest.mode == .system ? .tun : .system, to: device)
        } catch {
            clearObservation()
            issue = error as? PCProblem ?? .offline
        }
    }

    private func permitted(_ command: PCCommand) -> Bool {
        switch command {
        case .status: return true
        case .start: return allowStart
        case .system, .tun: return allowMode
        }
    }

    private func submit(_ command: PCCommand, to device: PCLink) async {
        do {
            let fresh = try await exchange(device, command).confirming(command)
            display(fresh)
            switch command {
            case .status: break
            case .start: notice = "RustDesk 服务已运行。"
            case .system: notice = "Bettbox 正在使用系统代理。"
            case .tun: notice = "Bettbox 正在使用虚拟网卡。"
            }
        } catch {
            clearObservation()
            issue = error as? PCProblem ?? (command == .status ? .offline : .unconfirmed)
        }
    }

    #if LITZ_CAPTURE
    func fixture(_ date: Date) throws {
        let sample = String(repeating: "a", count: 64)
        device = try PCLink("LITZPC1|100.64.0.42|47126|" + sample + "|" + sample)
        status = PCStatus(rustDesk: .stopped, mode: .system)
        checkedAt = date
    }
    #endif
}
