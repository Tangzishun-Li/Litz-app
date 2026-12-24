#if !LITZ_CAPTURE
import AppKit
import Combine
import SwiftUI

@MainActor
final class DesktopLifecycle: NSObject, NSApplicationDelegate {
    let store = DeskStore()
    private static let barKey = "LitzMac.showBar"
    private var bindings = Set<AnyCancellable>()
    private var item: NSStatusItem?
    private var panel: NSPopover?
    private var pending = false
    private var workspace: MainWindow?
    private var appliedIcon: CatIcon?

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    func applicationDidFinishLaunching(_ notification: Notification) {
        startupSignal("launch")
        applyIcon()
        workspace = MainWindow(self)
        startupSignal("layout")
        workspace?.present()
        store.objectWillChange.sink { [weak self] _ in
            self?.scheduleUpdate()
        }.store(in: &bindings)
        NotificationCenter.default.publisher(for: UserDefaults.didChangeNotification)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.scheduleUpdate() }
            .store(in: &bindings)
        store.start()
        scheduleUpdate()
        startupSignal("running")
        if ProcessInfo.processInfo.arguments.contains("--verify-startup") {
            verifyResponsiveness()
        }
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        workspace?.present()
        return true
    }

    @objc func show(_ sender: Any?) { workspace?.present() }
    @objc func refresh(_ sender: Any?) { store.refresh() }
    @objc func toggleCards(_ sender: Any?) { store.settings.showCards.toggle() }
    @objc func toggleBar(_ sender: Any?) { setBar(!barEnabled) }
    @objc func preferences(_ sender: Any?) {
        store.section = .menu
        workspace?.present()
    }

    func setBar(_ enabled: Bool) {
        guard barEnabled != enabled else { return }
        UserDefaults.standard.set(enabled, forKey: Self.barKey)
        scheduleUpdate()
    }

    private var barEnabled: Bool {
        let defaults = UserDefaults.standard
        return defaults.object(forKey: Self.barKey) == nil || defaults.bool(forKey: Self.barKey)
    }

    private var selectedIcon: CatIcon {
        guard let raw = UserDefaults.standard.string(forKey: CatIcon.preference),
              let icon = CatIcon(rawValue: raw) else { return .paws }
        return icon
    }

    private func applyIcon() {
        let icon = selectedIcon
        guard appliedIcon != icon else { return }
        appliedIcon = icon
        NSApplication.shared.applicationIconImage = icon.image ?? CatIcon.paws.image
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
        applyIcon()
        let enabled = barEnabled
        workspace?.update(enabled: enabled, cards: store.settings.showCards, canRefresh: store.canRefresh)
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
            self?.workspace?.present()
        })
        let next = NSPopover()
        next.behavior = .transient
        next.contentViewController = NSHostingController(rootView: view)
        panel = next
        next.show(relativeTo: sender.bounds, of: sender, preferredEdge: .minY)
    }

    // This hook observes a normal packaged launch (including the actual
    // window and status item). No fixture or alternate view is installed.
    private func startupSignal(_ stage: String) {
        if ProcessInfo.processInfo.arguments.contains("--verify-startup") {
            FileHandle.standardOutput.write(Data(("startup-" + stage + "\n").utf8))
        }
    }

    private func verifyResponsiveness() {
        guard let window = workspace?.window, window.isVisible, window.canBecomeMain,
              (window.contentView?.bounds.width ?? 0) > 250,
              let menu = NSApp.mainMenu, !menu.items.isEmpty,
              (item?.button != nil) == barEnabled else {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
                self?.verifyResponsiveness()
            }
            return
        }
        startupSignal("visible")
        observeMenu(remaining: 24)
    }

    private func observeMenu(remaining: Int) {
        if remaining == 0 {
            // Exercise the actual close and reopen path. A menu bar or a
            // retained desktop card may outlive the workspace window.
            guard let main = workspace?.window else { return }
            main.close()
            guard !main.isVisible else { return }
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                guard self.applicationShouldHandleReopen(NSApp, hasVisibleWindows: true) else { return }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                    guard let self, self.workspace?.window === main,
                          main.isVisible, (main.contentView?.bounds.width ?? 0) > 250 else { return }
                    let actual = self.item?.button != nil ? "shown" : "hidden"
                    self.startupSignal("status-" + actual)
                    self.startupSignal("reopened")
                    FileHandle.standardOutput.write(Data("LITZ_WORKSPACE_RESPONSIVE\n".utf8))
                }
            }
            return
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
            guard let self, self.workspace?.window.isVisible == true,
                  (self.item?.button != nil) == self.barEnabled,
                  let menu = NSApp.mainMenu, !menu.items.isEmpty else { return }
            self.observeMenu(remaining: remaining - 1)
        }
    }
}
#endif
