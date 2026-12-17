import AppKit
import SwiftUI

struct Workbench: View {
    @ObservedObject var store: DeskStore
    @State private var hovering: SectionID?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        HStack(spacing: 0) {
            sidebar
            VStack(alignment: .leading, spacing: 0) {
                header
                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        switch store.section {
                        case .home: Home(store: store)
                        case .devices: Devices(store: store)
                        case .feeds: Subscriptions(store: store)
                        case .audio: LibraryView(music: store.music)
                        case .computer: ComputerPanel(controls: store.computer)
                        case .menu: MenuOptions(store: store)
                        case .cards: WidgetGallery(store: store)
                        case .connection: AccessView(store: store)
                        }
                    }
                    .frame(maxWidth: 1220, alignment: .topLeading)
                    .padding(.horizontal, 26)
                    .padding(.bottom, 24)
                }
                .id(store.section)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            .background(Color.paper)
        }
        .foregroundStyle(Color.ink)
        .tint(Color.tide)
        .frame(minWidth: 940, minHeight: 660)
        .ignoresSafeArea(.container, edges: .top)
    }

    private var sidebar: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 11) {
                Logo(size: 43)
                Text("Litz").font(.system(size: 26, weight: .bold, design: .rounded))
            }.padding(.leading, 8).padding(.bottom, 23)
            ForEach(SectionID.allCases) { tab in
                if tab == .menu {
                    Cut().padding(.vertical, 15).padding(.horizontal, 9)
                }
                let selected = store.section == tab
                Button {
                    withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.16)) { store.section = tab }
                } label: {
                    HStack(spacing: 11) {
                        Image(systemName: tab.icon)
                            .font(.system(size: 16, weight: selected ? .semibold : .regular)).frame(width: 22)
                        Text(tab.label).font(.wen(16))
                        Spacer(minLength: 0)
                        if tab == .feeds, let count = store.state.report?.rssUnread, count > 0,
                           store.dashboard.recent {
                            Text(count > 99 ? "99+" : String(count))
                                .font(.digits(11)).padding(.horizontal, 7).padding(.vertical, 3)
                                .background(Color.melon, in: Capsule()).foregroundStyle(Color.copper)
                        }
                    }
                    .padding(.horizontal, 12).frame(height: 40)
                    .foregroundStyle(selected ? Color.tide : Color.ink)
                    .background(selected ? Color.sea : (hovering == tab ? Color.paper : Color.clear),
                                in: RoundedRectangle(cornerRadius: 13, style: .continuous))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .onHover { hovering = $0 ? tab : nil }
                .accessibilityAddTraits(selected ? .isSelected : [])
            }
            Spacer(minLength: 14)
            SideAudio(store: store, music: store.music)
            HStack(spacing: 8) {
                Circle().fill(store.dashboard.recent ? Color.tide : Color.quiet).frame(width: 7, height: 7)
                Text(store.status).font(.system(size: 12.5, weight: .medium))
                    .foregroundStyle(Color.quiet).lineLimit(1)
            }.padding(.leading, 10).padding(.top, 12)
        }
        .padding(.horizontal, 14)
        .padding(.top, 48)
        .padding(.bottom, 22)
        .frame(width: 192)
        .background(Color.rail)
        .overlay(alignment: .trailing) { Rectangle().fill(Color.rule).frame(width: 1) }
    }

    private var header: some View {
        HStack(spacing: 11) {
            Text(store.section.label).font(.wen(31))
            if store.section == .home {
                Text(store.now.formatted(.dateTime.month(.wide).day().weekday(.wide).locale(Locale(identifier: "zh_CN"))))
                    .font(.wen(15)).foregroundStyle(Color.quiet).padding(.top, 5)
            }
            Spacer()
            if store.section != .connection && store.section != .computer {
                Button { store.section = .connection } label: {
                    HStack(spacing: 7) {
                        Image(systemName: store.dashboard.recent ? "checkmark.icloud" : "cloud")
                        Text(store.state.report == nil && store.credentials == nil ? "连接服务器" : store.status)
                    }
                    .font(.system(size: 13, weight: .medium))
                    .padding(.horizontal, 13).frame(height: 34)
                    .foregroundStyle(Color.tide).background(Color.panel, in: Capsule())
                }.buttonStyle(.plain)
                if store.credentials != nil || store.state.report != nil {
                    RoundButton(icon: "arrow.clockwise", label: "刷新服务器", prominent: true) { store.refresh() }
                        .disabled(store.state.ticket != nil || store.changing || store.state.error == .unauthorized)
                }
            }
        }
        .padding(.horizontal, 28)
        .padding(.top, 31)
        .padding(.bottom, 19)
    }
}

