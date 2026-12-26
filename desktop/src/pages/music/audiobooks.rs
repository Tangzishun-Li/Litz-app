//! Audiobooks point to existing desktop playlists. The resume map contains no titles or paths.
mod ui;
use super::*;
use library::List;

const BOOKS: &str = "books.audiobooks.v1";
const CHANGED: &str = "原来的集数有变化，无法确定是哪一集，请重新选集";
const NO_LIST: &str = "原歌单已不在本机，可以从书房移除这条记录";

#[derive(Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(default)]
struct Mark {
    track: String,
    sequence: String,
    index: usize,
    ms: u64,
    finished: bool,
}
#[derive(Default)]
pub(super) struct Rack {
    loaded: bool,
    invalid: bool,
    dirty: bool,
    saved: Option<Instant>,
    books: BTreeMap<String, Mark>,
    active: Option<Reading>,
    adding: bool,
    picking: Option<String>,
    remove: Option<String>,
    confirm: Option<Choice>,
    query: String,
    limit: usize,
    message: String,
}

struct Reading {
    list: String,
    order: String,
    slots: Vec<library::Slot>,
    previous: Queue,
    finished: bool,
}
#[derive(Clone)]
struct Choice {
    list: String,
    order: String,
    index: usize,
    ms: u64,
}
fn order(ids: &[String]) -> String {
    // The playlist is bounded by the existing queue limit, and never logged.
    library::hash(serde_json::to_vec(ids).unwrap_or_default())
}

impl Mark {
    fn resume(&self, list: &List) -> Result<(usize, u64), &'static str> {
        if list.songs.is_empty() {
            return Err("这张歌单还没有可听的集数");
        }
        if self.track.is_empty() || self.finished {
            return Ok((0, 0));
        }
        if list.songs.get(self.index) == Some(&self.track) && self.sequence == order(&list.songs) {
            return Ok((self.index, self.ms));
        }
        let mut found = list
            .songs
            .iter()
            .enumerate()
            .filter(|(_, id)| *id == &self.track);
        match (found.next(), found.next()) {
            (Some((i, _)), None) => Ok((i, self.ms)),
            _ => Err(CHANGED),
        }
    }
}
impl Rack {
    fn load(&mut self, store: &Store) {
        if self.loaded {
            return;
        }
        self.loaded = true;
        if let Some(books) = store.get::<BTreeMap<String, Mark>>(BOOKS) {
            self.books = books;
        } else if store.get::<serde_json::Value>(BOOKS).is_some() {
            self.invalid = true;
        }
    }
    fn persist(&mut self, cx: &mut Context<'_>, force: bool) {
        if self.dirty
            && !self.invalid
            && (force
                || self
                    .saved
                    .is_none_or(|t| t.elapsed() >= Duration::from_secs(3)))
        {
            match cx.store.put(BOOKS, &self.books) {
                Ok(()) => {
                    self.dirty = false;
                    self.saved = Some(Instant::now());
                }
                Err(e) => cx.notice = Some(e),
            }
        }
    }
    fn controls(&self, db: &Library, stream: bool) -> bool {
        !stream
            && self.active.as_ref().is_some_and(|r| {
                db.queue.mode == Mode::Ordered
                    && db.queue.slots == r.slots
                    && db.queue.active().is_some()
            })
    }
    fn record(&mut self, db: &Library, stream: bool) -> bool {
        if self.active.is_none() {
            return false;
        }
        if !self.controls(db, stream) {
            self.active = None;
            self.message = "播放队列已改变，已保留听书位置。可回到书房续听。".into();
            return true;
        }
        let Some(active) = self.active.as_mut() else {
            return false;
        };
        let Some(mark) = self.books.get_mut(&active.list) else {
            self.active = None;
            return true;
        };
        let Some(slot) = db.queue.active() else {
            return false;
        };
        if active.finished && (db.queue.ms > 0 || mark.index != db.queue.index) {
            active.finished = false;
        }
        let next = Mark {
            track: slot.track.clone(),
            sequence: active.order.clone(),
            index: db.queue.index,
            ms: db.queue.ms.min(library::MAX_MS),
            finished: active.finished,
        };
        let force =
            next.index != mark.index || next.finished != mark.finished || next.track != mark.track;
        if next != *mark {
            *mark = next;
            self.dirty = true;
        }
        force
    }
    fn choose(&self, db: &Library, id: &str, index: Option<usize>) -> Result<Choice, &'static str> {
        let mark = self.books.get(id).ok_or(NO_LIST)?;
        let list = db.playlists.get(id).ok_or(NO_LIST)?;
        let (i, ms) = match index {
            Some(i) => (i, 0),
            None => mark.resume(list)?,
        };
        if list.songs.len() > library::LIMIT || i >= list.songs.len() {
            return Err("歌单为空或集数超过队列上限");
        }
        Ok(Choice {
            list: id.into(),
            order: order(&list.songs),
            index: i,
            ms,
        })
    }
    fn install(
        &mut self,
        db: &mut Library,
        choice: Choice,
        account: Option<&str>,
    ) -> Result<(), &'static str> {
        let list = db.playlists.get(&choice.list).ok_or(NO_LIST)?;
        if !self.books.contains_key(&choice.list) || choice.order != order(&list.songs) {
            return Err(CHANGED);
        }
        if list
            .songs
            .iter()
            .any(|id| !db.tracks.get(id).is_some_and(|t| t.accessible(account)))
        {
            return Err("部分录音不可用，请先连接对应飞牛曲库或重新整理歌单");
        }
        let mut next = Queue::default();
        if !next.replace(list.songs.clone(), choice.index, choice.ms, &[]) {
            return Err("无法选择这一集，请重新选集");
        }
        let previous = if self.controls(db, false) {
            self.active.take().unwrap().previous
        } else {
            db.queue.clone()
        };
        self.active = Some(Reading {
            list: choice.list,
            order: choice.order,
            slots: next.slots.clone(),
            previous,
            finished: false,
        });
        db.queue = next;
        self.picking = None;
        self.confirm = None;
        self.adding = false;
        self.query.clear();
        self.limit = 0;
        self.message = "已切换到听书队列。编辑队列前可恢复之前的音乐。".into();
        self.record(db, false);
        Ok(())
    }
    fn take_previous(&mut self, db: &Library, stream: bool) -> Option<Queue> {
        self.record(db, stream);
        let mut previous = self.active.take()?.previous;
        previous.check(&db.tracks);
        Some(previous)
    }
}

