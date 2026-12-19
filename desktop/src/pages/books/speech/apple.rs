//! AVFAudio is used only from the main UI thread. Retained objects outlive
//! the frame in which the utterance starts. No process or file is involved.
use super::*;
use objc2::{class, msg_send, rc::Retained, runtime::AnyObject, MainThreadMarker};
use objc2_foundation::NSString;
use std::time::Instant;

#[link(name = "AVFAudio", kind = "framework")]
extern "C" {
    static AVSpeechUtteranceDefaultSpeechRate: f32;
}

pub(super) struct Engine {
    _main: MainThreadMarker,
    synth: Retained<AnyObject>,
    voice: Retained<AnyObject>,
    utterance: Option<Retained<AnyObject>>,
    started: Instant,
    reported_speaking: bool,
    rate: f32,
}

impl Output for Engine {
    fn create(language: Language, rate: f32) -> Result<Self, Failure> {
        let main = MainThreadMarker::new().ok_or(Failure::Engine)?;
        // SAFETY: Speech synthesis is available on the supported Apple
        // Silicon releases. speechVoices returns an immutable NSArray.
        // Only its own elements are queried for identifier and language.
        unsafe {
            let voices: Option<Retained<AnyObject>> =
                msg_send![class!(AVSpeechSynthesisVoice), speechVoices];
            let voices = voices.ok_or(Failure::Voice)?;
            let count: usize = msg_send![&voices, count];
            let mut selected = None;
            let mut rank = 0;
            for i in 0..count.min(1024) {
                let obj: Retained<AnyObject> = msg_send![&voices,objectAtIndex:i];
                let id: Retained<NSString> = msg_send![&obj, identifier];
                let tag: Retained<NSString> = msg_send![&obj, language];
                // Restrict the picker to Apple system voice identifiers. Never
                // choose third-party extensions, Personal Voice, or a fallback
                // provider in response to missing voice assets.
                let name = id.to_string();
                if ![
                    "com.apple.voice.compact.",
                    "com.apple.voice.enhanced.",
                    "com.apple.voice.premium.",
                    "com.apple.speech.synthesis.voice.",
                ]
                .iter()
                .any(|prefix| name.starts_with(prefix))
                {
                    continue;
                }
                let rating = language.rank(&tag.to_string());
                if rating > rank {
                    rank = rating;
                    selected = Some(obj);
                }
            }
            let voice = selected.ok_or(Failure::Voice)?;
            let synth: Option<Retained<AnyObject>> = msg_send![class!(AVSpeechSynthesizer), new];
            Ok(Self {
                _main: main,
                synth: synth.ok_or(Failure::Engine)?,
                voice,
                utterance: None,
                started: Instant::now(),
                reported_speaking: false,
                rate: (AVSpeechUtteranceDefaultSpeechRate * rate).clamp(0.1, 0.9),
            })
        }
    }
    fn speak(&mut self, text: Utterance) -> Result<(), Failure> {
        let speech = NSString::from_str(text.as_str());
        // SAFETY: The factory returns AVSpeechUtterance, voice is an
        // AVSpeechSynthesisVoice from the local system list, rate is a Float.
        unsafe {
            let sentence: Option<Retained<AnyObject>> =
                msg_send![class!(AVSpeechUtterance),speechUtteranceWithString:&*speech];
            let sentence = sentence.ok_or(Failure::Engine)?;
            let _: () = msg_send![&sentence,setVoice:&*self.voice];
            let _: () = msg_send![&sentence,setRate:self.rate];
            let _: () = msg_send![&self.synth,speakUtterance:&*sentence];
            self.utterance = Some(sentence);
            self.started = Instant::now();
            self.reported_speaking = msg_send![&self.synth, isSpeaking];
        }
        Ok(())
    }
    fn pause(&mut self, paused: bool) -> Result<(), Failure> {
        // SAFETY: AVSpeechBoundaryImmediate is NSInteger(0), both selectors
        // return a BOOL. Ignoring a failed pause could leave speech audible.
        let accepted: bool = unsafe {
            if paused {
                msg_send![&self.synth,pauseSpeakingAtBoundary:0isize]
            } else {
                msg_send![&self.synth, continueSpeaking]
            }
        };
        if accepted {
            Ok(())
        } else {
            Err(Failure::Interrupted)
        }
    }
    fn finished(&mut self) -> Result<bool, Failure> {
        // SAFETY: Both getters return BOOL on the retained synthesizer.
        let speaking: bool = unsafe { msg_send![&self.synth, isSpeaking] };
        let paused: bool = unsafe { msg_send![&self.synth, isPaused] };
        if speaking || paused {
            self.reported_speaking = true;
            return Ok(false);
        }
        if self.reported_speaking {
            self.utterance = None;
            return Ok(true);
        }
        if self.started.elapsed() > Duration::from_secs(8) {
            return Err(Failure::Engine);
        }
        Ok(false)
    }
}
impl Drop for Engine {
    fn drop(&mut self) {
        // SAFETY: MainThreadMarker is not Send. Stop before releasing the
        // retained utterance or synthesizer, including on account changes.
        unsafe {
            let _: bool = msg_send![&self.synth,stopSpeakingAtBoundary:0isize];
        }
    }
}
