import AppKit
import Combine
import SwiftUI
import WidgetKit

enum SectionID: String, CaseIterable, Identifiable {
    case home, devices, feeds, audio, computer, menu, cards, connection

    var id: Self { self }
    var label: String {
        switch self {
        case .home: return "工作台"
        case .devices: return "设备"
        case .feeds: return "订阅"
        case .audio: return "音乐"
        case .computer: return "电脑工具"
        case .menu: return "菜单栏"
        case .cards: return "桌面小组件"
        case .connection: return "服务器连接"
        }
    }
    var icon: String {
        switch self {
        case .home: return "square.grid.2x2"
        case .devices: return "desktopcomputer"
        case .feeds: return "newspaper"
        case .audio: return "music.note"
        case .computer: return "pc"
        case .menu: return "menubar.rectangle"
        case .cards: return "rectangle.3.group"
        case .connection: return "slider.horizontal.3"
        }
    }
}

@MainActor
final class DeskStore: ObservableObject {
    @Published var section: SectionID = .home
    @Published private(set) var now = Date()
    @Published private(set) var local = MacSample()
    @Published private(set) var cpuTrace = Trace()
    @Published private(set) var memoryTrace = Trace()
    @Published private(set) var nodeTraces = [String: Trace]()
    @Published private(set) var state = Session()
    @Published private(set) var credentials: Credentials?
    @Published private(set) var changing = false
    @Published private(set) var connectNote: String?
    @Published private(set) var shareError: String?

    @Published var settings: Preferences {
        didSet {
            guard !isCapture else { return }
            if let data = try? JSONEncoder().encode(settings) {
                UserDefaults.standard.set(data, forKey: Self.preferencesKey)
            }
            if oldValue.remoteSeconds != settings.remoteSeconds {
                cancelPending()
                lastAttempt = nil
            }
            if oldValue.cards != settings.cards || oldValue.showCards != settings.showCards {
                panels.display(self)
            }
            if oldValue.concealNames != settings.concealNames ||
                oldValue.widgetSharing != settings.widgetSharing ||
                oldValue.nodeID != settings.nodeID ||
                oldValue.accountID != settings.accountID ||
                oldValue.windowLabel != settings.windowLabel {
                share(force: true)
            }
        }
    }
    static let preferencesKey = "LitzMac.preferences.1"
    let music = Transport()
    let computer: PCControls
    private let panels = DesktopPanels()
    private var lastAttempt: Date?
    private var lastWidgetWrite: Date?
    private var incoming: Task<Void, Never>?
    private var started = false
    private let isCapture: Bool

    init(capture: Bool = false) {
        isCapture = capture
        computer = capture
            ? PCControls(preferences: nil, exchange: { _, _ in throw PCProblem.offline }, storage: { _ in nil })
            : PCControls()
        settings = capture ? Preferences() : Preferences.restore(UserDefaults.standard.data(forKey: Self.preferencesKey))
    }

    var dashboard: Dashboard {
        Dashboard(now: now, report: state.report, recent: state.isRecent(at: now, interval: settings.remoteSeconds),
                  local: local, track: music.state, preferences: settings)
    }

    var menu: String {
        dashboard.menuLine(page: Int(now.timeIntervalSince1970 / 8))
    }

    var status: String {
        if changing { return "正在连接" }
        if state.error == .unauthorized { return "请重新连接" }
        if state.ticket != nil { return "正在刷新" }
        if state.error != nil { return "连接中断" }
        if credentials == nil && state.report == nil { return "仅本机" }
        guard let stamp = state.receivedAt else { return "等待刷新" }
        return (dashboard.recent ? "已更新  " : "上次  ") + stamp.formatted(date: .omitted, time: .shortened)
    }

