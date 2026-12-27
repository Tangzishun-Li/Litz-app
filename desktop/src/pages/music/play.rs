//! Decode on a worker rather than in the operating system's audio callback.
//! The sink sees only bounded, ready-to-play PCM. A slow NAS must never hold
//! a CoreAudio/WASAPI callback or the main window hostage.
use super::{
    library::{Source as Location, Track, MAX_MS},
    nas::{Profile, MAX_AUDIO},
    work::{Outcome, Stop},
};
use rodio::{buffer::SamplesBuffer, Decoder, OutputStream, Sink, Source};
mod race;
pub(super) use race::Lane;
use std::{
    collections::VecDeque,
    fs::File,
    io::{self, BufReader, Read, Seek, SeekFrom},
    sync::{
        atomic::{
            AtomicBool, AtomicU32, AtomicU64,
            Ordering::{Acquire, Release},
        },
        mpsc::{self, Receiver, TryRecvError},
        Arc, Condvar, Mutex,
    },
    thread,
    time::Duration,
};

const BAD_FILE: &str = "无法解码这首音乐，请检查音频格式或重新选择文件";
const OUTPUT: &str = "暂时没有可用的音频输出，请连接扬声器或耳机后重试";
const NET: &str = "飞牛播放中断，已保留进度";
const IDLE: u64 = u64::MAX;

#[derive(Default)]
struct Buffer {
    bytes: Vec<u8>,
    total: Option<u64>,
    finished: Option<Outcome<()>>,
}
#[derive(Default)]
struct BufferSlot {
    state: Mutex<Buffer>,
    changed: Condvar,
}
impl BufferSlot {
    fn extend(&self, part: &[u8], length: Option<u64>) -> Outcome<()> {
        let mut buf = self.state.lock().map_err(|_| NET)?;
        if buf.bytes.len().saturating_add(part.len()) > MAX_AUDIO
            || length.is_some_and(|v| v > MAX_AUDIO as u64)
        {
            return Err(NET);
        }
        buf.total = length;
        buf.bytes
            .try_reserve(part.len())
            .map_err(|_| "没有足够的内存缓冲音频")?;
        buf.bytes.extend_from_slice(part);
        self.changed.notify_all();
        Ok(())
    }
    fn finish(&self, result: Outcome<()>) {
        if let Ok(mut state) = self.state.lock() {
            state.finished = Some(result);
        }
        self.changed.notify_all();
    }
    fn failure(&self) -> Option<&'static str> {
        self.state
            .lock()
            .ok()
            .and_then(|b| b.finished.and_then(Result::err))
    }
}
struct RemoteReader {
    data: Arc<BufferSlot>,
    pos: u64,
    stop: Stop,
}
impl RemoteReader {
    fn wait<T>(&self, mut ready: impl FnMut(&Buffer) -> Option<T>) -> io::Result<T> {
        let invalid = || io::Error::other(NET);
        let mut state = self.data.state.lock().map_err(|_| invalid())?;
        loop {
            if self.stop.check().is_err() {
                return Err(invalid());
            }
            if let Some(v) = ready(&state) {
                return Ok(v);
            }
            if state.finished.is_some() {
                return Err(invalid());
            }
            state = self
                .data
                .changed
                .wait_timeout(state, Duration::from_millis(100))
                .map_err(|_| invalid())?
                .0;
        }
    }
}
impl Read for RemoteReader {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if out.is_empty() {
            return Ok(0);
        }
        let pos = self.pos as usize;
        let written = self.wait(|b| {
            if let Some(slice) = b.bytes.get(pos..).filter(|v| !v.is_empty()) {
                let len = slice.len().min(out.len());
                out[..len].copy_from_slice(&slice[..len]);
                Some(len)
            } else if b.finished == Some(Ok(())) {
                Some(0)
            } else {
                None
            }
        })?;
        self.pos += written as u64;
        Ok(written)
    }
}
impl Seek for RemoteReader {
    fn seek(&mut self, from: SeekFrom) -> io::Result<u64> {
        let at = match from {
            SeekFrom::Current(n) => self.pos.checked_add_signed(n),
            SeekFrom::Start(n) => Some(n),
            SeekFrom::End(n) => self
                .wait(|b| {
                    b.total
                        .or_else(|| (b.finished == Some(Ok(()))).then_some(b.bytes.len() as u64))
                })?
                .checked_add_signed(n),
        };
        self.pos = at
            .filter(|&p| p <= MAX_AUDIO as u64)
            .ok_or_else(|| io::Error::other(NET))?;
        Ok(self.pos)
    }
}

