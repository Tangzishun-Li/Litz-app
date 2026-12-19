#if !LITZ_CAPTURE
import AppKit
import SwiftUI

// Keep the primary window and menus outside SwiftUI's scene graph. Only
// the hosted content subscribes to telemetry and player updates.
@MainActor
final class MainWindow {
    let window: NSWindow
    private let cardCommand: NSMenuItem
    private let barCommand: NSMenuItem
    private let refresh: NSMenuItem

    init(_ delegate: DesktopLifecycle) {
        let root = NSMenu(title: "Litz")
        func menu(_ title: String) -> NSMenu {
            let top = NSMenuItem(title: title, action: nil, keyEquivalent: "")
            let group = NSMenu(title: title)
            root.addItem(top)
            top.submenu = group
            return group
        }
        let app = menu("Litz")
        app.addItem(withTitle: "关于 Litz", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
        app.addItem(.separator())
        app.addItem(withTitle: "设置菜单栏…", action: #selector(DesktopLifecycle.preferences(_:)), keyEquivalent: ",").target = delegate
        app.addItem(.separator())
        app.addItem(withTitle: "隐藏 Litz", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        let hide = app.addItem(withTitle: "隐藏其他", action: #selector(NSApplication.hideOtherApplications(_:)), keyEquivalent: "h")
        hide.keyEquivalentModifierMask = [.option, .command]
        app.addItem(withTitle: "全部显示", action: #selector(NSApplication.unhideAllApplications(_:)), keyEquivalent: "")
        app.addItem(.separator())
        app.addItem(withTitle: "退出 Litz", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")

        let edit = menu("编辑")
        edit.addItem(withTitle: "撤销", action: Selector(("undo:")), keyEquivalent: "z")
        edit.addItem(withTitle: "重做", action: Selector(("redo:")), keyEquivalent: "Z")
        edit.addItem(.separator())
        edit.addItem(withTitle: "剪切", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        edit.addItem(withTitle: "拷贝", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        edit.addItem(withTitle: "粘贴", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        edit.addItem(withTitle: "全选", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")

        let actions = menu("工作台")
        actions.autoenablesItems = false
        let reload = actions.addItem(withTitle: "刷新服务器", action: #selector(DesktopLifecycle.refresh(_:)), keyEquivalent: "r")
        reload.target = delegate
        let cards = actions.addItem(withTitle: "桌面卡", action: #selector(DesktopLifecycle.toggleCards(_:)), keyEquivalent: "")
        cards.target = delegate
        let status = actions.addItem(withTitle: "显示菜单栏", action: #selector(DesktopLifecycle.toggleBar(_:)), keyEquivalent: "")
        status.target = delegate

        let windows = menu("窗口")
        windows.addItem(withTitle: "打开工作台", action: #selector(DesktopLifecycle.show(_:)), keyEquivalent: "1").target = delegate
        windows.addItem(withTitle: "关闭", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        windows.addItem(withTitle: "最小化", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        windows.addItem(withTitle: "缩放", action: #selector(NSWindow.performZoom(_:)), keyEquivalent: "")
        NSApp.mainMenu = root
        NSApp.windowsMenu = windows

        let screen = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1080, height: 735),
                              styleMask: [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView],
                              backing: .buffered, defer: false)
        screen.isReleasedWhenClosed = false
        screen.title = "Litz"
        screen.titleVisibility = .hidden
        screen.titlebarAppearsTransparent = true
        screen.identifier = NSUserInterfaceItemIdentifier("litz-workspace")
        screen.contentViewController = NSHostingController(rootView: Workbench(store: delegate.store))
        screen.contentMinSize = NSSize(width: 940, height: 660)
        screen.setContentSize(NSSize(width: 1080, height: 735))
        screen.center()
        screen.setFrameAutosaveName("litz-workspace")
        window = screen
        refresh = reload
        cardCommand = cards
        barCommand = status
    }

    func update(enabled: Bool, cards: Bool, canRefresh: Bool) {
        let text = cards ? "隐藏桌面卡" : "显示桌面卡"
        if cardCommand.title != text { cardCommand.title = text }
        if refresh.isEnabled != canRefresh { refresh.isEnabled = canRefresh }
        let state: NSControl.StateValue = enabled ? .on : .off
        if barCommand.state != state { barCommand.state = state }
    }

    func present() {
        if window.isMiniaturized { window.deminiaturize(nil) }
        window.makeKeyAndOrderFront(nil)
        NSApp.activate()
    }
}
#endif
