//! Page-owned, in-process speech. Nothing is passed to a shell, clipboard,
//! file, HTTP client, or log. Only a short plain-text utterance is queued.
use std::time::Duration;
use zeroize::Zeroizing;

#[cfg(target_os = "windows")]
#[path = "speech/windows.rs"]
mod platform;
#[cfg(target_os = "macos")]
#[path = "speech/apple.rs"]
mod platform;
#[cfg(not(any(target_os = "windows", target_os = "macos")))]
mod platform {
    use super::*;
    pub(super) struct Engine;
    impl Output for Engine {
        fn create(_: Language, _: f32) -> Result<Self, Failure> {
            Err(Failure::Voice)
        }
        fn speak(&mut self, _: Utterance) -> Result<(), Failure> {
            Err(Failure::Voice)
        }
        fn pause(&mut self, _: bool) -> Result<(), Failure> {
            Err(Failure::Voice)
        }
        fn finished(&mut self) -> Result<bool, Failure> {
            Err(Failure::Voice)
        }
    }
}

type Utterance = Zeroizing<String>;
const MAX_CHARS: usize = 212;

#[derive(Clone, Copy, PartialEq, Default)]
enum Language {
    #[default]
    Auto,
    Mandarin,
    Cantonese,
    English,
    Japanese,
    Korean,
}
impl Language {
    fn infer(self, lines: &[String], start: usize) -> Self {
        if self != Self::Auto {
            return self;
        }
        let mut han = false;
        for ch in lines.iter().skip(start).flat_map(|s| s.chars()).take(780) {
            match ch {
                '\u{3040}'..='\u{30ff}' => return Self::Japanese,
                '\u{ac00}'..='\u{d7af}' => return Self::Korean,
                '\u{3400}'..='\u{9fff}' => han = true,
                _ => {}
            }
        }
        if han {
            Self::Mandarin
        } else {
            Self::English
        }
    }
    fn label(self) -> &'static str {
        match self {
            Self::Auto => "自动",
            Self::Mandarin => "普通话",
            Self::Cantonese => "粤语",
            Self::English => "英语",
            Self::Japanese => "日语",
            Self::Korean => "韩语",
        }
    }
    /// Prefer the configured language variant, never silently fall back to
    /// another language or a third-party service.
    fn rank(self, language: &str) -> u8 {
        let variant = language.to_ascii_lowercase().replace('_', "-");
        let v = variant.as_str();
        match self {
            Self::Mandarin if matches!(v, "zh-cn" | "zh-hans" | "zh-hans-cn") => 3,
            Self::Mandarin if matches!(v, "zh-tw" | "zh-hant" | "zh-hant-tw" | "zh") => 2,
            Self::Cantonese if matches!(v, "zh-hk" | "zh-hant-hk") || v.starts_with("yue") => 3,
            Self::English if v == "en-us" => 3,
            Self::English if v.starts_with("en-") => 2,
            Self::Japanese if v.starts_with("ja-") => 3,
            Self::Korean if v.starts_with("ko-") => 3,
            _ => 0,
        }
    }
}

#[derive(Debug, Clone, Copy)]
enum Failure {
    Voice,
    Audio,
    Engine,
    Interrupted,
}
impl Failure {
    fn message(self) -> &'static str {
        match self {
            Self::Voice => "找不到该语言的本机系统语音，请在系统中安装语音包或切换语言。",
            Self::Audio => "音频输出不可用，请检查本机扬声器或耳机。",
            Self::Engine => "本机语音服务不可用，朗读已停止。",
            Self::Interrupted => "朗读已中断，请重新开始。",
        }
    }
}

trait Output: Sized {
    fn create(language: Language, rate: f32) -> Result<Self, Failure>;
    fn speak(&mut self, text: Utterance) -> Result<(), Failure>;
    fn pause(&mut self, paused: bool) -> Result<(), Failure>;
    fn finished(&mut self) -> Result<bool, Failure>;
}

struct Cursor {
    next_line: usize,
    byte: usize,
}