const PROBE: usize = 256 * 1024;

fn source_format(header: Vec<u8>) -> Option<String> {
    use symphonia::core::{
        io::MediaSourceStream,
        meta::{Limit, MetadataOptions},
        probe::Hint,
    };
    let stream = MediaSourceStream::new(Box::new(io::Cursor::new(header)), Default::default());
    let media = symphonia::default::get_probe()
        .format(
            &Hint::new(),
            stream,
            &Default::default(),
            &MetadataOptions {
                limit_visual_bytes: Limit::Maximum(PROBE),
                limit_metadata_bytes: Limit::Maximum(PROBE),
            },
        )
        .ok()?;
    let info = &media.format.default_track()?.codec_params;
    let codec = symphonia::default::get_codecs()
        .get_codec(info.codec)?
        .short_name
        .to_uppercase();
    Some(match info.bits_per_sample.filter(|v| *v != 0) {
        Some(depth) => format!("{codec} · {depth} bit"),
        None => codec,
    })
}

fn description(
    header: Vec<u8>,
    bytes: Option<u64>,
    ms: u64,
    decoder: &impl Source<Item = i16>,
) -> String {
    let mut fields = Vec::new();
    if let Some(codec) = source_format(header) {
        fields.push(codec);
    }
    fields.push(format!("{} Hz", decoder.sample_rate()));
    fields.push(match decoder.channels() {
        1 => "单声道".into(),
        2 => "立体声".into(),
        n => format!("{n} 声道"),
    });
    if let Some(n) = bytes.filter(|_| ms > 0) {
        fields.push(format!("约 {:.0} kbps", n as f64 * 8. / ms as f64));
    }
    fields.join("   ·   ")
}

struct Control {
    quality: std::sync::OnceLock<String>,
    race: std::sync::OnceLock<Arc<race::Race>>,
    stop: Stop,
    sink: Mutex<Option<Arc<Sink>>>,
    paused: AtomicBool,
    volume: AtomicU32,
    seek: AtomicU64,
    position: AtomicU64,
    ready: AtomicBool,
    waiting: AtomicBool,
}
impl Control {
    fn new(ms: u64, volume: f32, paused: bool) -> Self {
        Self {
            quality: Default::default(),
            race: Default::default(),
            stop: Stop::default(),
            sink: Mutex::new(None),
            paused: AtomicBool::new(paused),
            volume: AtomicU32::new(volume.to_bits()),
            seek: AtomicU64::new(if ms > 0 { ms } else { IDLE }),
            position: AtomicU64::new(ms),
            ready: AtomicBool::new(false),
            waiting: AtomicBool::new(true),
        }
    }
    fn sync(&self) {
        if let Ok(dest) = self.sink.lock() {
            if let Some(out) = dest.as_ref() {
                out.set_volume(f32::from_bits(self.volume.load(Acquire)));
                if self.stop.check().is_err() {
                    out.stop();
                } else if self.paused.load(Acquire) {
                    out.pause();
                } else {
                    out.play();
                }
            }
        }
    }
    fn detach(&self) {
        if let Ok(mut dest) = self.sink.lock() {
            if let Some(old) = dest.take() {
                old.stop();
            }
        }
    }
    fn open(&self, create: &mut impl FnMut() -> Outcome<Sink>) -> Outcome<Arc<Sink>> {
        self.stop.check()?;
        let sink = Arc::new(create()?);
        sink.pause();
        *self.sink.lock().map_err(|_| OUTPUT)? = Some(sink.clone());
        self.sync();
        Ok(sink)
    }
    fn enqueue(&self, sink: &Arc<Sink>, chunk: SamplesBuffer<i16>) -> Outcome<bool> {
        // A seek can retire a sink while a slow decoder is preparing the
        // previous chunk. Never append to a stopped sink (which restarts it).
        let active = self.sink.lock().map_err(|_| OUTPUT)?;
        self.stop.check()?;
        if self.seek.load(Acquire) != IDLE || active.as_ref().is_none_or(|s| !Arc::ptr_eq(s, sink))
        {
            return Ok(false);
        }
        sink.append(chunk);
        Ok(true)
    }
}

