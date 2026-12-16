import Foundation

/// Render-only fields. Never write a report, selection, URL, key or path to the shared container.
struct TileSnapshot: Codable, Equatable {
    let timestamp: Date
    let local: MacSample
    let server: String?
    let count: String
    let cpu: Double?
    let memory: Double?
    let online: Bool?
    let account: String?
    let window: String?
    let quota: Double?
    let reset: Date?
    let unread: Int?
    let song: String?
    let playing: Bool
    let position: Double
    let duration: Double
    let delayed: Bool

    init(_ dashboard: Dashboard, for card: Tile? = nil) {
        timestamp = dashboard.now
        local = dashboard.local
        let privateMode = dashboard.preferences.concealNames
        let selected = dashboard.node(card?.selection ?? "")
        let ai = dashboard.account(card?.selection ?? "")
        let balance = dashboard.bucket(card?.selection ?? "", label: card?.windowLabel ?? "")
        server = selected.map { privateMode ? "关注的服务器" : $0.name }
        count = dashboard.count
        cpu = selected?.cpuPercent
        memory = selected?.memoryPercent
        if let selected {
            online = selected.online && !selected.isLive(at: dashboard.now) ? nil : selected.online
        } else { online = nil }
        account = ai.map { privateMode ? "AI 订阅" : $0.name }
        window = balance?.label
        quota = balance?.remaining
        reset = balance?.resetsAt
        unread = dashboard.report?.rssUnread
        song = dashboard.track.title.map { privateMode ? "本机音乐" : String($0.prefix(100)) }
        playing = dashboard.track.playing
        position = dashboard.track.progress
        duration = dashboard.track.duration
        delayed = !dashboard.recent && dashboard.report != nil
    }
}

enum GroupSnapshot {
    static func path() -> URL? {
        guard let group = Bundle.main.object(forInfoDictionaryKey: "LitzWidgetGroup") as? String,
              !group.isEmpty else { return nil }
        return FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group)?
            .appendingPathComponent("LitzDesk.v1.json")
    }

    static func read() -> TileSnapshot? {
        guard let url = path(), let data = try? Data(contentsOf: url) else { return nil }
        return try? JSONDecoder().decode(TileSnapshot.self, from: data)
    }

    static func publish(_ data: TileSnapshot?) throws {
        guard let url = path() else { throw CocoaError(.fileWriteNoPermission) }
        if let data {
            try JSONEncoder().encode(data).write(to: url, options: .atomic)
        } else if FileManager.default.fileExists(atPath: url.path) {
            try FileManager.default.removeItem(at: url)
        }
    }
}
