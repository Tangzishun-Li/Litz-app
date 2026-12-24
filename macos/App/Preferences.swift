import AppKit
import SwiftUI

struct MenuOptions: View {
    @ObservedObject var store: DeskStore
    @AppStorage("LitzMac.showBar") private var showBar = true
    @AppStorage(CatIcon.preference) private var icon = CatIcon.paws

    var body: some View {
        Block {
            HStack {
                Heading("顶部常驻", "menubar.rectangle")
                Spacer()
                Toggle("显示在菜单栏", isOn: $showBar).toggleStyle(.switch)
            }
            HStack(spacing: 10) {
                Text(verbatim: store.menu).font(.digits(14))
                    .foregroundStyle(Color.white).lineLimit(1).minimumScaleFactor(0.65)
                Image(systemName: "wifi").foregroundStyle(Color.foam)
            }.padding(.horizontal, 14).frame(height: 34).background(Color.navy, in: Capsule())
            HStack(spacing: 22) {
                Picker("同时显示", selection: $store.settings.slots) {
                    ForEach(1...3, id: \.self) { number in Text("\(number) 项").tag(number) }
                }.pickerStyle(.segmented).frame(maxWidth: 260)
                Toggle("紧凑标签", isOn: $store.settings.compact)
                Toggle("每 8 秒轮换", isOn: $store.settings.rotate)
            }
            Toggle("菜单栏与桌面卡隐藏服务器名、订阅服务名和歌名", isOn: $store.settings.concealNames)
            FinePrint("按顺序轮换选中的指标。关闭轮换时固定显示最前面的几项，点开菜单仍可查看全部已选指标。")
        }
        Block {
            Heading("应用图标", "app")
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 104, maximum: 146), spacing: 12)], alignment: .leading) {
                ForEach(CatIcon.allCases, id: \.self) { choice in
                    Button {
                        icon = choice
                    } label: {
                        VStack(spacing: 6) {
                            if let image = choice.image {
                                Image(nsImage: image).resizable().interpolation(.high)
                                    .frame(width: 64, height: 64)
                            }
                            Text(choice.title)
                            Text(choice == icon ? "使用中" : (choice == .paws ? "默认" : " "))
                                .font(.caption).foregroundStyle(Color.tide)
                        }
                        .frame(maxWidth: .infinity).padding(.vertical, 10)
                        .contentShape(Rectangle())
                        .overlay(RoundedRectangle(cornerRadius: 14)
                            .stroke(Color.tide.opacity(choice == icon ? 1 : 0.15), lineWidth: choice == icon ? 2 : 1))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Text(choice.title))
                    .accessibilityAddTraits(choice == icon ? .isSelected : [])
                }
            }
            FinePrint("仅在此 Mac 生效。程序坞在应用运行期间使用所选图标，访达保留默认图标。")
        }
        Block(spacing: 8) {
            HStack {
                Heading("显示内容与顺序", "list.bullet")
                Spacer()
                Button("全部显示") { store.settings.enabled = Set(Measure.allCases) }
                Button("恢复默认") {
                    let defaults = Preferences()
                    store.settings.order = defaults.order
                    store.settings.enabled = defaults.enabled
                    store.settings.slots = defaults.slots
                    store.settings.compact = defaults.compact
                    store.settings.rotate = defaults.rotate
                }
            }
            ForEach(store.settings.order) { metric in
                HStack(spacing: 12) {
                    Toggle(metric.title, isOn: Binding(get: { store.settings.enabled.contains(metric) }, set: { on in
                        if on { store.settings.enabled.insert(metric) } else { store.settings.enabled.remove(metric) }
                    })).labelsHidden()
                    Image(systemName: metric.icon).frame(width: 21).foregroundStyle(Color.tide)
                    Text(metric.title)
                    Spacer()
                    Text(store.dashboard.summary(metric)).font(.digits(13, weight: .medium))
                        .foregroundStyle(Color.quiet).lineLimit(1)
                    Button {
                        store.settings.move(metric, by: -1)
                    } label: { Image(systemName: "chevron.up").frame(width: 16) }
                        .disabled(store.settings.order.first == metric).accessibilityLabel("上移" + metric.title)
                    Button {
                        store.settings.move(metric, by: 1)
                    } label: { Image(systemName: "chevron.down").frame(width: 16) }
                        .disabled(store.settings.order.last == metric).accessibilityLabel("下移" + metric.title)
                }.frame(height: 30)
            }
            Cut().padding(.vertical, 4)
            DevicePicker(store: store, selection: $store.settings.nodeID)
            QuotaPicker(store: store, selection: $store.settings.accountID, windowLabel: $store.settings.windowLabel)
            Picker("本机采样间隔", selection: $store.settings.sampleSeconds) {
                ForEach([2, 3, 5, 10], id: \.self) { value in Text("\(value) 秒").tag(value) }
            }.frame(maxWidth: 300)
        }
    }
}

