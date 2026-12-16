import Foundation

enum Measure: String, Identifiable, CaseIterable, Codable {
    case servers, serverCPU, serverMemory, quota, macCPU, macMemory, network, unread, music
    var id: Self { self }

    var title: String {
        switch self {
        case .servers: return "服务器在线"
        case .serverCPU: return "服务器 CPU"
        case .serverMemory: return "服务器内存"
        case .quota: return "AI 剩余额度"
        case .macCPU: return "本机 CPU"
        case .macMemory: return "本机内存"
        case .network: return "本机网速"
        case .unread: return "RSS 未读"
        case .music: return "音乐播放"
        }
    }

    var icon: String {
        switch self {
        case .servers: return "server.rack"
        case .serverCPU: return "cpu"
        case .serverMemory: return "memorychip"
        case .quota: return "gauge.with.dots.needle.67percent"
        case .macCPU: return "desktopcomputer"
        case .macMemory: return "square.stack.3d.up"
        case .network: return "arrow.up.arrow.down"
        case .unread: return "newspaper"
        case .music: return "music.note"
        }
    }
}

enum TileKind: String, CaseIterable, Identifiable, Codable {
    case device, quota, mac, reader, music
    var id: Self { self }
    var title: String {
        switch self {
        case .device: return "服务器"
        case .quota: return "AI 订阅"
        case .mac: return "这台 Mac"
        case .reader: return "RSS 阅读"
        case .music: return "随身听"
        }
    }
    var icon: String {
        switch self {
        case .device: return Measure.servers.icon
        case .quota: return Measure.quota.icon
        case .mac: return Measure.macCPU.icon
        case .reader: return Measure.unread.icon
        case .music: return Measure.music.icon
        }
    }
}

enum CardTint: String, CaseIterable, Codable {
    case navy, sea, apricot, orchid

    var name: String {
        switch self {
        case .navy: return "深海"
        case .sea: return "薄荷"
        case .apricot: return "杏桃"
        case .orchid: return "紫藤"
        }
    }
}

struct Tile: Codable, Identifiable, Equatable {
    var id = UUID()
    var kind: TileKind
    var tint: CardTint = .navy
    var wide = false
    var selection = ""
    var windowLabel = ""
}

struct Preferences: Codable, Equatable {
    var order = Measure.allCases
    var enabled: Set<Measure> = [.servers, .macCPU, .macMemory, .quota]
    var slots = 2
    var compact = true
    var rotate = true
    var concealNames = true
    var sampleSeconds = 3
    var remoteSeconds = 30
    var nodeID = ""
    var accountID = ""
    var windowLabel = ""
    var widgetSharing = false
    var cards: [Tile] = []
    var showCards = true

    var active: [Measure] { order.filter(enabled.contains) }

    func page(_ index: Int, available: [Measure]? = nil) -> [Measure] {
        let values = available ?? active
        guard !values.isEmpty else { return [] }
        let width = min(3, max(1, slots))
        let pages = (values.count + width - 1) / width
        let start = rotate ? (max(0, index) % pages) * width : 0
        return Array(values.dropFirst(start).prefix(width))
    }

    mutating func move(_ measure: Measure, by step: Int) {
        guard let at = order.firstIndex(of: measure), order.indices.contains(at + step) else { return }
        order.swapAt(at, at + step)
    }

    private mutating func promote(_ keys: [Measure]) {
        enabled.formUnion(keys)
        order = keys + order.filter { !keys.contains($0) }
    }

    mutating func followDevice(_ id: String) {
        nodeID = id
        if !id.isEmpty { promote([.serverCPU, .serverMemory]) }
    }

    mutating func followWindow(_ id: String, label: String) {
        accountID = id
        windowLabel = id.isEmpty ? "" : label
        if !id.isEmpty { promote([.quota]) }
    }

    mutating func clearSelections() {
        accountID = ""
        windowLabel = ""
        nodeID = ""
        for index in cards.indices {
            cards[index].selection = ""
            cards[index].windowLabel = ""
        }
        widgetSharing = false
    }

    static func restore(_ data: Data?) -> Self {
        guard let data, var result = try? JSONDecoder().decode(Self.self, from: data) else { return Self() }
        var seen = Set<Measure>()
        result.order = (result.order + Measure.allCases).filter { seen.insert($0).inserted }
        result.slots = max(1, min(3, result.slots))
        if ![2, 3, 5, 10].contains(result.sampleSeconds) { result.sampleSeconds = 3 }
        if ![0, 30, 60, 300, 900].contains(result.remoteSeconds) { result.remoteSeconds = 60 }
        var ids = Set<UUID>()
        result.cards = Array(result.cards.filter { ids.insert($0.id).inserted }.prefix(12))
        return result
    }
}