impl Cursor {
    fn next(&mut self, lines: &[String]) -> Option<(usize, Utterance)> {
        while let Some(line) = lines.get(self.next_line) {
            let n = self.next_line;
            let rest = line.get(self.byte..)?;
            if rest.is_empty() {
                self.next_line += 1;
                self.byte = 0;
                continue;
            }
            let mut end = 0;
            let mut stop = 0;
            for (pos, ch) in rest.char_indices().take(MAX_CHARS) {
                end = pos + ch.len_utf8();
                if matches!(ch, '。' | '！' | '？' | '；' | '.' | '!' | '?' | ';' | '\n') {
                    stop = end;
                }
            }
            if end < rest.len() && stop > 0 {
                end = stop;
            }
            self.byte += end;
            if self.byte >= line.len() {
                self.next_line += 1;
                self.byte = 0;
            }
            let mut text = Zeroizing::new(String::new());
            for c in rest[..end].chars() {
                // Avoid bracketed speech commands on older macOS engines.
                text.push(match c {
                    '[' => '［',
                    ']' => '］',
                    c if c.is_control() => ' ',
                    c => c,
                });
            }
            if !text.trim().is_empty() {
                return Some((n, text));
            }
        }
        None
    }
}

struct Reading<E: Output> {
    engine: E,
    cursor: Cursor,
    line: usize,
    paused: bool,
}

impl<E: Output> Reading<E> {
    fn start(
        lines: &[String],
        start: usize,
        language: Language,
        rate: f32,
    ) -> Result<Option<Self>, Failure> {
        let mut cursor = Cursor {
            next_line: start,
            byte: 0,
        };
        let Some((line, text)) = cursor.next(lines) else {
            return Ok(None);
        };
        let mut engine = E::create(language.infer(lines, start), rate)?;
        engine.speak(text)?;
        Ok(Some(Self {
            engine,
            cursor,
            line,
            paused: false,
        }))
    }
    fn pause(&mut self) -> Result<(), Failure> {
        self.engine.pause(!self.paused)?;
        self.paused = !self.paused;
        Ok(())
    }
    fn step(&mut self, lines: &[String]) -> Result<bool, Failure> {
        if self.paused || !self.engine.finished()? {
            return Ok(true);
        }
        let Some((line, text)) = self.cursor.next(lines) else {
            return Ok(false);
        };
        self.line = line;
        self.engine.speak(text)?;
        Ok(true)
    }
}

pub(crate) struct Speech {
    active: Option<Reading<platform::Engine>>,
    rate: f32,
    language: Language,
    message: Option<&'static str>,
    shown: Option<usize>,
}
impl Default for Speech {
    fn default() -> Self {
        Self {
            active: None,
            rate: 1.,
            language: Language::Auto,
            message: None,
            shown: None,
        }
    }
}

