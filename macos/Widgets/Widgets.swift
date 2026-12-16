import WidgetKit
import SwiftUI

private struct Reading: TimelineEntry {
    let date: Date
    let snapshot: TileSnapshot
}

private struct MeterProvider: TimelineProvider {
    func placeholder(in context: Context) -> Reading {
        Reading(date: Date(), snapshot: empty())
    }

    func getSnapshot(in context: Context, completion: @escaping (Reading) -> Void) {
        if context.isPreview { completion(placeholder(in: context)) }
        else { obtain { completion(Reading(date: Date(), snapshot: $0)) } }
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<Reading>) -> Void) {
        obtain { snapshot in
            let now = Date()
            var entries = [Reading(date: now, snapshot: snapshot)]
            let stale = snapshot.timestamp.addingTimeInterval(300)
            if stale > now && stale < now.addingTimeInterval(1800) {
                entries.append(Reading(date: stale, snapshot: snapshot))
            }
            completion(Timeline(entries: entries, policy: .after(now.addingTimeInterval(1800))))
        }
    }

    private func empty(_ sample: MacSample = MacSample()) -> TileSnapshot {
        TileSnapshot(Dashboard(now: Date(), report: nil, local: sample, track: NowPlaying(), preferences: Preferences()))
    }

    private func obtain(_ completion: @escaping (TileSnapshot) -> Void) {
        if let recorded = GroupSnapshot.read() { completion(recorded); return }
        let first = Counters.read()
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.4) {
            completion(empty(Counters.read().measured(since: first)))
        }
    }
}

private struct LitzTile: Widget {
    let kind: TileKind
    let tint: CardTint

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: "site.litzs.mac." + kind.rawValue, provider: MeterProvider()) { entry in
            TileFace(data: entry.snapshot, kind: kind, tint: tint, system: true,
                     stale: entry.date.timeIntervalSince(entry.snapshot.timestamp) >= 300)
                .containerBackground(for: .widget) { tint.background }
                .privacySensitive()
        }
        .configurationDisplayName(Text("Litz · \(kind.title)"))
        .description(Text(kind == .mac ? "查看最近采样的 CPU 和内存占用。" : "显示主程序在「桌面小组件」中共享的摘要。"))
        .supportedFamilies([.systemSmall, .systemMedium, .systemLarge])
        .contentMarginsDisabled()
    }
}

@main
struct LitzWidgets: WidgetBundle {
    var body: some Widget {
        LitzTile(kind: .mac, tint: .navy)
        #if LITZ_GROUP
        LitzTile(kind: .device, tint: .sea)
        LitzTile(kind: .quota, tint: .orchid)
        LitzTile(kind: .reader, tint: .apricot)
        #endif
    }
}
