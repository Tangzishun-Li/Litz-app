import SwiftUI

struct NodeLine: View {
    @ObservedObject var store: DeskStore
    let node: MeterNode

    var body: some View {
        let current = node.isLive(at: store.now) && store.dashboard.recent
        HStack(spacing: 10) {
            Image(systemName: "server.rack")
                .frame(width: 35, height: 35)
                .foregroundStyle(current ? Color.tide : Color.quiet)
                .background(current ? Color.sea : Color.paper, in: RoundedRectangle(cornerRadius: 11))
            VStack(alignment: .leading, spacing: 4) {
                Text(node.name).font(.system(size: 14, weight: .semibold))
                    .lineLimit(1).truncationMode(.middle)
                Text(status(current)).font(.system(size: 12)).foregroundStyle(Color.quiet).lineLimit(1)
            }
            Spacer(minLength: 0)
            indicator("CPU", node.cpuPercent, active: current)
            indicator("内存", node.memoryPercent, active: current)
        }
    }

    private func status(_ live: Bool) -> String {
        if live { return "在线" }
        if !store.dashboard.recent { return "上次读数" }
        if node.measuredAt == nil { return "暂无采样" }
        return node.online ? "等待刷新" : "离线"
    }

    private func indicator(_ name: String, _ value: Double?, active: Bool) -> some View {
        VStack(alignment: .trailing, spacing: 3) {
            Text(name).font(.system(size: 11)).foregroundStyle(Color.quiet)
            Text(pct(value)).font(.digits(15)).foregroundStyle(active ? Color.ink : Color.quiet)
        }.frame(minWidth: 49, alignment: .trailing)
    }
}

struct Devices: View {
    @ObservedObject var store: DeskStore

    var body: some View {
        Block {
            HStack {
                Heading("服务器", "server.rack")
                Spacer()
                Text("在线  " + store.dashboard.count).font(.digits(14)).foregroundStyle(Color.tide)
            }
            if let report = store.state.report, !report.nodes.isEmpty {
                ForEach(report.nodes) { node in
                    Cut()
                    NodeLine(store: store, node: node)
                    HStack(spacing: 20) {
                        if let trace = store.nodeTraces[node.id], trace.samples.count >= 2 {
                            TrendPlot(values: trace.samples, primaryColor: .tide, dark: false).frame(height: 38)
                                .accessibilityLabel("CPU 走势")
                        } else {
                            FinePrint("有两次采样后展示 CPU 走势")
                        }
                        Spacer(minLength: 0)
                        VStack(alignment: .trailing, spacing: 5) {
                            if let stamp = node.measuredAt {
                                Text(stamp.formatted(date: .abbreviated, time: .standard))
                                    .font(.caption).foregroundStyle(Color.quiet)
                            }
                            let selected = store.settings.nodeID == node.id
                            Button {
                                store.settings.followDevice(selected ? "" : node.id)
                            } label: {
                                Label(selected ? "已固定到菜单栏" : "固定到菜单栏", systemImage: selected ? "pin.fill" : "pin")
                                    .foregroundStyle(Color.tide)
                            }.buttonStyle(.plain).help(selected ? "恢复自动选择" : "设为关注的服务器")
                        }
                    }
                }
            } else {
                EmptyRow(icon: "link", text: "还没有服务器读数。请到「服务器连接」查看只读连接方式。")
                Button("查看连接设置") { store.section = .connection }.buttonStyle(Primary())
            }
        }
        Block {
            Heading("这台 Mac", "desktopcomputer")
            HStack(spacing: 24) {
                value("CPU", pct(store.local.cpu))
                value("估算内存", pct(store.local.memory))
                value("接收", throughput(store.local.incoming))
                value("发送", throughput(store.local.outgoing))
            }
            FinePrint("CPU 取两次采样间的忙碌比例。内存按活跃、驻留和压缩页估算。网速取启用中的以太网和 Wi-Fi 接口，避免重复计算虚拟隧道。")
        }
    }

    private func value(_ label: String, _ amount: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label).font(.wen(15)).foregroundStyle(Color.quiet)
            Text(amount).font(.digits(21)).minimumScaleFactor(0.75).lineLimit(1)
        }.frame(maxWidth: .infinity, alignment: .leading)
    }
}

struct BalanceLine: View {
    let name: String
    let value: QuotaWindow
    let now: Date
    let isRecent: Bool

    var body: some View {
        let expired = (value.resetsAt.map { $0 <= now } ?? false)
        HStack(spacing: 13) {
            ZStack {
                UsageArc(value: value.remaining, color: expired || !isRecent ? .quiet : (value.remaining < 15 ? .copper : .plum))
                Text(pct(value.remaining)).font(.digits(13)).minimumScaleFactor(0.7).padding(4)
            }.frame(width: 48, height: 48)
            VStack(alignment: .leading, spacing: 5) {
                Text(name + "  ·  " + value.label).font(.system(size: 14, weight: .semibold)).lineLimit(1)
                    .truncationMode(.middle)
                if !isRecent || expired {
                    Text("上次读数 · 等待刷新").foregroundStyle(Color.copper)
                } else if let reset = value.resetsAt {
                    Text(reset.formatted(.dateTime.month(.twoDigits).day(.twoDigits).hour().minute()) + " 重置")
                        .foregroundStyle(Color.quiet)
                } else {
                    Text("未提供重置时间").foregroundStyle(Color.quiet)
                }
            }.font(.caption).lineLimit(1)
        }.padding(.leading, 3)
    }
}

struct Subscriptions: View {
    @ObservedObject var store: DeskStore

    var body: some View {
        Block(.melon) {
            Heading("RSS 阅读", "newspaper", color: .copper)
            HStack(alignment: .firstTextBaseline, spacing: 12) {
                Text(store.dashboard.summary(.unread)).font(.digits(37))
                Text("篇未读").font(.wen(18))
                Spacer()
                if store.state.report?.rssUnread == 0 && store.dashboard.recent {
                    Text("全部读完了").foregroundStyle(Color.copper)
                }
            }
            FinePrint("Mac 只获取未读总数。文章内容与已读状态保留在阅读服务中。")
        }
        Block(spacing: 18) {
            Heading("AI 剩余额度", "gauge.with.dots.needle.67percent", color: .plum)
            if let report = store.state.report, !report.subscriptions.isEmpty {
                ForEach(report.subscriptions) { item in
                    Cut()
                    HStack {
                        Text(item.name).font(.wen(19))
                        Spacer()
                        Text(item.measuredAt.formatted(date: .abbreviated, time: .shortened) + " 采样")
                            .foregroundStyle(Color.quiet)
                    }
                    if item.windows.isEmpty { FinePrint("此服务暂未提供额度周期。") }
                    ForEach(item.windows.indices, id: \.self) { index in
                        let window = item.windows[index]
                        let selected = store.settings.accountID == item.id && store.settings.windowLabel == window.label
                        HStack {
                            BalanceLine(name: item.name, value: window, now: store.now, isRecent: store.dashboard.recent)
                            Spacer()
                            Button {
                                store.settings.followWindow(selected ? "" : item.id, label: window.label)
                            } label: {
                                Label(selected ? "已关注" : "在菜单栏关注", systemImage: selected ? "pin.fill" : "pin")
                                    .foregroundStyle(Color.tide)
                            }.buttonStyle(.plain)
                        }
                    }
                }
            } else {
                EmptyRow(icon: "chart.pie", text: "服务器尚未提供用量。服务未启用时，这里会保持空白。")
                InlineLink("服务器连接") { store.section = .connection }
            }
        }
    }
}
