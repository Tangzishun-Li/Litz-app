//! Optional local foreground time, kept separate from player and book progress.
use super::{pages::Page, paint, prefs::live};
use crate::shared::Store;
use chrono::{Days, Local, NaiveDate};
use egui::{vec2, Context, Ui};
use std::{
    collections::BTreeMap,
    time::{Duration, Instant},
};

const KEY: &str = "shell.focus.v1";
const PAGES: [Page; 3] = [Page::Books, Page::Feeds, Page::Music];

#[derive(Default)]
pub(super) struct Activity {
    days: BTreeMap<NaiveDate, [u64; 3]>,
    prev: Option<(Instant, usize)>,
    interaction: Option<Instant>,
    changed: u64,
    week: bool,
}
impl Activity {
    pub fn load(store: &Store) -> Self {
        Self {
            days: store.get(KEY).unwrap_or_default(),
            ..Self::default()
        }
    }
    pub fn update(&mut self, ctx: &Context, page: Page) {
        let now = Instant::now();
        if ctx.input(|i| !i.events.is_empty() || i.raw_scroll_delta != egui::Vec2::ZERO) {
            self.interaction = Some(now);
        }
        let Some(i) = PAGES.iter().position(|&p| p == page) else {
            self.pause();
            return;
        };
        if !ctx.input(|i| i.focused)
            || self
                .interaction
                .is_none_or(|time| time.elapsed() > Duration::from_secs(90))
        {
            self.pause();
            return;
        }
        if let Some((time, before)) = self.prev {
            let ms = now.saturating_duration_since(time).as_millis() as u64;
            if i == before && ms <= 12000 {
                self.add(Local::now().date_naive(), i, ms);
            }
        }
        self.prev = Some((now, i));
        ctx.request_repaint_after(Duration::from_secs(6));
    }
    pub fn pause(&mut self) {
        self.prev = None;
    }
    pub(super) fn add(&mut self, date: NaiveDate, idx: usize, ms: u64) {
        let row = self.days.entry(date).or_default();
        row[idx] = row[idx].saturating_add(ms);
        while self.days.len() > 366 {
            self.days.pop_first();
        }
        self.changed = self.changed.saturating_add(ms);
    }
    pub fn clear(&mut self, store: &mut Store) {
        *self = Self::default();
        store.remove(KEY);
    }
    pub fn needs_save(&self) -> bool {
        self.changed >= 30_000 || self.prev.is_none() && self.changed > 0
    }
    pub fn save(&mut self, store: &mut Store) -> Result<(), String> {
        if self.changed > 0 {
            store.put(KEY, &self.days)?;
            self.changed = 0;
        }
        Ok(())
    }
    pub fn chart(&mut self, ui: &mut Ui, store: &Store) {
        let end = Local::now().date_naive();
        let start = end - Days::new(if self.week { 6 } else { 0 });
        let mut times = [0u64; 3];
        for (_, entries) in self.days.range(start..=end) {
            for i in 0..3 {
                if live(store, PAGES[i]) {
                    times[i] = times[i].saturating_add(entries[i]);
                }
            }
        }
        let total = times.iter().copied().fold(0u64, u64::saturating_add);
        egui::Frame::new()
            .fill(ui.visuals().window_fill)
            .corner_radius(16)
            .inner_margin(16)
            .show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                ui.horizontal_wrapped(|ui| {
                    ui.strong("前台使用时长");
                    ui.selectable_value(&mut self.week, false, "今天");
                    ui.selectable_value(&mut self.week, true, "近七天");
                });
                let (bar, _) =
                    ui.allocate_exact_size(vec2(ui.available_width(), 8.), egui::Sense::hover());
                ui.painter()
                    .rect_filled(bar, 4, ui.visuals().faint_bg_color);
                let mut left = bar.min;
                let colors = [
                    paint::SEA,
                    egui::Color32::from_rgb(79, 128, 189),
                    egui::Color32::from_rgb(215, 124, 84),
                ];
                ui.horizontal_wrapped(|ui| {
                    for (i, page) in PAGES.iter().copied().enumerate() {
                        if !live(store, page) {
                            continue;
                        }
                        let w = bar.width() * (times[i] as f32 / total.max(1) as f32);
                        if w > 0. {
                            ui.painter().rect_filled(
                                egui::Rect::from_min_size(left, vec2(w, 8.)),
                                3,
                                colors[i],
                            );
                        }
                        left.x += w;
                        let seconds = times[i] / 1000;
                        ui.colored_label(
                            colors[i],
                            format!("{}  {}分{}秒", page.title(), seconds / 60, seconds % 60),
                        );
                    }
                });
            });
    }
}