private struct Home: View {
    @ObservedObject var store: DeskStore
    var body: some View {
        HStack(alignment: .top, spacing: 16) {
            Block(.navy, spacing: 12) {
                HStack {
                    Heading("这台 Mac", "desktopcomputer", color: .foam).foregroundStyle(Color.white)
                    Spacer()
                    Text("每 \(store.settings.sampleSeconds) 秒采样").font(.caption).foregroundStyle(Color.cloud)
                }
                HStack(spacing: 38) {
                    value("CPU", store.local.cpu, .foam)
                    value("内存", store.local.memory, .lilac)
                    Spacer(minLength: 0)
                }
                if store.cpuTrace.samples.count > 1 {
                    TrendPlot(values: store.cpuTrace.samples, secondary: store.memoryTrace.samples)
                        .frame(height: 91)
                } else {
                    Text("正在采集本机负载").font(.wen(15)).foregroundStyle(Color.cloud)
                        .frame(maxWidth: .infinity, minHeight: 91)
                }
                HStack {
                    Text("最近 \(store.cpuTrace.samples.count) 次")
                    Spacer()
                    Text(store.now.formatted(date: .omitted, time: .standard))
                }.font(.digits(12, weight: .medium)).foregroundStyle(Color.cloud)
            }
            VStack(spacing: 14) {
                Block(.sea, spacing: 10, inset: 17) {
                    Heading("实时网速", "waveform.path.ecg")
                    HStack(spacing: 18) {
                        speed("arrow.down", store.local.incoming)
                        speed("arrow.up", store.local.outgoing)
                    }
                }
                Button { store.section = .feeds } label: {
                    Block(.melon, spacing: 9, inset: 17) {
                        HStack {
                            Heading("RSS 阅读", "newspaper", color: .copper)
                            Spacer()
                            Image(systemName: "chevron.right").foregroundStyle(Color.copper)
                        }
                        HStack(alignment: .firstTextBaseline) {
                            Text(store.dashboard.summary(.unread)).font(.digits(34)).lineLimit(1)
                            Text(store.state.report?.rssUnread == nil ? "未收到统计" : "篇未读")
                                .font(.wen(15)).foregroundStyle(Color.copper)
                        }
                    }
                }.buttonStyle(.plain)
            }
            .frame(width: 278)
        }
        if let issue = store.state.error {
            Button { store.section = .connection } label: {
                Label(issue.message, systemImage: "exclamationmark.triangle")
                    .foregroundStyle(Color.copper).font(.system(size: 13, weight: .medium))
            }.buttonStyle(.plain)
        }
        HStack(alignment: .top, spacing: 16) {
            Block(spacing: 15) {
                HStack {
                    Heading("设备总览", "server.rack")
                    Spacer()
                    InlineLink("全部") { store.section = .devices }
                }
                if let remote = store.state.report, !remote.nodes.isEmpty {
                    ForEach(Array(remote.nodes.prefix(3))) { node in
                        NodeLine(store: store, node: node)
                    }
                } else {
                    EmptyRow(icon: "link", text: "连接后可在这里查看服务器负载，或把常用的设备固定到菜单栏。")
                    Button("连接服务器") { store.section = .connection }.buttonStyle(Primary())
                }
            }
            Block(spacing: 16) {
                HStack {
                    Heading("AI 订阅", "gauge.with.dots.needle.67percent", color: .plum)
                    Spacer()
                    InlineLink("全部") { store.section = .feeds }
                }
                if let account = store.dashboard.account(), !account.windows.isEmpty {
                    ForEach(Array(account.windows.indices.prefix(2)), id: \.self) { i in
                        BalanceLine(name: account.name, value: account.windows[i], now: store.now,
                                    isRecent: store.dashboard.recent)
                    }
                } else {
                    EmptyRow(icon: "chart.pie", text: "暂无额度数据。连接后可以选择关注的用量周期。")
                }
            }.frame(width: 278)
        }
        Button { store.section = .cards } label: {
            HStack(spacing: 12) {
                Image(systemName: "rectangle.3.group").font(.title3).foregroundStyle(Color.plum)
                Text("桌面小组件").font(.wen(16))
                Spacer()
                Text(store.settings.cards.isEmpty ? "挑一张桌面卡" : "已添加 \(store.settings.cards.count) 张")
                    .font(.system(size: 13)).foregroundStyle(Color.plum)
                Image(systemName: "chevron.right").font(.caption).foregroundStyle(Color.plum)
            }
            .padding(.horizontal, 18).frame(height: 49)
            .background(Color.rose, in: RoundedRectangle(cornerRadius: 17))
        }.buttonStyle(.plain)
    }

    private func value(_ name: String, _ amount: Double?, _ ink: Color) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Text(pct(amount)).font(.digits(31)).foregroundStyle(ink)
            Text(name).font(.wen(15)).foregroundStyle(Color.white)
        }
    }

    private func speed(_ icon: String, _ amount: Double?) -> some View {
        HStack(spacing: 4) {
            Image(systemName: icon).font(.system(size: 13, weight: .bold)).foregroundStyle(Color.tide)
            Text(throughput(amount)).font(.digits(16)).lineLimit(1).minimumScaleFactor(0.7)
        }.frame(maxWidth: .infinity, minHeight: 35, alignment: .leading)
    }
}