struct DevicePicker: View {
    @ObservedObject var store: DeskStore
    @Binding var selection: String
    var inherits = false

    var body: some View {
        let nodes = store.state.report?.nodes ?? []
        Picker("关注的设备", selection: $selection) {
            Text(inherits ? "跟随菜单栏" : "优先选择在线设备").tag("")
            if !selection.isEmpty && !nodes.contains(where: { $0.id == selection }) {
                Text("等待已选设备").tag(selection)
            }
            ForEach(nodes) { node in Text(node.name).tag(node.id) }
        }.frame(maxWidth: 330)
    }
}

struct QuotaPicker: View {
    @ObservedObject var store: DeskStore
    @Binding var selection: String
    @Binding var windowLabel: String
    var inherits = false

    var body: some View {
        let accounts = store.state.report?.subscriptions ?? []
        let picked = accounts.first { $0.id == selection }
        let layout = inherits ? AnyLayout(VStackLayout(alignment: .leading)) : AnyLayout(HStackLayout())
        layout {
            Picker("关注的订阅", selection: Binding(get: { selection }, set: { selection = $0; windowLabel = "" })) {
                Text(inherits ? "跟随菜单栏" : "第一个可用订阅").tag("")
                if !selection.isEmpty && picked == nil { Text("等待已选订阅").tag(selection) }
                ForEach(accounts) { item in Text(item.name).tag(item.id) }
            }.frame(maxWidth: 330)
            if let picked {
                Picker("周期", selection: $windowLabel) {
                    Text("第一个周期").tag("")
                    if !windowLabel.isEmpty && !picked.windows.contains(where: { $0.label == windowLabel }) {
                        Text("等待已选周期").tag(windowLabel)
                    }
                    ForEach(picked.windows.indices, id: \.self) { i in
                        Text(picked.windows[i].label).tag(picked.windows[i].label)
                    }
                }.frame(maxWidth: 205)
            }
        }
    }
}

struct AccessView: View {
    @ObservedObject var store: DeskStore
    @State private var address = ""
    @State private var secret = ""
    @State private var forget = false
    @State private var advanced = false
    @State private var proposed: Pairing?
    @State private var confirming = false
    @State private var entryIssue: String?

