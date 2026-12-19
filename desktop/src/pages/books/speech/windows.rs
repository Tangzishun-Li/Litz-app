//! Microsoft-signed installed WinRT voices only. Plain text goes directly to
//! SpeechSynthesizer. The generated WAV is streamed from memory to rodio.
use super::*;
use rodio::{Decoder, OutputStream, Sink};
use std::{
    io::Cursor as Bytes,
    sync::{mpsc, Arc, Mutex},
    thread,
};
use windows::{
    core::HSTRING,
    Media::SpeechSynthesis::SpeechSynthesizer,
    Storage::Streams::DataReader,
    Win32::System::WinRT::{RoInitialize, RoUninitialize, RO_INIT_MULTITHREADED},
};

#[derive(Default)]
struct Signal {
    paused: bool,
    cancelled: bool,
    sink: Option<Arc<Sink>>,
}

pub(super) struct Engine {
    send: mpsc::SyncSender<Utterance>,
    receive: mpsc::Receiver<Result<(), Failure>>,
    control: Arc<Mutex<Signal>>,
}

impl Output for Engine {
    fn create(language: Language, rate: f32) -> Result<Self, Failure> {
        let (send, work) = mpsc::sync_channel(1);
        let (reports, receive) = mpsc::channel();
        let signal = Arc::new(Mutex::new(Signal::default()));
        let control = signal.clone();
        thread::Builder::new()
            .name("reader-speech".into())
            .spawn(move || {
                if let Err(e) = run(language, rate, work, &reports, signal) {
                    let _ = reports.send(Err(e));
                }
            })
            .map_err(|_| Failure::Engine)?;
        Ok(Self {
            send,
            receive,
            control,
        })
    }
    fn speak(&mut self, text: Utterance) -> Result<(), Failure> {
        self.send.try_send(text).map_err(|_| Failure::Interrupted)
    }
    fn pause(&mut self, paused: bool) -> Result<(), Failure> {
        let mut state = self.control.lock().map_err(|_| Failure::Interrupted)?;
        state.paused = paused;
        if let Some(sink) = &state.sink {
            if paused {
                sink.pause();
            } else {
                sink.play();
            }
        }
        Ok(())
    }
    fn finished(&mut self) -> Result<bool, Failure> {
        match self.receive.try_recv() {
            Ok(result) => result.map(|_| true),
            Err(mpsc::TryRecvError::Empty) => Ok(false),
            Err(mpsc::TryRecvError::Disconnected) => Err(Failure::Interrupted),
        }
    }
}

impl Drop for Engine {
    fn drop(&mut self) {
        let mut state = self.control.lock().unwrap_or_else(|e| e.into_inner());
        state.cancelled = true;
        if let Some(sink) = state.sink.take() {
            sink.stop();
        }
    }
}

/// This guard is created and destroyed exclusively on the dedicated worker.
struct Apartment;
impl Drop for Apartment {
    fn drop(&mut self) {
        // SAFETY: run creates this guard only after RoInitialize succeeded,
        // and all WinRT references below have gone out of scope before it.
        unsafe {
            RoUninitialize();
        }
    }
}

fn synthesizer(language: Language, rate: f32) -> Result<SpeechSynthesizer, Failure> {
    let voices = SpeechSynthesizer::AllVoices().map_err(|_| Failure::Voice)?;
    let mut rank = 0;
    let mut voice = None;
    for i in 0..voices.Size().map_err(|_| Failure::Voice)? {
        let Ok(candidate) = voices.GetAt(i) else {
            continue;
        };
        let Ok(tag) = candidate.Language() else {
            continue;
        };
        let next = language.rank(&tag.to_string_lossy());
        if next > rank {
            rank = next;
            voice = Some(candidate);
        }
    }
    let chosen = voice.ok_or(Failure::Voice)?;
    let synth = SpeechSynthesizer::new().map_err(|_| Failure::Engine)?;
    synth.SetVoice(&chosen).map_err(|_| Failure::Voice)?;
    if (rate - 1.).abs() > 0.001 {
        synth
            .Options()
            .and_then(|o| o.SetSpeakingRate(f64::from(rate)))
            .map_err(|_| Failure::Engine)?;
    }
    Ok(synth)
}

fn synthesize(synth: &SpeechSynthesizer, text: Utterance) -> Result<Vec<u8>, Failure> {
    let raw = HSTRING::from(text.as_str());
    let stream = synth
        .SynthesizeTextToStreamAsync(&raw)
        .and_then(|op| op.get())
        .map_err(|_| Failure::Engine)?;
    let size = stream.Size().map_err(|_| Failure::Engine)?;
    if !(44..=16 << 20).contains(&size) {
        return Err(Failure::Engine);
    }
    let input = stream.GetInputStreamAt(0).map_err(|_| Failure::Engine)?;
    let reader = DataReader::CreateDataReader(&input).map_err(|_| Failure::Engine)?;
    let loaded = reader
        .LoadAsync(size as u32)
        .and_then(|op| op.get())
        .map_err(|_| Failure::Engine)?;
    if u64::from(loaded) != size {
        return Err(Failure::Engine);
    }
    let mut data = vec![0; size as usize];
    reader.ReadBytes(&mut data).map_err(|_| Failure::Engine)?;
    let _ = reader.Close();
    let _ = stream.Close();
    Ok(data)
}

fn run(
    language: Language,
    rate: f32,
    work: mpsc::Receiver<Utterance>,
    report: &mpsc::Sender<Result<(), Failure>>,
    control: Arc<Mutex<Signal>>,
) -> Result<(), Failure> {
    // SAFETY: this worker is a fresh thread, never the host UI apartment.
    unsafe { RoInitialize(RO_INIT_MULTITHREADED) }.map_err(|_| Failure::Engine)?;
    let _thread_apartment = Apartment;
    let synth = synthesizer(language, rate)?;
    let (_output, handle) = OutputStream::try_default().map_err(|_| Failure::Audio)?;
    let sink = Arc::new(Sink::try_new(&handle).map_err(|_| Failure::Audio)?);
    {
        let mut state = control.lock().map_err(|_| Failure::Interrupted)?;
        if state.cancelled {
            return Ok(());
        }
        if state.paused {
            sink.pause();
        }
        state.sink = Some(sink.clone());
    }
    while let Ok(text) = work.recv() {
        if control.lock().map_err(|_| Failure::Interrupted)?.cancelled {
            return Ok(());
        }
        let wave = synthesize(&synth, text)?;
        let decoder = Decoder::new(Bytes::new(wave)).map_err(|_| Failure::Audio)?;
        {
            // Never enqueue late audio after navigating away, even if the
            // underlying synthesis operation was already in flight.
            let state = control.lock().map_err(|_| Failure::Interrupted)?;
            if state.cancelled {
                return Ok(());
            }
            sink.append(decoder);
        }
        while !sink.empty() {
            if control.lock().map_err(|_| Failure::Interrupted)?.cancelled {
                return Ok(());
            }
            thread::sleep(Duration::from_millis(30));
        }
        if report.send(Ok(())).is_err() {
            break;
        }
    }
    let _ = synth.Close();
    Ok(())
}
