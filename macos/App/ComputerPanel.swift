import AppKit
import SwiftUI

@MainActor
struct ComputerPanel: View {
    @ObservedObject var controls: PCControls
    @State private var input = ""
    @State private var proposal: PCLink?
    @State private var inputIssue: String?
    @State private var replacing = false
    @State private var confirming = false
    @State private var removing = false
    @State private var scan: Task<Void, Never>?

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            summary
            if controls.linked { shortcuts }
            if !controls.linked || replacing { setup }
            options
        }
        .onDisappear { discard() }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didResignActiveNotification)) { _ in
            discard()
        }
        .alert(controls.linked ? "更换快捷操作的电脑？" : "连接这台 Windows 电脑？",
               isPresented: $confirming, presenting: proposal) { link in
            Button("取消", role: .cancel) { discard() }
            Button("验证并连接") {
                discard()
                Task {
                    await controls.connect(link)
                    if controls.issue == nil { replacing = false }
                }
            }
        } message: { link in
            Text("请与「Litz 电脑助手」核对地址和证书指纹。\n\n\(link.host) · \(String(PCLink.port))\n\(link.fingerprint)\n\n仅验证状态，验证通过后才保存连接。")
        }
        .alert("从这台 Mac 移除电脑连接？", isPresented: $removing) {
            Button("取消", role: .cancel) {}
            Button("移除", role: .destructive) {
                discard()
                replacing = false
                Task { await controls.forget() }
            }
        } message: {
            Text("本机连接和钥匙串项目会一并删除。请在「Litz 电脑助手」中撤销这台 Mac 的授权。服务器和手机配对不受影响。")
        }
    }

    private var summary: some View {
        Block(.navy, spacing: 11) {
            HStack(spacing: 15) {
                Image(systemName: "pc").font(.system(size: 25, weight: .medium))
                    .foregroundStyle(Color.foam).frame(width: 54, height: 54)
                    .background(Color.white.opacity(0.09), in: RoundedRectangle(cornerRadius: 16))
                VStack(alignment: .leading, spacing: 5) {
                    Text("Windows 电脑").font(.wen(23)).foregroundStyle(Color.white)
                    if let masked = controls.maskedAddress {
                        Text("Tailscale 直连  ·  \(masked)").font(.digits(13, weight: .medium)).foregroundStyle(Color.cloud)
                    } else {
                        Text(controls.locked ? "请检查本机钥匙串" : "通过 Tailscale 独立连接")
                            .font(.system(size: 13)).foregroundStyle(Color.cloud)
                    }
                }
                Spacer()
                if controls.busy { ProgressView().controlSize(.small).tint(Color.foam) }
                if controls.linked {
                    VStack(alignment: .trailing, spacing: 4) {
                        Button { Task { await controls.perform(.status) } } label: {
                            Label("刷新状态", systemImage: "arrow.clockwise")
                                .font(.system(size: 13, weight: .semibold)).foregroundStyle(Color.foam)
                        }.buttonStyle(.plain).disabled(controls.busy)
                        if let time = controls.checkedAt {
                            Text(time.formatted(date: .abbreviated, time: .shortened))
                                .font(.caption).foregroundStyle(Color.cloud)
                        }
                    }
                } else if controls.locked {
                    Button("重新读取") { Task { await controls.restore() } }.disabled(controls.busy)
                }
            }
            if let issue = controls.issue {
                Label(issue.message, systemImage: "exclamationmark.circle").foregroundStyle(Color.apricot)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let progress = controls.job?.rawValue ?? controls.notice {
                Text(progress).font(.system(size: 13)).foregroundStyle(Color.foam)
            }
        }
    }

    private var shortcuts: some View {
        HStack(alignment: .top, spacing: 16) {
            Block {
                Heading("RustDesk", "rectangle.connected.to.line.below")
                Text(controls.status?.rustDesk.title ?? "尚未读取").font(.wen(23))
                Button("启动服务") { Task { await controls.perform(.start) } }
                    .buttonStyle(Primary()).disabled(!controls.allowStart || controls.busy)
            }
            Block {
                Heading("Bettbox", "network")
                Text(controls.status?.mode.title ?? "尚未读取").font(.wen(23))
                HStack(spacing: 9) {
                    Button("系统代理") { Task { await controls.perform(.system) } }
                    Button("虚拟网卡") { Task { await controls.perform(.tun) } }
                }.buttonStyle(Primary()).disabled(!controls.allowMode || controls.busy)
            }
        }
    }

    private var setup: some View {
        Block {
            Heading("登记这台 Mac", "lock.shield")
            FinePrint("首次设置需在 Windows 电脑上安装「Litz 电脑助手」。与电脑登录同一 Tailscale 账号的设备中，手机和 Mac 须各有一台。请使用 Mac 专属连接串或二维码。")
            SecureField("LITZPC1 连接串", text: $input)
                .textFieldStyle(.roundedBorder).controlSize(.large)
                .accessibilityLabel("这台 Mac 专用的电脑连接串")
                .onChange(of: input) { _, value in
                    if value.utf8.count > 192 { input = ""; inputIssue = PCProblem.invalidLink.message }
                }
            HStack(spacing: 13) {
                Button("核对电脑…") { review(input) }
                    .buttonStyle(Primary()).disabled(input.isEmpty || scan != nil)
                Button("粘贴连接串或二维码") { paste() }.disabled(scan != nil)
                if scan != nil { ProgressView().controlSize(.small) }
                if controls.linked {
                    Button("取消更换") { discard(); replacing = false }.buttonStyle(.link)
                }
            }
            if let inputIssue { Text(inputIssue).foregroundStyle(Color.copper) }
            FinePrint("确认前不会发出请求。连接串含专属凭据，请妥善保管并及时清理剪贴板。")
        }.disabled(controls.busy)
    }

    private var options: some View {
        Block {
            HStack {
                Heading("快捷操作", "switch.2")
                Spacer()
                if controls.linked && !replacing {
                    Button("更换电脑") { replacing = true }
                }
                if controls.linked || controls.locked {
                    Button("断开并移除", role: .destructive) { removing = true }
                }
            }
            HStack(spacing: 22) {
                Toggle("菜单栏入口", isOn: $controls.showInMenu)
                Toggle("启动 RustDesk", isOn: $controls.allowStart)
                Toggle("切换 Bettbox", isOn: $controls.allowMode)
            }.toggleStyle(.switch).controlSize(.small)
            Cut()
            FinePrint("只在你操作时直连电脑。菜单栏切换会先读取当前模式，无法判断时请在这里指定。连接凭据由本机钥匙串保护，与服务器只读配对分开。")
        }.disabled(controls.busy)
    }

    private func discard() {
        scan?.cancel()
        scan = nil
        input = ""
        proposal = nil
        confirming = false
        inputIssue = nil
    }

    private func review(_ value: String?) {
        discard()
        guard let value, let parsed = try? PCLink(value) else {
            inputIssue = PCProblem.invalidLink.message
            return
        }
        proposal = parsed
        confirming = true
    }

    private func paste() {
        discard()
        let board = NSPasteboard.general
        if let value = board.string(forType: .string), value.hasPrefix("LITZPC1|") {
            review(value)
            return
        }
        guard let bytes = board.data(forType: .png) ?? board.data(forType: .tiff) else {
            inputIssue = PCProblem.invalidLink.message
            return
        }
        scan = Task {
            let decoded = await Task.detached(priority: .userInitiated) { PCCodeImage.read(bytes) }.value
            guard !Task.isCancelled else { return }
            scan = nil
            review(decoded)
        }
    }
}

