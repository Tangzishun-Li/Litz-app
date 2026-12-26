//! Small visible rows and the larger record sleeve have separate cache keys.
//! Missing artwork is also cached so scrolling never repeatedly requests it.
use super::{
    files,
    library::{Source, Stats, Track},
    lyrics::Line,
    nas::{Group, Profile},
    work::{Job, Outcome, Stop},
};
use egui::{ColorImage, TextureHandle};
use std::collections::VecDeque;

#[derive(Default)]
pub(super) struct Art {
    cache: VecDeque<(String, Option<TextureHandle>)>,
    jobs: Vec<(String, Option<Job<Option<ColorImage>>>)>,
}

impl Art {
    pub fn busy(&self) -> bool {
        !self.jobs.is_empty()
    }
    fn lookup(
        &mut self,
        key: String,
        load: impl FnOnce() -> Job<Option<ColorImage>>,
    ) -> Option<TextureHandle> {
        if let Some(i) = self.cache.iter().position(|(k, _)| k == &key) {
            let entry = self.cache.remove(i)?;
            let answer = entry.1.clone();
            self.cache.push_front(entry);
            return answer;
        }
        if self.jobs.len() < 3 && !self.jobs.iter().any(|(k, _)| k == &key) {
            self.jobs.push((key, Some(load())));
        }
        None
    }

    pub fn track(
        &mut self,
        t: &Track,
        stats: Option<&Stats>,
        profile: Option<&Profile>,
        large: bool,
    ) -> Option<TextureHandle> {
        if !t.accessible(profile.map(Profile::scope))
            && stats.is_none_or(|s| s.picture_file.is_none())
        {
            return None;
        }
        let edge = if large { 640 } else { 136 };
        self.lookup(format!("{edge}-{}", t.id), || {
            let t = t.clone();
            let stats = stats.cloned().unwrap_or_default();
            let current = if large {
                super::delivery::Proof::for_cover(&t.id)
            } else {
                None
            };
            let profile = if matches!(t.source, Source::Nas { .. }) {
                profile.cloned()
            } else {
                None
            };
            Job::run(move |stop| {
                let image = files::chosen_picture(&stats, edge).or_else(|| match &t.source {
                    Source::Online => None,
                    Source::Local(path) => files::art(path, edge),
                    Source::Nas { .. } => {
                        let (image, route) = profile?.art(&t, edge, &stop).ok()?;
                        stop.check().ok()?;
                        if let Some(owner) = current.and_then(|proof| proof.upgrade()) {
                            owner.record(super::delivery::Kind::Cover, route);
                        }
                        Some(image)
                    }
                });
                Ok(image)
            })
        })
    }

    pub fn group(&mut self, g: &Group, p: &Profile) -> Option<TextureHandle> {
        if g.art.is_empty() {
            return None;
        }
        self.lookup(format!("album-{}", g.art), || {
            let cover = g.art.clone();
            let profile = p.clone();
            Job::run(move |stop| Ok(profile.image(&cover, 136, &stop).ok()))
        })
    }

    pub fn poll(&mut self, ctx: &egui::Context) -> bool {
        let mut redraw = !self.jobs.is_empty();
        self.jobs.retain_mut(|(key, job)| {
            if let Some(result) = Job::poll(job) {
                let tex = result.ok().flatten().map(|image| {
                    ctx.load_texture("music-art", image, egui::TextureOptions::LINEAR)
                });
                self.cache.push_front((key.clone(), tex));
                self.cache.truncate(68);
                // Keep at most five large images on the GPU.
                let mut large = 0;
                self.cache.retain(|(k, v)| {
                    if k.starts_with("640-") && v.is_some() {
                        large += 1;
                        large <= 5
                    } else {
                        true
                    }
                });
                redraw = true;
                false
            } else {
                true
            }
        });
        redraw
    }
}

#[derive(Default)]
pub(super) struct Words {
    pub lines: Vec<Line>,
    pub error: Option<&'static str>,
    job: Option<Job<Vec<Line>>>,
    id: String,
}
impl Words {
    pub fn online(&mut self, id: &str, request: super::online::Request) {
        if self.id == id {
            return;
        }
        self.id = id.to_string();
        self.lines.clear();
        self.error = None;
        self.job = Some(Job::run(move |stop| request.words(&stop)));
    }
    pub fn busy(&self) -> bool {
        self.job.is_some()
    }
    pub fn load(&mut self, t: &Track, stats: Option<&Stats>, p: Option<&Profile>) {
        if self.id == t.id {
            return;
        }
        self.lines.clear();
        self.error = None;
        self.id = t.id.clone();
        let t = t.clone();
        let stats = stats.cloned().unwrap_or_default();
        let p = if matches!(t.source, Source::Nas { .. }) {
            p.cloned()
        } else {
            None
        };
        self.job = Some(Job::run(move |stop: Stop| -> Outcome<_> {
            if let Some(lines) = files::chosen_lyrics(&stats) {
                return Ok(lines);
            }
            match &t.source {
                Source::Online => Ok(vec![]),
                Source::Local(path) => Ok(files::words(path)),
                Source::Nas { .. } => p.ok_or("请先验证飞牛连接")?.lyrics(&t, &stop),
            }
        }));
    }
    pub fn status(&self) -> &'static str {
        if self.job.is_some() {
            "正在读取歌词…"
        } else {
            self.error.unwrap_or("没有找到歌词，可选择本地 LRC 或 TXT")
        }
    }
    pub fn poll(&mut self) -> bool {
        if let Some(value) = Job::poll(&mut self.job) {
            match value {
                Ok(lines) => self.lines = lines,
                Err(e) => self.error = Some(e),
            }
            true
        } else {
            self.job.is_some()
        }
    }
}
