import AppKit
import CoreText
import SwiftUI

enum Position {
    static let main = "litz-workspace"
}

@MainActor
func loadType() {
    if let path = Bundle.main.url(forResource: "WenKai", withExtension: "ttf") {
        CTFontManagerRegisterFontsForURL(path as CFURL, .process, nil)
    }
}

#if !LITZ_CAPTURE
@MainActor
private final class DesktopLifecycle: NSObject, NSApplicationDelegate {
    // Closing the workspace must not interrupt a track or remove desktop meters.
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }
}

@main
@MainActor
struct LitzApp: App {
    @NSApplicationDelegateAdaptor(DesktopLifecycle.self) private var lifecycle
    @StateObject private var store = DeskStore()
    @AppStorage("LitzMac.showBar") private var showBar = true
    @AppStorage(CatIcon.preference) private var icon = CatIcon.paws

    init() { loadType() }

    var body: some Scene {
        // A single Window scene quits on close. A keyed group keeps meters running,
        // while openWindow(value:) raises the same workspace on every menu click.
        WindowGroup("Litz", id: Position.main, for: String.self) { _ in
            Workbench(store: store)
                .onAppear { store.start() }
                .onChange(of: icon, initial: true) { _, selected in
                    NSApplication.shared.applicationIconImage = selected.image
                }
        } defaultValue: {
            Position.main
        }
        .windowStyle(.hiddenTitleBar)
        .defaultSize(width: 1080, height: 735)
        .commands {
            CommandGroup(replacing: .newItem) {}
            DeskCommands(store: store, showBar: $showBar)
        }

        MenuBarExtra(isInserted: $showBar) {
            QuickLookView(store: store, music: store.music).onAppear { store.start() }
        } label: {
            Text(verbatim: store.menu)
        }
        .menuBarExtraStyle(.window)
    }
}

@MainActor
private struct DeskCommands: Commands {
    @Environment(\.openWindow) private var openWindow
    @ObservedObject var store: DeskStore
    @Binding var showBar: Bool

    var body: some Commands {
        CommandGroup(replacing: .appSettings) {
            Button("设置菜单栏…") {
                store.section = .menu
                openWindow(id: Position.main, value: Position.main)
                NSApp.activate()
            }
            .keyboardShortcut(",", modifiers: .command)
        }
        CommandMenu("工作台") {
            Button("刷新服务器") { store.refresh() }
                .keyboardShortcut("r", modifiers: .command)
                .disabled(!store.canRefresh)
            Button(store.settings.showCards ? "隐藏桌面卡" : "显示桌面卡") {
                store.settings.showCards.toggle()
            }
            Toggle("显示菜单栏", isOn: $showBar)
        }
    }
}
#endif

struct QuickLookView: View {
    @Environment(\.openWindow) private var openWindow
    @ObservedObject var store: DeskStore
    @ObservedObject var music: Transport

    private func open(_ section: SectionID) {
        store.section = section
        openWindow(id: Position.main, value: Position.main)
        NSApp.activate()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 9) {
                Logo(size: 35)
                VStack(alignment: .leading, spacing: 2) {
                    Text("Litz").font(.system(size: 17, weight: .bold, design: .rounded))
                    Text(store.status).font(.caption).foregroundStyle(Color.quiet)
                }
                Spacer()
                RoundButton(icon: "arrow.clockwise", label: "刷新服务器") { store.refresh() }
                    .disabled(!store.canRefresh)
                RoundButton(icon: "slider.horizontal.3", label: "自定义菜单栏") { open(.menu) }
            }
            if store.settings.active.isEmpty {
                Text("还没有选定指标").foregroundStyle(Color.quiet).padding(.vertical, 16)
            } else {
                VStack(spacing: 0) {
                    ForEach(store.settings.active) { item in
                        Button {
                            switch item {
                            case .music: open(.audio)
                            case .quota, .unread: open(.feeds)
                            case .network, .macCPU, .macMemory: open(.home)
                            default: open(.devices)
                            }
                        } label: {
                            HStack(spacing: 9) {
                                Image(systemName: item.icon).frame(width: 18).foregroundStyle(Color.tide)
                                Text(item.title).lineLimit(1)
                                Spacer(minLength: 8)
                                Text(store.dashboard.summary(item))
                                    .font(.digits(13)).lineLimit(1).truncationMode(.middle)
                            }
                            .frame(height: 31).contentShape(Rectangle())
                        }.buttonStyle(.plain)
                    }
                }.padding(.horizontal, 12).padding(.vertical, 8)
                    .background(Color.panel, in: RoundedRectangle(cornerRadius: 16))
            }
            if store.settings.enabled.contains(.music) {
                PlayerStrip(music: music, privateMode: store.settings.concealNames)
            }
            ComputerQuick(controls: store.computer) { open(.computer) }
            if (store.credentials == nil && store.state.report == nil) || store.state.error == .unauthorized {
                Button("连接我的服务器") { open(.connection) }.buttonStyle(.link)
            } else if let issue = store.state.error {
                Text(issue.message).font(.caption).foregroundStyle(Color.copper)
            }
            HStack {
                Button("打开工作台") { open(.home) }.buttonStyle(.plain)
                Spacer()
                Button("退出 Litz") { NSApp.terminate(nil) }
                    .buttonStyle(.plain).foregroundStyle(Color.quiet)
            }.padding(.horizontal, 3)
        }
        .foregroundStyle(Color.ink)
        .padding(15)
        .frame(width: 328)
        .background(Color.paper)
    }
}