pub(super) struct Player {
    _proof: Arc<super::delivery::Proof>,
    ctrl: Arc<Control>,
    events: Receiver<Outcome<()>>,
}
impl Player {
    pub fn start(t: Track, profile: Option<Profile>, pos: u64, volume: f32) -> Self {
        Self::launch(t, profile, None, pos, volume, false)
    }
    pub fn launch(
        t: Track,
        profile: Option<Profile>,
        online: Option<super::online::Request>,
        pos: u64,
        volume: f32,
        paused: bool,
    ) -> Self {
        let proof = super::delivery::Proof::playing(&t.id);
        let current = Arc::downgrade(&proof);
        // A fallback must inherit pause before the decoder can open a sink.
        let ctrl = Arc::new(Control::new(pos, volume, paused));
        let shared = ctrl.clone();
        let (tx, events) = mpsc::sync_channel(1);
        let _ = thread::Builder::new()
            .name("music-decoder".into())
            .spawn(move || {
                let outcome = run(&t, profile, online, &shared, current);
                if let Some(race) = shared.race.get() {
                    race.cancel();
                }
                shared.detach();
                shared.stop.cancel();
                let _ = tx.send(outcome);
            });
        Self {
            ctrl,
            events,
            _proof: proof,
        }
    }
    pub fn quality(&self) -> Option<&str> {
        self.ctrl.quality.get().map(String::as_str)
    }
    pub fn lane(&self) -> Option<Lane> {
        self.ctrl.race.get()?.winner()
    }
    pub fn fallback(&self, error: &str, initial_library: bool) -> Option<(Lane, bool)> {
        if error == OUTPUT || error == super::work::CANCELLED {
            return None;
        }
        let lane = match self.ctrl.race.get() {
            Some(race) => race.alternate()?,
            None if initial_library => Lane::Cloud,
            None => return None,
        };
        Some((lane, self.paused()))
    }
    pub fn ready(&self) -> bool {
        self.ctrl.ready.load(Acquire)
    }
    pub fn paused(&self) -> bool {
        self.ctrl.paused.load(Acquire)
    }
    pub fn waiting(&self) -> bool {
        self.ctrl.waiting.load(Acquire)
    }
    pub fn position(&self) -> u64 {
        self.ctrl.position.load(Acquire)
    }
    pub fn pause(&self, paused: bool) {
        self.ctrl.paused.store(paused, Release);
        self.ctrl.sync();
    }
    pub fn volume(&self, v: f32) {
        self.ctrl.volume.store(v.clamp(0., 1.).to_bits(), Release);
        self.ctrl.sync();
    }
    pub fn seek(&self, ms: u64) {
        self.ctrl.seek.store(ms.min(MAX_MS), Release);
        self.ctrl.position.store(ms.min(MAX_MS), Release);
        self.ctrl.waiting.store(true, Release);
        self.ctrl.detach();
    }
    pub fn ended(&self) -> Option<Outcome<()>> {
        match self.events.try_recv() {
            Ok(x) => Some(x),
            Err(TryRecvError::Disconnected) => Some(Err(BAD_FILE)),
            Err(TryRecvError::Empty) => None,
        }
    }
}
impl Drop for Player {
    fn drop(&mut self) {
        self.ctrl.stop.cancel();
        if let Some(race) = self.ctrl.race.get() {
            race.cancel();
        }
        self.ctrl.detach();
    }
}