    var body: some View {
        Block {
            Heading("Mac 专用只读连接", "lock.shield")
            if let current = store.credentials {
                HStack {
                    Text(current.origin).font(.system(size: 13, design: .monospaced))
                        .foregroundStyle(Color.tide).lineLimit(1).truncationMode(.middle)
                    Spacer()
                    Button("断开并移除", role: .destructive) { forget = true }.disabled(store.changing)
                }
            }
            FinePrint("只查看设备负载、AI 额度和 RSS 未读总数。Mac 配对不会影响手机绑定。")
            Picker("连接方式", selection: $advanced) {
                Text("手机配对").tag(false)
                Text("高级 · 独立令牌").tag(true)
            }.pickerStyle(.segmented).labelsHidden().frame(maxWidth: 320)
                .onChange(of: advanced) { _, _ in clearDraft(); entryIssue = nil }
            if !advanced {
                HStack {
                    FinePrint("手机「设置 → 连接设置 → 连接 Mac」生成配对码，15 分钟内有效。")
                    Spacer()
                    Button("粘贴配对信息") { paste() }.disabled(store.changing)
                }
            }
            TextField("https://litz.example.org", text: $address)
                .textFieldStyle(.roundedBorder).controlSize(.large).accessibilityLabel("服务器地址")
            SecureField(advanced ? "43 位 Mac 专用令牌" : "20 位一次性配对码", text: $secret)
                .textFieldStyle(.roundedBorder).controlSize(.large)
            HStack(spacing: 13) {
                Button(advanced ? "验证并连接" : "确认配对…") { connect() }
                    .buttonStyle(Primary())
                    .disabled(address.isEmpty || secret.isEmpty || store.changing)
                if store.changing { ProgressView().controlSize(.small) }
                if let issue = entryIssue {
                    Text(issue).foregroundStyle(Color.copper).fixedSize(horizontal: false, vertical: true)
                }
                else if let note = store.connectNote { FinePrint(note) }
            }
            if let problem = store.state.error {
                Text(problem.message).foregroundStyle(Color.copper)
            }
            Cut()
            HStack(spacing: 18) {
                Picker("自动刷新", selection: $store.settings.remoteSeconds) {
                    Text("仅手动").tag(0)
                    Text("30 秒").tag(30)
                    Text("1 分钟").tag(60)
                    Text("5 分钟").tag(300)
                    Text("15 分钟").tag(900)
                }.frame(maxWidth: 260)
                Button("立即刷新") { store.refresh() }
                    .disabled(!store.canRefresh)
            }
        }
        .onAppear { address = store.credentials?.origin ?? "" }
        .onDisappear { clearDraft() }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didResignActiveNotification)) { _ in
            clearDraft()
        }
        .alert("允许这台 Mac 读取服务器状态？", isPresented: $confirming) {
            Button("取消", role: .cancel) { clearDraft() }
            Button("确认配对") {
                if let item = proposed {
                    clearDraft()
                    Task { await store.pair(item) }
                }
            }
        } message: {
            Text("只向 \(proposed?.origin ?? "") 提交一次配对码。请核对地址与手机一致。成功后该服务器旧的 Mac 令牌失效。")
        }
        .alert("移除 Mac 上的连接？", isPresented: $forget) {
            Button("取消", role: .cancel) {}
            Button("移除", role: .destructive) {
                secret = ""
                address = ""
                Task { await store.forget() }
            }
        } message: {
            Text("本机钥匙串中的令牌和服务器读数都会移除。要同时撤销权限，请在手机「连接 Mac」中点「撤销 Mac 授权」。")
        }
        if advanced {
            Block {
                Heading("获取独立令牌", "key")
                FinePrint("在自托管服务的 Compose 目录运行下列命令。生成新令牌后，旧的 Mac 令牌将失效。")
                Text("docker compose exec litz python manage.py desktop-token")
                    .font(.system(size: 13, design: .monospaced)).textSelection(.enabled)
                FinePrint("仅向你确认的 HTTPS 地址发送令牌。验证成功后保存在此 Mac 的钥匙串内。请自行清理系统剪贴板。")
            }
        } else {
            Block {
                Heading("从手机继续", "iphone.and.arrow.forward")
                FinePrint("在手机上点「复制地址和配对码」，将两行信息安全地传到 Mac 后粘贴。如果无法跨设备复制，直接照着手机填写地址和配对码即可。确认前不会发送，Mac 也不会拿到手机的绑定密钥。")
            }
        }
    }

    private func clearDraft() {
        secret = ""
        proposed = nil
        confirming = false
    }

    private func paste() {
        clearDraft()
        guard let value = NSPasteboard.general.string(forType: .string) else {
            entryIssue = DesktopError.badCode.message
            return
        }
        do {
            let fields = try Pairing.paste(value)
            address = fields.address
            secret = fields.code
            entryIssue = nil
        } catch { entryIssue = ((error as? DesktopError) ?? .badCode).message }
    }

    private func connect() {
        entryIssue = nil
        if advanced {
            let destination = address, key = secret
            clearDraft()
            Task { await store.bind(address: destination, token: key) }
        } else {
            do {
                proposed = try Pairing(address: address, code: secret)
                confirming = true
            } catch { entryIssue = ((error as? DesktopError) ?? .badCode).message }
        }
    }
}
