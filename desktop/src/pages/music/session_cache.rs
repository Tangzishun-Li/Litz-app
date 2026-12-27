//! Short-lived navigation history. Do not persist a service response or an
//! audio stream. Only already-validated, in-memory page models can go here.
use super::Music;
use std::{
    collections::VecDeque,
    time::{Duration, Instant},
};

const LIFETIME: Duration = Duration::from_secs(120);
const MAX_PAGES: usize = 6;
const MAX_ROWS: usize = 6_000;

struct Page<K, V> {
    key: K,
    value: V,
    rows: usize,
    loaded: Instant,
}

/// One small LRU per service. Opening a page never extends its validity.
pub(super) struct History<K, V>(VecDeque<Page<K, V>>);

impl<K, V> Default for History<K, V> {
    fn default() -> Self {
        Self(VecDeque::new())
    }
}

impl<K: Eq, V> History<K, V> {
    pub(super) fn clear(&mut self) {
        self.0.clear();
    }

    pub(super) fn expire(&mut self, now: Instant) {
        self.0
            .retain(|p| now.saturating_duration_since(p.loaded) < LIFETIME);
    }

    pub(super) fn remember(&mut self, key: K, value: V, rows: usize, loaded: Instant) {
        self.0.retain(|p| p.key != key);
        if rows > MAX_ROWS || loaded.elapsed() >= LIFETIME {
            return;
        }
        self.0.push_front(Page {
            key,
            value,
            rows,
            loaded,
        });
        while self.0.len() > MAX_PAGES || self.0.iter().map(|p| p.rows).sum::<usize>() > MAX_ROWS {
            self.0.pop_back();
        }
    }

    pub(super) fn take(&mut self, key: &K, now: Instant) -> Option<(V, Instant)> {
        self.expire(now);
        let index = self.0.iter().position(|p| &p.key == key)?;
        let page = self.0.remove(index)?;
        Some((page.value, page.loaded))
    }

    fn len(&self) -> usize {
        self.0.len()
    }
}

impl Music {
    pub(super) fn session_cache_summary(&self) -> String {
        format!(
            "当前会话 · 网易云歌单 {} 张 · 飞牛目录 {} 页\n清除临时页面与封面，不影响播放和已保存的离线副本",
            self.cloud.history.len(),
            self.remote.pages.len()
        )
    }

    pub(super) fn discard_navigation_cache(&mut self) {
        self.cloud.clear_history();
        self.remote.pages.clear();
        self.remote.page_loaded = None;
        self.remote.remember_load = false;
        self.art = Default::default();
    }

    pub(super) fn clear_session_cache(&mut self) {
        self.cloud.cancel_open();
        self.discard_navigation_cache();
        self.tell("已清除本次音乐缓存");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn evicts_oldest_and_limits_rows_even_on_replacement() {
        let mut history = History::default();
        let now = Instant::now();
        for i in 0..=MAX_PAGES {
            history.remember(i, i, 1, now);
        }
        assert!(history.take(&0, now).is_none());
        assert_eq!(history.len(), MAX_PAGES);
        history.remember(1, 7, MAX_ROWS, now);
        assert_eq!(history.len(), 1);
        history.remember(1, 8, MAX_ROWS + 1, now);
        assert!(history.take(&1, now).is_none());
    }

    #[test]
    fn nas_revisit_needs_no_worker_reindex_or_network() {
        use super::super::nas;

        let mut app = Music::default();
        let mut profile = nas::Profile::default();
        profile.account = "a".repeat(32);
        app.db.nas_account = Some(profile.account.clone());
        app.remote.profile = Some(profile);
        let query = nas::Query {
            section: nas::Section::Playlists,
            index: 2,
        };
        let loaded = Instant::now();
        app.remote.pages.remember(
            ("a".repeat(32), query.clone()),
            nas::Page {
                more: true,
                ..Default::default()
            },
            0,
            loaded,
        );
        // A different account, section or page number must miss.
        for (account, q) in [
            ("b".repeat(32), query.clone()),
            (
                "a".repeat(32),
                nas::Query {
                    section: nas::Section::Albums,
                    index: 2,
                },
            ),
            (
                "a".repeat(32),
                nas::Query {
                    section: nas::Section::Playlists,
                    index: 1,
                },
            ),
        ] {
            assert!(app.remote.pages.take(&(account, q), loaded).is_none());
        }
        app.browse(query);
        assert!(app.remote.load.is_none());
        assert!(app.remote.page.as_ref().unwrap().more);
        assert_eq!(app.remote.page_loaded, Some(loaded));
        assert!(!app.dirty);
        app.clear_session_cache();
        assert!(app.remote.page_loaded.is_none());
        assert!(!app.remote.remember_load);
        assert!(app.remote.page.is_some());
        assert_eq!(app.remote.pages.len(), 0);
    }

    #[test]
    fn returning_to_a_page_cannot_keep_it_alive_forever() {
        let mut history = History::default();
        let now = Instant::now();
        history.remember(1, 2, 1, now);
        let (value, loaded) = history.take(&1, now + LIFETIME / 2).unwrap();
        history.remember(1, value, 1, loaded);
        assert!(history.take(&1, now + LIFETIME).is_none());
    }
}