fn run(
    t: &Track,
    profile: Option<Profile>,
    online: Option<super::online::Request>,
    ctrl: &Arc<Control>,
    current: std::sync::Weak<super::delivery::Proof>,
) -> Outcome<()> {
    match &t.source {
        Location::Local(path) => {
            let file = File::open(path).map_err(|_| "没有找到音频，请重新挂载磁盘或导入文件")?;
            render(BufReader::new(file), ctrl, None, t.duration)
        }
        Location::Online | Location::Nas { .. } => {
            let buffer = Arc::new(BufferSlot::default());
            match (online, profile) {
                (Some(request), Some(user))
                    if matches!(t.source, Location::Nas { .. }) && user.relay =>
                {
                    let race = ctrl.race.get_or_init(|| Arc::new(race::Race::default()));
                    ctrl.stop.check()?;
                    race.start(t.clone(), user, request, &buffer, current);
                }
                (online, profile) => {
                    let feed = buffer.clone();
                    let track = t.clone();
                    let stop = ctrl.stop.clone();
                    thread::Builder::new()
                        .name("music-stream".into())
                        .spawn(move || {
                            let append = |part: &[u8], size| feed.extend(part, size);
                            let status = match (online, profile) {
                                (Some(request), _) => request.stream(&stop, append),
                                (_, Some(user)) => user.stream(&track, &stop, append, |route| {
                                    if let Some(owner) = current.upgrade() {
                                        owner.record(super::delivery::Kind::Audio, route);
                                    }
                                }),
                                _ => Err("请重新连接音乐服务"),
                            };
                            feed.finish(status);
                        })
                        .map_err(|_| NET)?;
                }
            }
            let source = RemoteReader {
                data: buffer.clone(),
                pos: 0,
                stop: ctrl.stop.clone(),
            };
            render(source, ctrl, Some(&buffer), t.duration)
        }
    }
}

fn render<R: Read + Seek + Send + Sync + 'static>(
    mut reader: R,
    ctrl: &Control,
    remote: Option<&BufferSlot>,
    duration: u64,
) -> Outcome<()> {
    let mut header = Vec::new();
    let mut bytes = None;
    if remote.is_none() {
        bytes = reader.seek(SeekFrom::End(0)).ok();
        reader.rewind().map_err(|_| BAD_FILE)?;
        let _ = reader.by_ref().take(PROBE as u64).read_to_end(&mut header);
        reader.rewind().map_err(|_| BAD_FILE)?;
    }
    let decoder = Decoder::new(reader)
        .map_err(|_| remote.and_then(BufferSlot::failure).unwrap_or(BAD_FILE))?;
    ctrl.stop.check()?;
    if let Some(buffer) = remote.and_then(|slot| slot.state.lock().ok()) {
        header.extend_from_slice(&buffer.bytes[..buffer.bytes.len().min(PROBE)]);
        bytes = buffer.total;
    }
    let duration_ms = decoder
        .total_duration()
        .map_or(duration, |d| d.as_millis() as u64);
    let mut quality = description(header, bytes, duration_ms, &decoder);
    if let Some(lane) = ctrl.race.get().and_then(|race| race.winner()) {
        quality = format!("{}   ·   {quality}", lane.label());
    }
    let _ = ctrl.quality.set(quality);
    let (_stream, handle) = OutputStream::try_default().map_err(|_| OUTPUT)?;
    feed_audio(decoder, ctrl, remote, duration, || {
        Sink::try_new(&handle).map_err(|_| OUTPUT)
    })
}

// Begin with one short buffer. Once playback has started keep the usual
// 125 ms chunks so a slow source still has time to deliver the next packet.
fn chunk_samples(rate: u32, channels: u16, first: bool) -> usize {
    let frames = if first { rate / 32 } else { rate / 8 };
    frames as usize * channels as usize
}

