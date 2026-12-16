import AppKit
import SwiftUI

/// Desktop windows run alongside WidgetKit. They never depend on an App Group or a widget refresh budget.
@MainActor
final class DesktopPanels {
    private var panels: [UUID: NSPanel] = [:]
    private var models: [UUID: Tile] = [:]

    func display(_ store: DeskStore) {
        let cards = store.settings.cards
        let active = Set(cards.map(\.id))
        for id in Array(panels.keys) where !active.contains(id) {
            panels.removeValue(forKey: id)?.close()
            models.removeValue(forKey: id)
            NSWindow.removeFrame(usingName: autosave(id))
        }
        if !store.settings.showCards {
            panels.values.forEach { $0.orderOut(nil) }
            return
        }
        for (index, card) in cards.enumerated() {
            let panel = panels[card.id] ?? makePanel(card, index: index)
            if models[card.id] != card {
                panel.setContentSize(size(card))
                panel.contentView = NSHostingView(rootView: CardWindow(store: store, card: card))
                if let frame = (panel.screen ?? NSScreen.main)?.visibleFrame {
                    let x = max(frame.minX, min(frame.maxX - panel.frame.width, panel.frame.minX))
                    let y = max(frame.minY, min(frame.maxY - panel.frame.height, panel.frame.minY))
                    panel.setFrameOrigin(NSPoint(x: x, y: y))
                }
                models[card.id] = card
            }
            panels[card.id] = panel
            panel.orderFrontRegardless()
        }
    }

    private func autosave(_ id: UUID) -> String { "LitzCard-" + id.uuidString }
    private func size(_ card: Tile) -> NSSize { NSSize(width: card.wide ? 352 : 172, height: 172) }

    private func makePanel(_ card: Tile, index: Int) -> NSPanel {
        let screen = NSScreen.main?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1200, height: 800)
        let rows = max(1, Int(screen.height - 32) / 188)
        let dimensions = size(card)
        let x = screen.minX + 18 + CGFloat(index / rows) * 366
        let y = screen.maxY - 18 - dimensions.height - CGFloat(index % rows) * 188
        let frame = NSRect(origin: NSPoint(x: x, y: y), size: dimensions)
        let panel = NSPanel(contentRect: frame, styleMask: [.borderless, .nonactivatingPanel],
                            backing: .buffered, defer: false)
        panel.title = "Litz · " + card.kind.title
        panel.isReleasedWhenClosed = false
        panel.backgroundColor = .clear
        panel.isOpaque = false
        panel.hasShadow = true
        panel.isMovableByWindowBackground = true
        panel.hidesOnDeactivate = false
        panel.level = NSWindow.Level(rawValue: Int(CGWindowLevelForKey(.desktopIconWindow)) + 1)
        panel.collectionBehavior = [.canJoinAllSpaces, .stationary, .ignoresCycle]
        let name = autosave(card.id)
        panel.setFrameAutosaveName(name)
        _ = panel.setFrameUsingName(name)
        return panel
    }
}

private struct CardWindow: View {
    @ObservedObject var store: DeskStore
    let card: Tile

    var body: some View {
        TileFace(data: TileSnapshot(store.dashboard, for: card), kind: card.kind, tint: card.tint)
            .frame(width: card.wide ? 352 : 172, height: 172)
            .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
            .contentShape(Rectangle())
            .overlay { WindowDragArea() }
            .accessibilityLabel(card.kind.title)
    }
}

private struct WindowDragArea: NSViewRepresentable {
    final class DragView: NSView {
        override func mouseDown(with event: NSEvent) { window?.performDrag(with: event) }
    }

    func makeNSView(context: Context) -> NSView { DragView() }
    func updateNSView(_ nsView: NSView, context: Context) {}
}
