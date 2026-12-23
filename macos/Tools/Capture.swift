import SwiftUI
import AppKit

/// Hosted-runner UI proof. This target is never included in Litz.app.
@main
@MainActor
enum Capture {
    static func main() throws {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.finishLaunching()
        loadType()
        for choice in CatIcon.allCases {
            guard let image = choice.image, image.isValid, image.size.width == image.size.height else {
                throw CocoaError(.fileReadCorruptFile)
            }
        }
        guard NSFont(name: "LXGWWenKai-Medium", size: 18) != nil else { throw CocoaError(.fileReadCorruptFile) }
        let clock = Date(timeIntervalSince1970: 1_800_009_000)
        let machines = [
            MeterNode(id: "a", name: "工作站", online: true, cpuPercent: 13, memoryPercent: 61, measuredAt: clock),
            MeterNode(id: "b", name: "云主机", online: true, cpuPercent: 32, memoryPercent: 46, measuredAt: clock),
            MeterNode(id: "c", name: "书库", online: false, cpuPercent: 8, memoryPercent: 29,
                      measuredAt: clock.addingTimeInterval(-400)),
        ]
        let testAI = QuotaAccount(id: "quota", name: "Codex", measuredAt: clock, windows: [
            QuotaWindow(label: "5h", remaining: 76, resetsAt: clock.addingTimeInterval(9100)),
            QuotaWindow(label: "7d", remaining: 42, resetsAt: clock.addingTimeInterval(224000)),
        ])
        let report = Report(version: 1, generatedAt: clock, nodes: machines, subscriptions: [testAI], rssUnread: 18)
        let sample = MacSample(cpu: 26, memory: 63, incoming: 2_400_000, outgoing: 370_000)
        let trace: [Double] = [12,17,32,11,18,29,25,41,28,49,32,24,13,18,25,22,41,28,17,23,36,39,34,58,46,17,25,20,16,19,26]
        let memory: [Double] = [48,49,50,48,43,46,47,54,51,48,53,50,53,58,56,50,51,53,54,59,62,64,63,68,64,71,69,68,63,64,63]
        let store = DeskStore(capture: true)
        store.fixture(report, local: sample, cpu: trace, memory: memory)
        try render("home", Workbench(store: store), 1080, 740)
        try render("home-dark", Workbench(store: store), 1080, 740, dark: true)
        try render("compact", Workbench(store: store), 940, 660)
        store.settings.enabled = Set(Measure.allCases)
        store.settings.cards = [
            Tile(kind: .mac), Tile(kind: .quota, tint: .orchid, wide: true), Tile(kind: .reader, tint: .apricot),
        ]
        for scene in [SectionID.menu, .cards, .connection, .devices, .feeds, .audio] {
            store.section = scene
            try render(scene.rawValue, Workbench(store: store), 1080, 825)
        }
        try render("menu-popover", QuickLookView(store: store, music: store.music), 328, 508)
        store.section = .computer
        try render("computer-setup", Workbench(store: store), 940, 660)
        try store.computer.fixture(clock)
        try render("computer", Workbench(store: store), 1080, 740)
        try render("computer-dark", Workbench(store: store), 940, 660, dark: true)
        try render("computer-menu", QuickLookView(store: store, music: store.music), 328, 624)
        let display = TileSnapshot(store.dashboard)
        let cards = VStack(spacing: 14) {
            HStack(spacing: 14) {
                face(.mac, display, .navy, width: 358)
                face(.device, display, .sea)
            }
            HStack(spacing: 14) {
                face(.reader, display, .apricot)
                face(.quota, display, .orchid, width: 358)
            }
        }.padding(22).background(Color.paper)
        try render("desktop", cards, 588, 402)
        try exercisePanels(store)
        let solo = DeskStore(capture: true)
        try render("standalone", Workbench(store: solo), 1024, 740)
        print("Captured native SwiftUI views with synthetic data only.")
    }

    private static func exercisePanels(_ store: DeskStore) throws {
        let panels = DesktopPanels()
        func count() -> Int {
            NSApp.windows.filter { $0 is NSPanel && $0.title.hasPrefix("Litz · ") && $0.isVisible }.count
        }
        panels.display(store)
        guard count() == 3 else { throw CocoaError(.coderInvalidValue) }
        store.settings.showCards = false
        panels.display(store)
        guard count() == 0 else { throw CocoaError(.coderInvalidValue) }
        store.settings.showCards = true
        store.settings.cards[0].wide = true
        store.settings.cards.removeLast()
        panels.display(store)
        guard count() == 2 else { throw CocoaError(.coderInvalidValue) }
        store.settings.cards.removeAll()
        panels.display(store)
        guard count() == 0 else { throw CocoaError(.coderInvalidValue) }
        print("Verified native desktop panels can be added, hidden, resized, shown and removed.")
    }

    private static func face(_ kind: TileKind, _ fixture: TileSnapshot, _ tint: CardTint,
                             width: CGFloat = 172) -> some View {
        TileFace(data: fixture, kind: kind, tint: tint).frame(width: width, height: 172)
            .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
    }

    private static func render<V: View>(_ name: String, _ view: V, _ width: CGFloat, _ height: CGFloat,
                                        dark: Bool = false) throws {
        let box = NSRect(x: 0, y: 0, width: width, height: height)
        let root = view.environment(\.colorScheme, dark ? .dark : .light)
            .environment(\.locale, Locale(identifier: "zh_CN"))
            .frame(width: width, height: height)
        let host = NSHostingView(rootView: root)
        host.frame = box
        let window = NSWindow(contentRect: box, styleMask: [.borderless], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.appearance = NSAppearance(named: dark ? .darkAqua : .aqua)
        window.contentView = host
        window.orderFrontRegardless()
        RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        host.layoutSubtreeIfNeeded()
        host.displayIfNeeded()
        guard let rep = host.bitmapImageRepForCachingDisplay(in: host.bounds) else { throw CocoaError(.fileWriteUnknown) }
        host.cacheDisplay(in: host.bounds, to: rep)
        guard let png = rep.representation(using: .png, properties: [:]), png.count > 4000
        else { throw CocoaError(.fileWriteUnknown) }
        let folder = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
        try png.write(to: folder.appendingPathComponent(name + ".png"))
        window.close()
    }
}
