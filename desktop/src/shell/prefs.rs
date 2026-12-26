use super::pages::{Page, DEFAULT_DOCK};
use crate::shared::Store;
use serde::{Deserialize, Serialize};
use Page::*;

pub(super) const DISABLED: &str = "shell.disabled.v1";
pub(super) const DESK: &str = "shell.layout.v1";
#[derive(Serialize, Deserialize, PartialEq, Clone, Copy, Default)]
pub(super) enum Theme {
    #[default]
    Auto,
    Light,
    Dark,
}

#[derive(Serialize, Deserialize, Clone, PartialEq)]
#[serde(default)]
pub(super) struct Prefs {
    pub dock: [Page; 3],
    pub cards: Vec<Page>,
    pub floating: Vec<Page>,
    pub ledger_card: u8,
    pub start: Page,
    pub recent: Vec<Page>,
    pub theme: Theme,
    pub icon: super::icons::Choice,
    pub compact: bool,
    pub native_title: bool,
    pub roomy_title: bool,
    pub search_icon: bool,
    pub zoom: u16,
    pub show_recent: bool,
    pub focus_time: bool,
}
impl Default for Prefs {
    fn default() -> Self {
        Self {
            dock: DEFAULT_DOCK,
            cards: vec![Books, Music, Feeds, Interests, Devices, Ai],
            floating: Vec::new(),
            ledger_card: 0,
            start: Home,
            recent: Vec::new(),
            theme: Theme::Auto,
            icon: super::icons::Choice::Paws,
            compact: false,
            native_title: false,
            roomy_title: false,
            search_icon: false,
            zoom: 100,
            show_recent: true,
            focus_time: false,
        }
    }
}

impl Prefs {
    pub fn load(store: &Store) -> Self {
        let mut prefs = store.get::<Self>(DESK).unwrap_or_default();
        if prefs
            .dock
            .iter()
            .enumerate()
            .any(|(idx, item)| matches!(item, Home | Settings) || prefs.dock[..idx].contains(item))
        {
            prefs.dock = DEFAULT_DOCK;
        }
        for items in [&mut prefs.cards, &mut prefs.floating, &mut prefs.recent] {
            let mut seen = Vec::new();
            items.retain(|p| {
                let keep = p.is_module() && !seen.contains(p);
                seen.push(*p);
                keep
            });
        }
        if prefs.ledger_card > 3 || !store.enabled("ledger") {
            prefs.ledger_card = 0;
        }
        prefs.floating.truncate(4);
        prefs.recent.truncate(8);
        prefs.zoom = prefs.zoom.clamp(85, 140);
        prefs
    }

    pub fn pin(&mut self, index: usize, choice: Page) {
        if index >= 3 || matches!(choice, Home | Settings) {
            return;
        }
        match self.dock.iter().position(|p| *p == choice) {
            Some(other) => self.dock.swap(index, other),
            None => self.dock[index] = choice,
        }
    }

    pub fn visit(&mut self, page: Page) {
        if !self.show_recent || !page.is_module() || page == Ledger {
            return;
        }
        self.recent.retain(|prev| *prev != page);
        self.recent.insert(0, page);
        self.recent.truncate(8);
    }

    pub fn apply(&self, ctx: &egui::Context) {
        ctx.set_theme(match self.theme {
            Theme::Auto => egui::ThemePreference::System,
            Theme::Light => egui::ThemePreference::Light,
            Theme::Dark => egui::ThemePreference::Dark,
        });
        ctx.set_zoom_factor(self.zoom as f32 / 100.);
    }
}

pub(super) fn toggle(list: &mut Vec<Page>, p: Page) {
    if list.contains(&p) {
        list.retain(|v| *v != p);
    } else {
        list.push(p);
    }
}

pub(super) fn live(store: &Store, p: Page) -> bool {
    !p.is_module() || store.enabled(p.id())
}

pub(super) fn set_enabled(store: &mut Store, p: Page, active: bool) -> Result<(), String> {
    if !p.is_module() {
        return Ok(());
    }
    let mut disabled = store
        .get::<Vec<String>>(DISABLED)
        .unwrap_or_else(|| vec![Ledger.id().into()]);
    disabled.retain(|id| id != p.id());
    if !active {
        disabled.push(p.id().into());
    }
    store.put(DISABLED, &disabled)
}