fn feed_audio(
    mut decoder: impl Source<Item = i16>,
    ctrl: &Control,
    remote: Option<&BufferSlot>,
    duration: u64,
    mut create: impl FnMut() -> Outcome<Sink>,
) -> Outcome<()> {
    let mut sink = ctrl.open(&mut create)?;
    let mut queued = VecDeque::<u64>::new();
    let mut end = false;
    let mut cursor = 0u64;
    let mut base = 0u64;
    loop {
        ctrl.stop.check()?;
        let target = ctrl.seek.swap(IDLE, Acquire);
        if target != IDLE {
            ctrl.waiting.store(true, Release);
            ctrl.detach();
            queued.clear();
            decoder
                .try_seek(Duration::from_millis(target))
                .map_err(|_| {
                    remote
                        .and_then(BufferSlot::failure)
                        .unwrap_or("当前音频无法定位，请从头播放或更换文件")
                })?;
            base = target;
            cursor = 0;
            end = false;
            sink = ctrl.open(&mut create)?;
        }
        let left = sink.len();
        while queued.len() > left {
            queued.pop_front();
        }
        if let Some(at) = queued.front() {
            let now = at
                .saturating_add(sink.get_pos().as_millis() as u64)
                .min(MAX_MS);
            if ctrl.seek.load(Acquire) == IDLE {
                ctrl.position.fetch_max(now, Release);
            }
        }
        if end && left == 0 {
            if let Some(failure) = remote.and_then(BufferSlot::failure) {
                return Err(failure);
            }
            if cursor == 0 && base == 0 {
                return Err(BAD_FILE);
            }
            if duration > 0 && base.saturating_add(cursor / 1000).saturating_add(5000) < duration {
                return Err(if remote.is_some() { NET } else { BAD_FILE });
            }
            return Ok(());
        }
        if ctrl.paused.load(Acquire) || left >= 4 || end {
            thread::sleep(Duration::from_millis(15));
            continue;
        }
        let channels = decoder.channels();
        let rate = decoder.sample_rate();
        if !(1..=16).contains(&channels) || !(4_000..=384_000).contains(&rate) {
            return Err(BAD_FILE);
        }
        let count = chunk_samples(rate, channels, cursor == 0);
        let chunk = decoder.by_ref().take(count).collect::<Vec<_>>();
        ctrl.stop.check()?;
        if ctrl.seek.load(Acquire) != IDLE {
            continue;
        }
        if chunk.is_empty() {
            end = true;
            continue;
        }
        let at = base + cursor / 1000;
        cursor += chunk.len() as u64 * 1_000_000 / u64::from(channels) / u64::from(rate);
        if !ctrl.enqueue(&sink, SamplesBuffer::new(channels, rate, chunk))? {
            continue;
        }
        queued.push_back(at);
        ctrl.ready.store(true, Release);
        ctrl.waiting.store(false, Release);
    }
}

#[cfg(test)]
mod tests {
    use super::super::files::sample_wav;
    use super::super::work::CANCELLED;
    use super::*;
    #[test]
    fn first_enqueue_needs_only_a_quarter_of_a_regular_chunk() {
        for (rate, channels) in [(8_000, 1), (44_100, 2), (48_000, 2), (192_000, 6)] {
            let first = chunk_samples(rate, channels, true);
            let normal = chunk_samples(rate, channels, false);
            assert!(first > 0 && first * 4 <= normal);
            assert_eq!(first % channels as usize, 0);
            assert_eq!(normal, (rate as usize / 8) * channels as usize);
        }
    }
    #[test]
    fn format_uses_actual_source_not_output_device() {
        let wav = super::super::files::sample_wav();
        let d = Decoder::new(io::Cursor::new(wav.clone())).unwrap();
        let label = description(wav, None, 0, &d);
        assert!(
            label.contains("8000 Hz") && label.contains("单声道") && label.contains("16 bit"),
            "{label}"
        );
        assert!(!label.contains("kbps"));
    }

