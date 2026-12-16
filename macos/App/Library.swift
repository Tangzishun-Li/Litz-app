import SwiftUI

struct PlayerStrip: View {
    @ObservedObject var music: Transport
    var privateMode = false

    var body: some View {
        HStack(spacing: 8) {
            Text(privateMode ? "本机音乐" : (music.state.title ?? "本机音乐"))
                .font(.system(size: 13, weight: .medium)).lineLimit(1).truncationMode(.middle)
            Spacer(minLength: 0)
            RoundButton(icon: "backward.end.fill", label: "上一首") { music.move(-1) }
                .disabled(music.queue.isEmpty)
            RoundButton(icon: music.state.playing ? "pause.fill" : "play.fill",
                        label: music.state.playing ? "暂停" : "播放", prominent: true) { music.toggle() }
            RoundButton(icon: "forward.end.fill", label: "下一首") { music.move(1) }
                .disabled(music.queue.isEmpty)
        }
    }
}

struct SideAudio: View {
    @ObservedObject var store: DeskStore
    @ObservedObject var music: Transport

    var body: some View {
        if let current = music.state.title, store.section != .audio {
            VStack(alignment: .leading, spacing: 9) {
                HStack {
                    Button { store.section = .audio } label: {
                        Text(store.settings.concealNames ? "本机音乐" : current)
                            .lineLimit(1).truncationMode(.middle).font(.wen(14))
                    }.buttonStyle(.plain)
                    Spacer(minLength: 0)
                    Button { music.toggle() } label: {
                        Image(systemName: music.state.playing ? "pause.fill" : "play.fill")
                    }.buttonStyle(.plain).accessibilityLabel(music.state.playing ? "暂停" : "播放")
                }
                TrackBar(percent: music.state.progress / max(1, music.state.duration) * 100, ink: .foam, height: 3)
            }.padding(12).foregroundStyle(Color.white)
                .background(Color.navy, in: RoundedRectangle(cornerRadius: 15))
        }
    }
}

struct LibraryView: View {
    @ObservedObject var music: Transport

    var body: some View {
        Block(.navy, spacing: 16, inset: 24) {
            HStack(spacing: 23) {
                ZStack {
                    Circle().fill(Color.black.opacity(0.26))
                    ForEach(0..<7, id: \.self) { n in
                        Circle().stroke(Color.white.opacity(0.12), lineWidth: 0.7)
                            .padding(CGFloat(5 + n * 5))
                    }
                    Circle().fill(Color.foam).frame(width: 54, height: 54)
                    Image(systemName: "music.note").font(.title).foregroundStyle(Color.navy)
                }.frame(width: 135, height: 135).accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 12) {
                    Text(music.state.title ?? "本机音乐").font(.wen(24))
                        .foregroundStyle(Color.white).lineLimit(1).truncationMode(.middle)
                    HStack(spacing: 12) {
                        Text(playbackTime(music.state.progress))
                        Slider(value: Binding(get: { music.state.progress }, set: { music.seek($0) }),
                               in: 0...max(1, music.state.duration))
                            .tint(Color.foam)
                            .disabled(music.state.duration <= 0)
                            .accessibilityLabel("播放进度")
                        Text(playbackTime(music.state.duration))
                    }.font(.digits(12)).foregroundStyle(Color.cloud)
                    HStack(spacing: 13) {
                        RoundButton(icon: "backward.end.fill", label: "上一首") { music.move(-1) }
                            .disabled(music.queue.isEmpty)
                        RoundButton(icon: music.state.playing ? "pause.fill" : "play.fill",
                                    label: music.state.playing ? "暂停" : "播放") { music.toggle() }
                        RoundButton(icon: "forward.end.fill", label: "下一首") { music.move(1) }
                            .disabled(music.queue.isEmpty)
                        RoundButton(icon: "stop.fill", label: "停止播放") { music.stop() }
                            .disabled(music.state.title == nil)
                        Spacer()
                        Button("添加音频…") { music.pickFiles() }.buttonStyle(Primary())
                    }
                }
            }
        }
        if let error = music.error { Text(error).foregroundStyle(Color.copper) }
        Block {
            HStack {
                Heading("播放队列 · \(music.queue.count)", "music.note.list")
                Spacer()
                Button("清空队列") { music.clear() }.disabled(music.queue.isEmpty)
            }
            if music.queue.isEmpty {
                EmptyRow(icon: "folder", text: "从 Mac 或已挂载的共享目录选择音频。队列仅在这次运行中保留，不会上传文件。")
            } else {
                LazyVStack(spacing: 8) {
                    ForEach(Array(music.queue.enumerated()), id: \.element.id) { index, song in
                        HStack {
                            let active = index == music.current && music.state.title != nil
                            Button { music.select(index) } label: {
                                HStack(spacing: 14) {
                                    Image(systemName: active ? "waveform" : "music.note").frame(width: 22)
                                    Text(song.title).font(.system(size: 14)).lineLimit(1).truncationMode(.middle)
                                    Spacer()
                                }.foregroundStyle(active ? Color.tide : Color.ink)
                                    .contentShape(Rectangle()).frame(height: 35)
                            }.buttonStyle(.plain)
                            Button { music.remove(index) } label: {
                                Image(systemName: "xmark")
                            }.buttonStyle(.plain).help("从队列移除").accessibilityLabel("从队列移除")
                        }
                    }
                }
            }
        }
    }
}