func pct(_ value: Double?) -> String {
    guard let value, value.isFinite else { return "—" }
    return "\(Int(value.rounded()))%"
}

func throughput(_ value: Double?, small: Bool = false) -> String {
    guard let value, value.isFinite, value >= 0 else { return "—" }
    let level = value >= 1_000_000_000 ? 3 : value >= 1_000_000 ? 2 : value >= 1_000 ? 1 : 0
    let scaled = value / [1.0, 1e3, 1e6, 1e9][level]
    let number = String(format: scaled < 10 && level > 0 ? "%.1f" : "%.0f", scaled)
    let suffix = small ? ["B", "K", "M", "G"][level] : [" B/s", " KB/s", " MB/s", " GB/s"][level]
    return number + suffix
}

func playbackTime(_ seconds: Double) -> String {
    let count = seconds.isFinite ? min(86_400_000, max(0, seconds)) : 0
    return String(format: "%d:%02d", Int(count) / 60, Int(count) % 60)
}

struct NowPlaying: Equatable {
    var title: String?
    var playing = false
    var progress = 0.0
    var duration = 0.0
}

struct Dashboard {
    var now: Date
    var report: Report?
    var recent = false
    var local: MacSample
    var track: NowPlaying
    var preferences: Preferences

    func node(_ id: String = "") -> MeterNode? {
        let key = id.isEmpty ? preferences.nodeID : id
        if !key.isEmpty { return report?.nodes.first { $0.id == key } }
        return report?.nodes.first { $0.online } ?? report?.nodes.first
    }

    func account(_ id: String = "") -> QuotaAccount? {
        let key = id.isEmpty ? preferences.accountID : id
        if !key.isEmpty { return report?.subscriptions.first { $0.id == key } }
        return report?.subscriptions.first
    }

    func bucket(_ id: String = "", label: String = "") -> QuotaWindow? {
        let key = label.isEmpty && id.isEmpty ? preferences.windowLabel : label
        if !key.isEmpty { return account(id)?.windows.first { $0.label == key } }
        return account(id)?.windows.first
    }

    var count: String {
        guard let nodes = report?.nodes, !nodes.isEmpty else { return "—" }
        if !recent || nodes.contains(where: { $0.online && !$0.isLive(at: now) }) { return "未更新" }
        return "\(nodes.filter { $0.isLive(at: now) }.count)/\(nodes.count)"
    }

    func summary(_ key: Measure, shortened: Bool = false) -> String {
        let abbreviation: String
        let compact = preferences.compact
        let value: String
        let node = node()
        switch key {
        case .servers:
            abbreviation = compact ? "云" : "在线"
            value = count
        case .serverCPU, .serverMemory:
            let cpu = key == .serverCPU
            abbreviation = cpu ? (compact ? "云 C" : "云 CPU") : (compact ? "云 M" : "云内存")
            if let node {
                if !recent { value = "未更新" }
                else if !node.isLive(at: now) { value = node.online ? "待更新" : "离线" }
                else { value = pct(cpu ? node.cpuPercent : node.memoryPercent) }
            } else { value = "—" }
        case .quota:
            abbreviation = compact ? "AI" : "AI 余量"
            if let quota = bucket() {
                if !recent || (quota.resetsAt.map { $0 <= now } ?? false) { value = "待更新" }
                else { value = pct(quota.remaining) }
            } else { value = "—" }
        case .macCPU:
            abbreviation = compact ? "C" : "CPU"
            value = pct(local.cpu)
        case .macMemory:
            abbreviation = compact ? "M" : "内存"
            value = pct(local.memory)
        case .network:
            abbreviation = ""
            value = "↓" + throughput(local.incoming, small: shortened) + "  ↑" + throughput(local.outgoing, small: shortened)
        case .unread:
            abbreviation = "RSS"
            if let unread = report?.rssUnread { value = recent ? String(unread) : "待更新" }
            else { value = "—" }
        case .music:
            abbreviation = track.playing ? "▶" : "音乐"
            if let title = track.title {
                if preferences.concealNames { value = track.playing ? "播放中" : "已暂停" }
                else { value = String(title.prefix(shortened ? 8 : 32)) }
            } else { value = "未播放" }
        }
        return shortened && !abbreviation.isEmpty ? abbreviation + " " + value : value
    }

    func menuLine(page: Int) -> String {
        let visible = preferences.page(page)
        if visible.isEmpty { return "Litz" }
        return visible.map { summary($0, shortened: true) }.joined(separator: "   ")
    }
}