    func start() {
        guard !started, !isCapture else { return }
        started = true
        Task { await computer.restore() }
        panels.display(self)
        changing = true
        Task {
            do { credentials = try await Vault.perform(.read) }
            catch { connectNote = DesktopError.keychain.message }
            changing = false
            if credentials != nil && settings.remoteSeconds > 0 { refresh() }
            else { share(force: true) }
        }
        Task {
            var previous: Counters?
            while !Task.isCancelled {
                let sample = await Task.detached(priority: .utility) { Counters.read() }.value
                local = sample.measured(since: previous)
                previous = sample
                now = Date()
                cpuTrace.add(local.cpu, at: now)
                memoryTrace.add(local.memory, at: now)
                let period = settings.remoteSeconds
                if period > 0 && now.timeIntervalSince(lastAttempt ?? .distantPast) >= Double(period) {
                    refresh()
                }
                share()
                let step = UInt64(settings.sampleSeconds)
                try? await Task.sleep(nanoseconds: step * 1_000_000_000)
            }
        }
        Task {
            while !Task.isCancelled {
                if music.state.playing {
                    music.update()
                    if settings.cards.contains(where: { $0.kind == .music }) && settings.showCards {
                        objectWillChange.send()
                    }
                }
                let instant = Date()
                if settings.rotate && Int(instant.timeIntervalSince1970 / 8) != Int(now.timeIntervalSince1970 / 8) {
                    now = instant
                }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
        Task {
            // Changing tracks or pausing should update the menu immediately, even at a slow sampling rate.
            for await _ in music.$state.removeDuplicates(by: {
                $0.title == $1.title && $0.playing == $1.playing
            }).values {
                objectWillChange.send()
            }
        }
    }

    func pair(_ proposal: Pairing) async {
        guard !changing else { return }
        changing = true
        connectNote = nil
        cancelPending()
        do {
            let issued = try await Gateway.pair(proposal)
            // Exchanging the code may have rotated the previous key. Never keep its snapshot visible.
            clearAccount()
            do {
                _ = try await Vault.perform(.write(issued))
            } catch { throw DesktopError.pairNotSaved }
            credentials = issued
            connectNote = "已配对并保存到本机钥匙串。可在手机上撤销 Mac 访问。"
            changing = false
            refresh()
        } catch {
            connectNote = ((error as? DesktopError) ?? .pairResponseLost).message
            changing = false
        }
    }

    func bind(address: String, token: String) async {
        guard !changing else { return }
        changing = true
        connectNote = nil
        cancelPending()
        defer { changing = false }
        do {
            let proposed = try Credentials(address: address, token: token)
            let report = try await Gateway.fetch(proposed)
            _ = try await Vault.perform(.write(proposed))
            clearAccount()
            credentials = proposed
            let request = state.start()
            receive(request, .success(report))
            lastAttempt = now
            connectNote = "已通过只读验证，令牌已存入本机钥匙串。"
        } catch {
            let reason = ((error as? DesktopError) ?? .temporarilyUnavailable).message
            connectNote = reason + (credentials != nil ? " 原连接已保留。" : "")
        }
    }

    func forget() async {
        guard !changing else { return }
        changing = true
        cancelPending()
        defer { changing = false }
        do {
            _ = try await Vault.perform(.remove)
            clearAccount()
            connectNote = "已移除本机连接。可在手机的「连接 Mac」中撤销 Mac 授权。"
        } catch { connectNote = DesktopError.keychain.message }
    }

    var canRefresh: Bool {
        !changing && state.ticket == nil && credentials != nil && state.error != .unauthorized
    }

    func refresh() {
        guard canRefresh, let credentials else { return }
        lastAttempt = Date()
        let request = state.start()
        incoming = Task { [weak self] in
            do {
                let data = try await Gateway.fetch(credentials)
                self?.receive(request, .success(data))
            } catch {
                guard !Task.isCancelled else { return }
                self?.receive(request, .failure((error as? DesktopError) ?? .temporarilyUnavailable))
            }
        }
    }

    private func cancelPending() {
        incoming?.cancel()
        incoming = nil
        state.stop()
    }

    private func clearAccount() {
        credentials = nil
        state = Session()
        nodeTraces.removeAll()
        lastAttempt = nil
        settings.clearSelections()
        share(force: true)
    }

    private func receive(_ request: UUID, _ result: Result<Report, DesktopError>) {
        let time = Date()
        guard state.finish(request, result, at: time) else { return }
        now = time
        incoming = nil
        if case .success(let report) = result {
            let known = Set(report.nodes.map(\.id))
            nodeTraces = nodeTraces.filter { known.contains($0.key) }
            for node in report.nodes {
                nodeTraces[node.id, default: Trace()].add(node.online ? node.cpuPercent : nil,
                    at: node.measuredAt ?? time, maxGap: Double(max(120, settings.remoteSeconds * 2)))
            }
        }
        if state.error == .unauthorized {
            nodeTraces.removeAll()
            settings.clearSelections()
            share(force: true)
        } else {
            share(force: lastWidgetWrite == nil)
        }
    }

    var hasSharedGroup: Bool {
        Bundle.main.object(forInfoDictionaryKey: "LitzWidgetGroup") != nil
    }

    private func share(force: Bool = false) {
        guard hasSharedGroup, !isCapture else { return }
        if !force {
            guard settings.widgetSharing, Date().timeIntervalSince(lastWidgetWrite ?? .distantPast) >= 1800 else { return }
        }
        do {
            var visible = dashboard
            // Only the in-process desktop cards have music controls. The system extension never needs a title.
            visible.track = NowPlaying()
            try GroupSnapshot.publish(settings.widgetSharing ? TileSnapshot(visible) : nil)
            lastWidgetWrite = settings.widgetSharing ? Date() : nil
            shareError = nil
            WidgetCenter.shared.reloadAllTimelines()
        } catch {
            shareError = "无法更新系统组件，请核对主程序和组件的 App Group。"
        }
    }

    #if LITZ_CAPTURE
    func fixture(_ report: Report, local: MacSample, cpu: [Double], memory: [Double]) {
        now = report.generatedAt
        self.local = local
        let request = state.start()
        _ = state.finish(request, .success(report), at: now)
        for (index, pair) in zip(cpu, memory).enumerated() {
            let instant = now.addingTimeInterval(Double(index - cpu.count + 1) * 3)
            cpuTrace.add(pair.0, at: instant)
            memoryTrace.add(pair.1, at: instant)
        }
        settings.concealNames = false
    }
    #endif
}
