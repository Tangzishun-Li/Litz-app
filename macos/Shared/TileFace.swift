import SwiftUI

struct TileFace: View {
    let data: TileSnapshot
    let kind: TileKind
    let tint: CardTint
    var system = false
    var stale = false

    private var accent: Color { tint.accent }
    private var text: Color { tint.foreground }
    private var dim: Color { text.opacity(0.72) }

    var body: some View {
        GeometryReader { proxy in
            let wide = proxy.size.width > 255
            let tall = proxy.size.height > 250
            VStack(alignment: .leading, spacing: 0) {
                HStack(spacing: 7) {
                    Image(systemName: kind.icon).foregroundStyle(accent)
                        .font(.system(size: 14, weight: .medium))
                    Text(kind.title).font(.system(size: 13, weight: .semibold))
                    Spacer(minLength: 0)
                    if wide {
                        Text(stale ? "上次采样" : data.timestamp.formatted(date: .omitted, time: .shortened))
                            .font(.digits(11, weight: .medium)).foregroundStyle(dim)
                    }
                }
                Spacer(minLength: 7)
                switch kind {
                case .device: machine(local: false, wide: wide)
                case .mac: machine(local: true, wide: wide)
                case .quota: balance(wide: wide)
                case .reader: reader(wide: wide)
                case .music: music(wide: wide)
                }
                if tall {
                    Spacer(minLength: 16)
                    Rectangle().fill(text.opacity(0.16)).frame(height: 1)
                    Spacer(minLength: 12)
                    if kind == .mac {
                        extra("arrow.down", "下载", throughput(data.local.incoming))
                        extra("arrow.up", "上传", throughput(data.local.outgoing))
                    } else {
                        extra("server.rack", "服务器在线", data.count)
                        extra("gauge.with.dots.needle.67percent", "AI 余量", quotaText)
                        extra("newspaper", "未读", unreadText)
                    }
                }
                Spacer(minLength: 5)
                Text(caption)
                    .font(.system(size: 11.5, weight: .medium)).foregroundStyle(dim)
                    .lineLimit(1).truncationMode(.middle)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
            .padding(wide ? 18 : 15)
            .foregroundStyle(text)
            .lineLimit(1)
            .minimumScaleFactor(0.8)
        }
        .background(system ? Color.clear : tint.background)
    }

    private var quotaText: String { pct(data.quota) }
    private var unreadText: String { data.unread.map { String($0) } ?? "—" }
    private var caption: String {
        if stale { return "上次  " + data.timestamp.formatted(date: .omitted, time: .shortened) }
        if data.delayed && kind != .mac && kind != .music { return "等待刷新" }
        switch kind {
        case .device:
            guard let name = data.server else { return "请连接或选择服务器" }
            return (data.online == nil ? "待更新 · " : data.online == true ? "在线 · " : "离线 · ") + name
        case .mac:
            if system { return "采样  " + data.timestamp.formatted(date: .omitted, time: .shortened) }
            return "↓ " + throughput(data.local.incoming, small: true) + "    ↑ " + throughput(data.local.outgoing, small: true)
        case .quota:
            if let reset = data.reset {
                if reset <= data.timestamp { return "额度重置待更新" }
                return reset.formatted(.dateTime.month(.twoDigits).day(.twoDigits).hour().minute()) + " 重置"
            }
            return data.account == nil ? "暂无用量来源" : "剩余额度"
        case .reader: return data.unread == nil ? "未收到统计" : (data.unread == 0 ? "全部读完了" : "篇未读文章")
        case .music:
            guard data.song != nil else { return "打开本机音乐" }
            return playbackTime(data.position) + "  /  " + playbackTime(data.duration)
        }
    }

    private func machine(local: Bool, wide: Bool) -> some View {
        let cpu = local ? data.local.cpu : data.cpu
        let memory = local ? data.local.memory : data.memory
        return HStack(spacing: wide ? 22 : 8) {
            machineMetric("CPU", value: cpu, wide: wide, ink: accent)
            machineMetric("内存", value: memory, wide: wide, ink: tint == .navy ? .lilac : text)
        }
    }

    private func machineMetric(_ name: String, value: Double?, wide: Bool, ink: Color) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            Text(name).foregroundStyle(dim).font(.system(size: 11, weight: .medium))
            Text(pct(value)).font(.digits(wide ? 30 : 22))
            TrackBar(percent: value, ink: ink, height: 4)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func balance(wide: Bool) -> some View {
        HStack(spacing: wide ? 18 : 10) {
            ZStack {
                UsageArc(value: data.quota, color: accent, weight: wide ? 6 : 5)
                Text(quotaText).font(.digits(wide ? 19 : 14)).minimumScaleFactor(0.65).padding(3)
            }.frame(width: wide ? 62 : 51, height: wide ? 62 : 51)
            VStack(alignment: .leading, spacing: 4) {
                Text(data.account ?? "AI").font(.system(size: wide ? 18 : 13, weight: .semibold))
                Text(data.window ?? "余量").font(.digits(12)).foregroundStyle(dim)
            }
        }.padding(.leading, 3)
    }

    private func reader(wide: Bool) -> some View {
        HStack {
            Text(unreadText).font(.digits(wide ? 48 : 36))
            Spacer()
            Image(systemName: "text.book.closed").font(.system(size: wide ? 41 : 32, weight: .light))
                .foregroundStyle(accent.opacity(0.8))
        }
    }

    private func music(wide: Bool) -> some View {
        VStack(alignment: .leading, spacing: 9) {
            Label(data.playing ? "播放中" : (data.song == nil ? "暂无歌曲" : "已暂停"),
                  systemImage: data.playing ? "waveform" : "pause")
                .font(.system(size: 12)).foregroundStyle(accent)
            Text(data.song ?? "音乐").font(.system(size: wide ? 20 : 16, weight: .semibold))
            TrackBar(percent: data.duration > 0 ? data.position * 100 / data.duration : nil, ink: accent)
        }
    }

    private func extra(_ icon: String, _ label: String, _ value: String) -> some View {
        HStack {
            Label(label, systemImage: icon).font(.system(size: 14)).foregroundStyle(dim)
            Spacer()
            Text(value).font(.digits(17))
        }.padding(.vertical, 6)
    }
}