    #[test]
    fn decoded_samples_seek_and_finish_on_an_in_memory_sink() {
        let mut wav = sample_wav();
        for pair in wav[44..].as_chunks_mut::<2>().0 {
            pair.copy_from_slice(&8192_i16.to_le_bytes());
        }
        let decoder = Decoder::new(io::Cursor::new(wav)).unwrap();
        let ctrl = Arc::new(Control::new(500, 0.5, false));
        let output = ctrl.clone();
        let (send, receive) = mpsc::channel();
        let handle = thread::spawn(move || {
            let result = feed_audio(decoder, &output, None, 1000, || {
                let (sink, rx) = Sink::new_idle();
                send.send(rx).map_err(|_| OUTPUT)?;
                Ok(sink)
            });
            output.detach();
            result
        });
        // Initial seek replaces the pre-seek output before the first sample.
        let _unused = receive.recv_timeout(Duration::from_secs(3)).unwrap();
        let mut audio = receive.recv_timeout(Duration::from_secs(3)).unwrap();
        let deadline = std::time::Instant::now() + Duration::from_secs(5);
        let mut samples = 0;
        while !handle.is_finished() {
            if std::time::Instant::now() > deadline {
                ctrl.stop.cancel();
                panic!("synthetic output did not finish");
            }
            for value in audio.by_ref().take(400) {
                if value != 0. {
                    assert!((value - 0.125).abs() < 0.001);
                    samples += 1;
                }
            }
            thread::sleep(Duration::from_millis(1));
        }
        handle.join().unwrap().unwrap();
        assert!(ctrl.ready.load(Acquire));
        assert_eq!(samples, 4000);
    }
    #[test]
    fn a_retired_sink_never_receives_late_audio() {
        let ctrl = Control::new(0, 1., false);
        let sink = ctrl.open(&mut || Ok(Sink::new_idle().0)).unwrap();
        ctrl.detach();
        assert!(!ctrl
            .enqueue(&sink, SamplesBuffer::new(1, 8000, vec![1_i16; 512]))
            .unwrap());
        assert!(sink.empty());
    }
    #[test]
    fn progressive_reader_seeks_received_audio_and_checks_range() {
        let bytes = sample_wav();
        let data = Arc::new(BufferSlot::default());
        let mut r = RemoteReader {
            data: data.clone(),
            pos: 0,
            stop: Stop::default(),
        };
        data.extend(&bytes[..100], Some(bytes.len() as u64))
            .unwrap();
        assert_eq!(r.seek(SeekFrom::End(-10)).unwrap(), bytes.len() as u64 - 10);
        assert!(r.seek(SeekFrom::Start(MAX_AUDIO as u64 + 1)).is_err());
        data.extend(&bytes[100..], Some(bytes.len() as u64))
            .unwrap();
        data.finish(Ok(()));
        let mut tail = Vec::new();
        r.read_to_end(&mut tail).unwrap();
        assert_eq!(tail, &bytes[bytes.len() - 10..]);
        r.seek(SeekFrom::Start(0)).unwrap();
        let mut decoder = Decoder::new(r).unwrap();
        assert_eq!(decoder.channels(), 1);
        assert_eq!(decoder.sample_rate(), 8_000);
        assert_eq!(decoder.next(), Some(0));
        decoder.try_seek(Duration::from_millis(500)).unwrap();
        assert_eq!(decoder.next(), Some(0));
    }
    #[test]
    fn incomplete_body_or_cancelled_read_is_not_eof() {
        let data = Arc::new(BufferSlot::default());
        let mut r = RemoteReader {
            data: data.clone(),
            pos: 0,
            stop: Stop::default(),
        };
        data.finish(Err(NET));
        assert!(r.read(&mut [0; 10]).is_err());
        let mut r = RemoteReader {
            data: Arc::new(BufferSlot::default()),
            pos: 0,
            stop: Stop::default(),
        };
        r.stop.cancel();
        assert!(r.read(&mut [0; 1]).is_err());
    }
    #[test]
    fn an_early_library_failure_keeps_pause_before_the_next_sink_opens() {
        let (_tx, events) = mpsc::sync_channel(1);
        let player = Player {
            _proof: Arc::default(),
            ctrl: Arc::new(Control::new(6200, 0.5, false)),
            events,
        };
        assert_eq!(player.fallback(NET, true), Some((Lane::Cloud, false)));
        player.pause(true);
        for error in [NET, BAD_FILE] {
            let (lane, paused) = player.fallback(error, true).unwrap();
            assert_eq!(lane, Lane::Cloud);
            assert!(paused);
            let next = Control::new(player.position(), 0.5, paused);
            let sink = next.open(&mut || Ok(Sink::new_idle().0)).unwrap();
            assert!(sink.is_paused());
            assert_eq!(next.position.load(Acquire), 6200);
        }
        assert_eq!(player.fallback(OUTPUT, true), None);
        assert_eq!(player.fallback(CANCELLED, true), None);
        assert_eq!(player.fallback(NET, false), None);
    }

    #[test]
    fn stop_and_seek_do_not_need_a_device() {
        let ctrl = Arc::new(Control::new(0, 0.5, false));
        let (_tx, events) = mpsc::sync_channel(1);
        let p = Player {
            _proof: Arc::default(),
            ctrl: ctrl.clone(),
            events,
        };
        p.pause(true);
        p.seek(6000);
        p.volume(0.25);
        assert_eq!(p.position(), 6000);
        assert!(p.paused());
        drop(p);
        assert_eq!(ctrl.stop.check(), Err(CANCELLED));
    }
}