impl Music {
    pub(super) fn audiobook_finished(&mut self) {
        if self.audio.controls(&self.db, self.online.is_some()) {
            if let Some(r) = &mut self.audio.active {
                r.finished = true;
            }
        }
    }
    pub(super) fn audiobook_tick(&mut self, cx: &mut Context<'_>) {
        if !cx.store.enabled("books") || !cx.store.enabled("music") {
            self.close_audiobooks(cx);
            return;
        }
        self.audio.load(cx.store);
        let force = self.audio.record(&self.db, self.online.is_some());
        self.audio.persist(cx, force || !self.running());
    }
    fn restore_music(&mut self) {
        if let Some(previous) = self.audio.take_previous(&self.db, self.online.is_some()) {
            self.cancel_player();
            self.db.queue = previous;
            self.undo = None;
            self.changed("queue");
            self.audio.message = "已恢复之前的队列和播放位置，点击播放可继续。".into();
        }
    }
    pub(crate) fn close_audiobooks(&mut self, cx: &mut Context<'_>) {
        if !self.audio.loaded && self.audio.active.is_none() {
            return;
        }
        self.restore_music();
        self.audio.persist(cx, true);
        self.audio = Rack::default();
    }
    fn listen_to(&mut self, choice: Choice, cx: &mut Context<'_>) {
        if cx.store.is_preview() || !cx.store.enabled("music") || !cx.store.enabled("books") {
            return;
        }
        self.audio.record(&self.db, self.online.is_some());
        let account = self.remote.profile.as_ref().map(Profile::scope);
        if let Err(e) = self.audio.install(&mut self.db, choice, account) {
            self.audio.message = e.into();
            return;
        }
        self.undo = None;
        self.start();
        self.changed("queue");
        self.audio.persist(cx, true);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    pub(super) fn sample() -> Music {
        let mut m = Music::default();
        m.loaded = true;
        m.audio.loaded = true;
        for (id, title, names) in [
            (
                "field",
                "林间观察手记",
                ["树冠上的微光", "溪边的昆虫", "等一阵晚风"],
            ),
            ("city", "散步的城市", ["老车站", "穿过早市", "街角的钟声"]),
        ] {
            let mut list = List {
                title: title.into(),
                ..List::default()
            };
            for title in names {
                let t = library::fixture(title);
                list.songs.push(t.id.clone());
                m.db.upsert(t);
            }
            m.audio.books.insert(id.into(), Mark::default());
            m.db.playlists.insert(id.into(), list);
        }
        let prior = library::fixture("合成队列");
        m.db.queue.replace(vec![prior.id.clone()], 0, 1700, &[]);
        m.db.upsert(prior);
        m
    }

    #[test]
    fn unique_episode_follows_reorder_but_ambiguous_or_missing_episodes_need_choice() {
        let mut m = sample();
        let ask = m.audio.choose(&m.db, "field", Some(1)).unwrap();
        m.audio.install(&mut m.db, ask, None).unwrap();
        m.db.queue.ms = 14200;
        m.audio.record(&m.db, false);
        let list = m.db.playlists.get_mut("field").unwrap();
        let mark = &m.audio.books["field"];
        assert_eq!(mark.resume(list), Ok((1, 14200)));
        list.songs.swap(0, 1);
        assert_eq!(mark.resume(list), Ok((0, 14200)));
        list.songs.push(list.songs[0].clone());
        assert_eq!(mark.resume(list), Err(CHANGED));
        list.songs.retain(|id| id != &mark.track);
        assert_eq!(mark.resume(list), Err(CHANGED));
    }
    #[test]
    fn edited_queue_stops_recording_and_cannot_be_undone_over_new_music() {
        let mut m = sample();
        let ask = m.audio.choose(&m.db, "field", None).unwrap();
        m.audio.install(&mut m.db, ask, None).unwrap();
        m.db.queue.ms = 18888;
        m.audio.record(&m.db, false);
        m.db.queue.shift(2, 0);
        m.db.queue.ms = 88899;
        assert!(m.audio.take_previous(&m.db, false).is_none());
        assert_eq!(m.audio.books["field"].ms, 18888);
        assert_eq!(m.db.queue.ms, 88899);
        assert!(m.audio.active.is_none());
    }
    #[test]
    fn switching_books_preserves_both_cursors_and_restores_initial_queue() {
        let mut m = sample();
        let first = m.db.queue.slots[0].uid.clone();
        for (id, ms) in [("field", 7634), ("city", 76288)] {
            let ask = m.audio.choose(&m.db, id, None).unwrap();
            m.audio.install(&mut m.db, ask, None).unwrap();
            assert!(m.db.queue.advance(false, true));
            m.db.queue.ms = ms;
            m.audio.record(&m.db, false);
        }
        m.restore_music();
        assert_eq!(m.db.queue.active().unwrap().uid, first);
        assert_eq!(m.db.queue.ms, 1700);
        assert_eq!(m.audio.books["field"].ms, 7634);
        assert_eq!(m.audio.books["city"].ms, 76288);
        assert!(m.player.is_none());
    }
    #[test]
    fn preserve_previous_queue_on_stale_confirmation_and_stop_on_disable() {
        let mut m = sample();
        let old = m.audio.choose(&m.db, "field", Some(2)).unwrap();
        m.db.playlists.get_mut("field").unwrap().songs.swap(0, 1);
        assert_eq!(m.audio.install(&mut m.db, old, None), Err(CHANGED));
        assert_eq!(m.db.queue.ms, 1700);
        let ask = m.audio.choose(&m.db, "field", Some(2)).unwrap();
        m.audio.install(&mut m.db, ask, None).unwrap();
        m.audiobook_finished();
        m.audio.record(&m.db, false);
        assert!(m.audio.books["field"].finished);
        let mut store = Store::memory();
        store.put("shell.disabled.v1", &vec!["books"]).unwrap();
        let mut cx = Context {
            store: &mut store,
            notice: None,
            query: "",
            navigate: None,
        };
        m.audiobook_tick(&mut cx);
        assert!(m.audio.active.is_none() && !m.audio.loaded);
        assert_eq!(m.db.queue.ms, 1700);
        assert_eq!(m.db.playlists.len(), 2);
        let mut reopened = Rack::default();
        reopened.load(cx.store);
        assert!(reopened.books["field"].finished);
        assert_eq!(
            reopened.books["field"].resume(&m.db.playlists["field"]),
            Ok((0, 0))
        );
    }
}
