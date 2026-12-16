import AppKit
import AVFoundation
import Combine
import UniformTypeIdentifiers

struct Song: Identifiable {
    let id = UUID()
    let url: URL
    var title: String { url.deletingPathExtension().lastPathComponent }
}

@MainActor
final class Transport: NSObject, ObservableObject, AVAudioPlayerDelegate {
    @Published private(set) var queue: [Song] = []
    @Published private(set) var current = 0
    @Published private(set) var state = NowPlaying()
    @Published private(set) var error: String?
    private var player: AVAudioPlayer?
    private var scoped: URL?

    func pickFiles() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.audio]
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = false
        panel.prompt = "加入队列"
        guard panel.runModal() == .OK else { return }
        let empty = queue.isEmpty
        queue.append(contentsOf: panel.urls.map { Song(url: $0) })
        if empty { select(0) }
    }

    func select(_ index: Int) {
        guard queue.indices.contains(index) else { return }
        releaseAudio()
        current = index
        error = nil
        let file = queue[current]
        if file.url.startAccessingSecurityScopedResource() { scoped = file.url }
        do {
            let audio = try AVAudioPlayer(contentsOf: file.url)
            audio.delegate = self
            guard audio.prepareToPlay(), audio.play() else { throw CocoaError(.fileReadUnknown) }
            player = audio
            update()
        } catch {
            releaseAudio()
            self.error = "无法播放这首歌。请检查文件格式和读取权限。"
        }
    }

    func toggle() {
        guard let player else {
            if queue.isEmpty { pickFiles() } else { select(current) }
            return
        }
        if player.isPlaying { player.pause() }
        else if !player.play() { error = "无法恢复播放，请重新选一首歌。" }
        update()
    }

    func move(_ offset: Int) {
        guard !queue.isEmpty else { return }
        select((current + offset + queue.count) % queue.count)
    }

    func stop() {
        releaseAudio()
        error = nil
    }

    func clear() {
        stop()
        current = 0
        queue.removeAll()
    }

    func remove(_ index: Int) {
        guard queue.indices.contains(index) else { return }
        if current == index { stop() }
        queue.remove(at: index)
        if index < current { current -= 1 }
        current = max(0, min(queue.count - 1, current))
    }

    func seek(_ seconds: Double) {
        guard let player else { return }
        player.currentTime = max(0, min(seconds, player.duration))
        update()
    }

    func update() {
        guard let player, queue.indices.contains(current) else { return }
        let next = NowPlaying(title: queue[current].title, playing: player.isPlaying,
                              progress: player.currentTime, duration: player.duration)
        if state != next { state = next }
    }

    private func releaseAudio() {
        player?.delegate = nil
        player?.stop()
        player = nil
        scoped?.stopAccessingSecurityScopedResource()
        scoped = nil
        state = NowPlaying()
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor [weak self] in
            guard let self, self.player === player else { return }
            if flag && self.current + 1 < self.queue.count { self.select(self.current + 1) }
            else {
                self.stop()
                if !flag { self.error = "音频播放中断。" }
            }
        }
    }
}
