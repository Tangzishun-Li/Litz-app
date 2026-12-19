#if !LITZ_CAPTURE
import AppKit
import Combine
import SwiftUI

/// Only the three values actually displayed by main-menu commands can
/// invalidate that menu. In particular neither playback nor clock ticks can.
@MainActor
final class CommandState: ObservableObject {
    struct Display: Equatable {
        var showBar = true
        var showCards = true
        var canRefresh = false
    }
    @Published private(set) var display = Display()

    func update(_ next: Display) {
        if next != display { display = next }
    }
}

@MainActor
final class DesktopLifecycle: NSObject, NSApplicationDelegate {
    let store = DeskStore()
    let commands = CommandState()
    private static let barKey = "LitzMac.showBar"
    private var bindings = Set<AnyCancellable>()
    private var item: NSStatusItem?
    private var panel: NSPopover?
    private var pending = false
    private var openWorkspace: (() -> Void)?

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    func applicationDidFinishLaunching(_ notification: Notification) {
        store.objectWillChange.sink { [weak self] _ in
            self?.scheduleUpdate()
        }.store(in: &bindings)
        NotificationCenter.default.publisher(for: UserDefaults.didChangeNotification)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.scheduleUpdate() }
            .store(in: &bindings)
        scheduleUpdate()
        if ProcessInfo.processInfo.arguments.contains("--verify-startup") {
            verifyResponsiveness()
        }
    }

    func attachWorkspace(open: @escaping () -> Void) {
        openWorkspace = open
        store.start()
        scheduleUpdate()
    }

    func setBar(_ enabled: Bool) {
        guard barEnabled != enabled else { return }
        UserDefaults.standard.set(enabled, forKey: Self.barKey)
        scheduleUpdate()
    }

    private var barEnabled: Bool {
        UserDefaults.standard.object(forKey: Self.barKey) as? Bool ?? true
    }

    private func scheduleUpdate() {
        guard !pending else { return }
        pending = true
        // objectWillChange fires before the mutations. Read the final snapshot
        // on the next turn, outside SwiftUI's current render transaction.
        DispatchQueue.main.async { [weak self] in self?.applySnapshot() }
    }

    private func applySnapshot() {
        pending = false
        let enabled = barEnabled
        commands.update(.init(showBar: enabled, showCards: store.settings.showCards,
                              canRefresh: store.canRefresh))
        guard enabled else {
            panel?.close()
            panel = nil
            if let current = item { NSStatusBar.system.removeStatusItem(current) }
            item = nil
            return
        }
        if item == nil {
            let created = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
            created.button?.target = self
            created.button?.action = #selector(togglePanel(_:))
            created.button?.toolTip = "Litz"
            item = created
        }
        // Changing text belongs to AppKit's status button, not the scene graph.
        let line = store.menu
        let title = line.isEmpty ? "Litz" : line
        if let button = item?.button, button.title != title { button.title = title }
    }

    @objc private func togglePanel(_ sender: NSStatusBarButton) {
        if let current = panel, current.isShown {
            current.performClose(sender)
            return
        }
        let view = QuickLookView(store: store, music: store.music, reveal: { [weak self] in
            self?.panel?.close()
            self?.openWorkspace?()
        })
        let next = NSPopover()
        next.behavior = .transient
        next.contentViewController = NSHostingController(rootView: view)
        panel = next
        next.show(relativeTo: sender.bounds, of: sender, preferredEdge: .minY)
    }

    // This hook observes a normal packaged launch (including the actual
    // window and status item). No fixture or alternate view is installed.
    private func verifyResponsiveness() {
        guard let started = NSApp.mainMenu else {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
                self?.verifyResponsiveness()
            }
            return
        }
        guard !started.items.isEmpty, openWorkspace != nil,
              NSApp.windows.contains(where: { window in
                  window.isVisible && window.canBecomeMain && !(window is NSPanel)
                    && (window.contentView?.bounds.width ?? 0) > 250
              }), !barEnabled || item?.button != nil else {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
                self?.verifyResponsiveness()
            }
            return
        }
        observeMenu(remaining: 24)
    }

    private func observeMenu(remaining: Int) {
        if remaining == 0 {
            FileHandle.standardOutput.write(Data("LITZ_WORKSPACE_RESPONSIVE\n".utf8))
            return
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
            guard let self, self.openWorkspace != nil,
                  self.barEnabled == self.commands.display.showBar,
                  (self.item?.button != nil) == self.barEnabled,
                  let menu = NSApp.mainMenu, !menu.items.isEmpty else { return }
            self.observeMenu(remaining: remaining - 1)
        }
    }
}

@MainActor
struct WorkspaceRoot: View {
    let lifecycle: DesktopLifecycle
    @Environment(\.openWindow) private var openWindow
    var body: some View {
        Workbench(store: lifecycle.store).onAppear {
            lifecycle.attachWorkspace { [openWindow] in
                openWindow(id: Position.main, value: Position.main)
            }
        }
    }
}
#endif
