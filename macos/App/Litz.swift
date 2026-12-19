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
@main
@MainActor
struct LitzApp: App {
    @NSApplicationDelegateAdaptor(DesktopLifecycle.self) private var lifecycle

    init() { loadType() }

    var body: some Scene {
        // A single Window scene quits on close. A keyed group keeps meters running,
        // while openWindow(value:) raises the same workspace on every menu click.
        WindowGroup("Litz", id: Position.main, for: String.self) { _ in
            WorkspaceRoot(lifecycle: lifecycle)
        } defaultValue: {
            Position.main
        }
        .windowStyle(.hiddenTitleBar)
        .defaultSize(width: 1080, height: 735)
        .commands {
            CommandGroup(replacing: .newItem) {}
            DeskCommands(lifecycle: lifecycle, menu: lifecycle.commands)
        }
    }
}

@MainActor
private struct DeskCommands: Commands {
    @Environment(\.openWindow) private var openWindow
    let lifecycle: DesktopLifecycle
    @ObservedObject var menu: CommandState

    var body: some Commands {
        CommandGroup(replacing: .appSettings) {
            Button("设置菜单栏…") {
                lifecycle.store.section = .menu
                openWindow(id: Position.main, value: Position.main)
                NSApp.activate()
            }
            .keyboardShortcut(",", modifiers: .command)
        }
        CommandMenu("工作台") {
            Button("刷新服务器") { lifecycle.store.refresh() }
                .keyboardShortcut("r", modifiers: .command)
                .disabled(!menu.display.canRefresh)
            Button(menu.display.showCards ? "隐藏桌面卡" : "显示桌面卡") {
                lifecycle.store.settings.showCards.toggle()
            }
            Toggle("显示菜单栏", isOn: Binding(
                get: { menu.display.showBar }, set: { lifecycle.setBar($0) }))
        }
    }
}
#endif

struct QuickLookView: View {
    @Environment(\.openWindow) private var openWindow
    @ObservedObject var store: DeskStore
    @ObservedObject var music: Transport
    var reveal: (() -> Void)? = nil

    private func open(_ section: SectionID) {
        store.section = section
        if let reveal { reveal() }
        else { openWindow(id: Position.main, value: Position.main) }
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