impl Speech {
    pub fn stop(&mut self) {
        self.active = None;
        self.shown = None;
        self.message = None;
    }
    fn fail(&mut self, error: Failure) {
        self.stop();
        self.message = Some(error.message());
    }
    pub fn paragraph(&self) -> Option<usize> {
        self.active.as_ref().map(|r| r.line)
    }
    pub fn jump(&mut self) -> Option<usize> {
        let line = self.paragraph()?;
        if self.shown == Some(line) {
            return None;
        }
        self.shown = Some(line);
        Some(line)
    }
    fn advance(&mut self, ui: &egui::Ui, lines: &[String]) {
        if let Some(reading) = self.active.as_mut() {
            match reading.step(lines) {
                Ok(true) => {
                    if !reading.paused {
                        ui.ctx().request_repaint_after(Duration::from_millis(65));
                    }
                }
                Ok(false) => {
                    self.stop();
                    self.message = Some("朗读完毕");
                }
                Err(e) => self.fail(e),
            }
        }
    }
    /// The surrounding page lays this out in a horizontal or wrapped toolbar.
    pub fn toolbar(&mut self, ui: &mut egui::Ui, lines: &[String], visible: usize, preview: bool) {
        self.advance(ui, lines);
        if let Some(reading) = self.active.as_mut() {
            let pause = if reading.paused {
                "继续朗读"
            } else {
                "暂停朗读"
            };
            if ui.button(pause).clicked() {
                if let Err(e) = reading.pause() {
                    self.fail(e);
                }
                ui.ctx().request_repaint();
            }
            if ui.button("停止").on_hover_text("停止朗读").clicked() {
                self.stop();
            }
        } else {
            let allow = !preview && !lines.is_empty();
            let hint = if preview {
                "预览中不启动语音"
            } else if lines.is_empty() {
                "当前没有可朗读的文字"
            } else {
                "从当前可见段落朗读至本章或本文结束"
            };
            if ui
                .add_enabled(allow, egui::Button::new("朗读"))
                .on_hover_text(hint)
                .clicked()
            {
                let start = visible.min(lines.len().saturating_sub(1));
                self.stop();
                match Reading::start(lines, start, self.language, self.rate) {
                    Ok(Some(r)) => {
                        self.active = Some(r);
                        ui.ctx().request_repaint();
                    }
                    Ok(None) => self.message = Some("当前没有可朗读的文字"),
                    Err(e) => self.fail(e),
                }
            }
            ui.menu_button("⌄", |ui| {
                ui.strong("本机语音");
                ui.add(
                    egui::Slider::new(&mut self.rate, 0.6..=1.6)
                        .step_by(0.1)
                        .text("语速"),
                );
                ui.horizontal_wrapped(|ui| {
                    for mode in [
                        Language::Auto,
                        Language::Mandarin,
                        Language::Cantonese,
                        Language::English,
                        Language::Japanese,
                        Language::Korean,
                    ] {
                        ui.selectable_value(&mut self.language, mode, mode.label());
                    }
                });
                ui.weak("使用本机已安装的系统语音，缺少对应语音包时会提示。");
            })
            .response
            .on_hover_text("朗读语言与语速");
        }
    }
    pub fn feedback(&mut self, ui: &mut egui::Ui) {
        if let Some(text) = self.message {
            ui.horizontal_wrapped(|ui| {
                ui.weak(text);
                if ui.small_button("收起").clicked() {
                    self.message = None;
                }
            });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[derive(Default)]
    struct Fake {
        utterances: usize,
        paused: bool,
    }
    impl Output for Fake {
        fn create(_: Language, _: f32) -> Result<Self, Failure> {
            Ok(Self::default())
        }
        fn speak(&mut self, text: Utterance) -> Result<(), Failure> {
            assert!(!self.paused && text.chars().count() <= MAX_CHARS);
            self.utterances += 1;
            Ok(())
        }
        fn pause(&mut self, p: bool) -> Result<(), Failure> {
            self.paused = p;
            Ok(())
        }
        fn finished(&mut self) -> Result<bool, Failure> {
            Ok(true)
        }
    }
    #[test]
    fn reads_visible_line_first_pauses_without_advancing_and_stops_at_end() {
        let lines = ["跳过".into(), "第二段".into(), "\n".into(), "第四段".into()];
        let mut r = Reading::<Fake>::start(&lines, 1, Language::Auto, 1.)
            .unwrap()
            .unwrap();
        assert_eq!(r.line, 1);
        r.pause().unwrap();
        assert!(r.step(&lines).unwrap());
        assert_eq!(r.line, 1);
        assert_eq!(r.engine.utterances, 1);
        r.pause().unwrap();
        assert!(r.step(&lines).unwrap());
        assert_eq!(r.line, 3);
        assert!(!r.step(&lines).unwrap());
        assert_eq!(r.engine.utterances, 2);
        assert!(Reading::<Fake>::start(&[], 0, Language::Auto, 1.)
            .unwrap()
            .is_none());
    }
    #[test]
    fn long_text_is_bounded_and_does_not_accept_speech_commands() {
        let data = format!("{}。{}", "海🌤".repeat(600), "[[rate 0]]");
        let lines = [data.clone()];
        let mut cursor = Cursor {
            next_line: 0,
            byte: 0,
        };
        let mut seen = String::new();
        while let Some((n, text)) = cursor.next(&lines) {
            assert_eq!(n, 0);
            assert!(text.chars().count() <= MAX_CHARS);
            seen.push_str(&text);
        }
        assert_eq!(seen, data.replace('[', "［").replace(']', "］"));
        assert!(Language::Auto.infer(&lines, 0).rank("zh-CN") > 0);
        assert_eq!(Language::Mandarin.rank("en-US"), 0);
        assert_eq!(Language::Mandarin.rank("zh-HK"), 0);
        assert!(Language::Cantonese.rank("zh-HK") > 0);
    }
}
