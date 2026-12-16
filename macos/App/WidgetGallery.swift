import SwiftUI

struct WidgetGallery: View {
    @ObservedObject var store: DeskStore
    @State private var draft = Tile(kind: .mac)
    @State private var editing: UUID?

    var body: some View {
        Block(spacing: 17) {
            HStack {
                Heading(editing == nil ? "新建桌面卡" : "编辑桌面卡", "rectangle.3.group")
                Spacer()
                Toggle("显示桌面卡", isOn: $store.settings.showCards).toggleStyle(.switch)
            }
            Picker("内容", selection: Binding(get: { draft.kind }, set: { next in
                guard draft.kind != next else { return }
                draft.kind = next
                draft.selection = ""
                draft.windowLabel = ""
            })) {
                ForEach(TileKind.allCases) { kind in Text(kind.title).tag(kind) }
            }
            .labelsHidden().pickerStyle(.segmented)
            HStack(spacing: 22) {
                VStack(alignment: .leading, spacing: 15) {
                    Picker("尺寸", selection: $draft.wide) {
                        Text("小号").tag(false)
                        Text("中号").tag(true)
                    }.pickerStyle(.segmented)
                    HStack(spacing: 12) {
                        ForEach(CardTint.allCases, id: \.self) { color in
                            Button {
                                draft.tint = color
                            } label: {
                                Circle().fill(color.background).frame(width: 31, height: 31)
                                    .overlay {
                                        if color == draft.tint {
                                            Image(systemName: "checkmark").font(.headline).foregroundStyle(color.foreground)
                                        }
                                    }
                            }.buttonStyle(.plain).help(color.name).accessibilityLabel(color.name)
                        }
                    }
                    if draft.kind == .device {
                        DevicePicker(store: store, selection: $draft.selection, inherits: true)
                    }
                    if draft.kind == .quota {
                        QuotaPicker(store: store, selection: $draft.selection, windowLabel: $draft.windowLabel, inherits: true)
                    }
                    HStack {
                        Button(editing == nil ? "添加到桌面" : "保存更改") { save() }
                            .buttonStyle(Primary())
                            .disabled(editing == nil && store.settings.cards.count >= 12)
                        if editing != nil { Button("取消") { editing = nil; draft = Tile(kind: .mac) } }
                    }
                }
                .frame(minWidth: 216, maxWidth: .infinity, alignment: .leading)
                TileFace(data: TileSnapshot(store.dashboard, for: draft), kind: draft.kind, tint: draft.tint)
                    .frame(width: draft.wide ? 352 : 172, height: 172)
                    .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
                    .frame(width: 352)
            }
            FinePrint("直接拖动桌面卡调整位置。桌面卡随 Litz 运行，关闭主窗口后仍会更新。最多放置 12 张。")
        }
        if !store.settings.cards.isEmpty {
            Block {
                Heading("已放置 · \(store.settings.cards.count)", "pin")
                ForEach(store.settings.cards) { card in
                    HStack(spacing: 12) {
                        Image(systemName: card.kind.icon).foregroundStyle(Color.tide).frame(width: 22)
                        Text(card.kind.title).font(.wen(16))
                        Text(card.tint.name + (card.wide ? " · 中号" : " · 小号")).foregroundStyle(Color.quiet)
                        Spacer()
                        Button("编辑") { draft = card; editing = card.id }
                        Button("移除", role: .destructive) {
                            if editing == card.id { editing = nil; draft = Tile(kind: .mac) }
                            store.settings.cards.removeAll { $0.id == card.id }
                        }
                    }
                }
            }
        }
        Block {
            Heading("macOS 系统小组件", "square.grid.2x2")
            if store.hasSharedGroup {
                Toggle("允许 WidgetKit 读取最近的摘要", isOn: $store.settings.widgetSharing)
                FinePrint("在系统「编辑小组件」中搜索 Litz。服务器、订阅和本机摘要约每 30 分钟写入一次，更新时间由系统决定。共享文件不含连接地址和凭据。")
                if let problem = store.shareError { Text(problem).foregroundStyle(Color.copper) }
            } else {
                FinePrint("当前构建未启用 Apple 团队共享容器。系统允许加载扩展时，可在「编辑小组件」中添加本机负载。上方的桌面卡无需共享容器，可以显示更多内容。")
            }
        }
    }

    private func save() {
        var cards = store.settings.cards
        if let id = editing, let index = cards.firstIndex(where: { $0.id == id }) {
            cards[index] = draft
        } else if cards.count < 12 {
            cards.append(draft)
        }
        store.settings.cards = cards
        store.settings.showCards = true
        draft.id = UUID()
        editing = nil
    }
}