@MainActor
struct ComputerQuick: View {
    @ObservedObject var controls: PCControls
    let open: () -> Void

    var body: some View {
        if controls.showInMenu {
            if controls.linked {
                VStack(alignment: .leading, spacing: 7) {
                    HStack {
                        Button("电脑工具", action: open).buttonStyle(.plain).font(.wen(15))
                        Spacer()
                        if controls.busy { ProgressView().controlSize(.small) }
                        Button { Task { await controls.perform(.status) } } label: {
                            Image(systemName: "arrow.clockwise").frame(width: 24, height: 22)
                        }.buttonStyle(.plain).disabled(controls.busy).help("刷新电脑状态")
                            .accessibilityLabel("刷新电脑状态")
                    }
                    HStack(spacing: 8) {
                        if controls.allowStart {
                            shortcut("启动", "RustDesk", "play.fill", controls.status?.rustDesk.title) {
                                Task { await controls.perform(.start) }
                            }
                        }
                        if controls.allowMode {
                            shortcut("切换", "Bettbox", "arrow.left.arrow.right", controls.status?.mode.title) {
                                Task { await controls.switchMode() }
                            }
                        }
                    }.disabled(controls.busy)
                    if let issue = controls.issue {
                        Text(issue.message).font(.caption).foregroundStyle(Color.copper)
                            .fixedSize(horizontal: false, vertical: true)
                    } else if let note = controls.notice {
                        Text(note).font(.caption).foregroundStyle(Color.tide)
                    } else if let time = controls.checkedAt {
                        Text("上次读取 " + time.formatted(date: .abbreviated, time: .shortened))
                            .font(.caption).foregroundStyle(Color.quiet)
                    }
                }
                .padding(.horizontal, 12).padding(.vertical, 9)
                .background(Color.panel, in: RoundedRectangle(cornerRadius: 16))
            } else {
                InlineLink(controls.locked ? "检查电脑连接" : "连接 Windows 电脑", action: open)
            }
        }
    }

    private func shortcut(_ action: String, _ title: String, _ icon: String, _ state: String?,
                          perform: @escaping () -> Void) -> some View {
        Button(action: perform) {
            HStack(spacing: 7) {
                Image(systemName: icon).font(.system(size: 13, weight: .semibold)).foregroundStyle(Color.tide)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title + " " + action).font(.system(size: 12.5, weight: .medium))
                        .lineLimit(1).minimumScaleFactor(0.88)
                    Text(state.map { "上次 · " + $0 } ?? "尚未读取")
                        .font(.system(size: 11)).foregroundStyle(Color.quiet)
                        .lineLimit(1).minimumScaleFactor(0.85)
                }
            }
            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
            .padding(.horizontal, 7).background(Color.sea, in: RoundedRectangle(cornerRadius: 11))
        }.buttonStyle(.plain).help(title + " · " + action)
            .accessibilityLabel(title + "，" + action + "，" + (state ?? "尚未读取"))
    }
}
