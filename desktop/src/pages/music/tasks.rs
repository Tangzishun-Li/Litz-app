//! File pickers, scanning and account verification are cancellable from
//! the shell's point of view. Only tick commits completed results.
use super::*;
use std::{
    fs::File,
    io::Read,
    path::PathBuf,
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    },
};

pub(super) enum Pick {
    Files,
    Folder,
    Playlist,
    Cover(String),
    Words(String),
}
enum ResultOfPick {
    Local(files::Import),
    Playlist(Snapshot),
    Cover(String, PathBuf),
    Words(String, PathBuf),
}
#[derive(Default)]
pub(super) struct ImportTasks {
    pick: Option<Job<ResultOfPick>>,
    progress: Arc<AtomicUsize>,
}
impl ImportTasks {
    pub fn busy(&self) -> bool {
        self.pick.is_some()
    }
    pub fn count(&self) -> usize {
        self.progress.load(Ordering::Relaxed)
    }
    pub fn dropped(&mut self, paths: Vec<PathBuf>) {
        if paths.is_empty() || self.busy() {
            return;
        }
        self.progress = Arc::default();
        let progress = self.progress.clone();
        self.pick = Some(Job::run(move |stop| {
            files::scan(paths, progress, stop).map(ResultOfPick::Local)
        }));
    }
    pub fn open(&mut self, which: Pick) {
        if self.busy() {
            return;
        }
        self.progress = Arc::default();
        let progress = self.progress.clone();
        self.pick = Some(Job::run(move |stop| {
            let dialog = rfd::FileDialog::new();
            match which {
                Pick::Files | Pick::Folder => {
                    let paths = if matches!(which, Pick::Folder) {
                        vec![dialog.pick_folder().ok_or(work::CANCELLED)?]
                    } else {
                        dialog
                            .add_filter("音乐文件", files::FORMATS)
                            .pick_files()
                            .ok_or(work::CANCELLED)?
                    };
                    stop.check()?;
                    files::scan(paths, progress, stop).map(ResultOfPick::Local)
                }
                Pick::Playlist => {
                    let path = dialog
                        .add_filter("网易云歌单明细", &["json"])
                        .pick_file()
                        .ok_or(work::CANCELLED)?;
                    stop.check()?;
                    let mut bytes = Zeroizing::new(Vec::new());
                    File::open(path)
                        .and_then(|f| f.take(4194305).read_to_end(&mut bytes))
                        .map_err(|_| "读取歌单文件失败")?;
                    Snapshot::netease(&bytes, now_ms()).map(ResultOfPick::Playlist)
                }
                Pick::Cover(id) => {
                    let path = dialog
                        .add_filter("封面图片", files::IMAGE_TYPES)
                        .pick_file()
                        .ok_or(work::CANCELLED)?;
                    stop.check()?;
                    let stats = library::Stats {
                        picture_file: Some(path.clone()),
                        ..Default::default()
                    };
                    files::chosen_picture(&stats, 136).ok_or("无法显示这张封面，请换一张图片")?;
                    Ok(ResultOfPick::Cover(id, path))
                }
                Pick::Words(id) => {
                    let path = dialog
                        .add_filter("歌词文件", &["lrc", "txt"])
                        .pick_file()
                        .ok_or(work::CANCELLED)?;
                    stop.check()?;
                    let stats = library::Stats {
                        lyrics_file: Some(path.clone()),
                        ..Default::default()
                    };
                    if files::chosen_lyrics(&stats).is_none_or(|v| v.is_empty()) {
                        return Err("未识别到有效歌词");
                    }
                    Ok(ResultOfPick::Words(id, path))
                }
            }
        }));
    }
}
impl Music {
    pub(super) fn index_tracks(&mut self, tracks: Vec<Track>) -> usize {
        let n = tracks
            .into_iter()
            .filter_map(|t| self.db.upsert(t).then_some(()))
            .count();
        if n > 0 {
            self.matched = None;
            self.incoming.rematch(&mut self.db);
            self.dirty = true;
        }
        n
    }
    fn apply_pick(&mut self, result: ResultOfPick) {
        match result {
            ResultOfPick::Local(import) => {
                let total = import.items.len();
                let n = self.index_tracks(import.items);
                let skipped = import.unreadable + total - n;
                self.tell(format!(
                    "曲库已更新 {n} 首，跳过 {skipped} 项{}",
                    if import.limited || total != n {
                        " · 已达到扫描或曲库上限"
                    } else {
                        ""
                    }
                ));
                self.art = Default::default();
                self.words = Default::default();
                if n > 0 {
                    self.go(Tab::All);
                }
            }
            ResultOfPick::Playlist(list) => {
                if self.imports.len() >= 64 {
                    self.tell("请先移除不再使用的导入歌单");
                    return;
                }
                let size = self.imports.values().map(|p| p.songs.len()).sum::<usize>();
                if size + list.songs.len() > library::LIMIT {
                    self.tell("导入歌单的曲目总数已达到上限");
                    return;
                }
                let key = library::fresh();
                self.imports.insert(key.clone(), list);
                self.dirty = true;
                self.go(Tab::Match(key));
            }
            ResultOfPick::Cover(id, path) if self.db.tracks.contains_key(&id) => {
                self.db.stats.entry(id).or_default().picture_file = Some(path);
                self.art = Default::default();
                self.dirty = true;
            }
            ResultOfPick::Words(id, path) if self.db.tracks.contains_key(&id) => {
                self.db.stats.entry(id).or_default().lyrics_file = Some(path);
                self.words = Default::default();
                self.dirty = true;
            }
            _ => self.tell("这首歌已从曲库移除"),
        }
    }

    pub(super) fn browse(&mut self, query: nas::Query) {
        let Some(profile) = self.remote.profile.clone() else {
            self.go(Tab::Settings);
            return;
        };
        self.remote.load = None;
        self.remote.selected = None;
        let account = profile.scope().to_owned();
        if self.db.nas_account.as_ref() != Some(&account) {
            self.remote.pages.clear();
            self.remote.page = None;
            self.tell("请先连接当前飞牛曲库");
            return;
        }
        let old = std::mem::replace(&mut self.remote.query, query.clone());
        if let (Some(page), Some(loaded)) =
            (self.remote.page.take(), self.remote.page_loaded.take())
        {
            let rows = page.groups.len() + page.tracks.len();
            self.remote
                .pages
                .remember((account.clone(), old), page, rows, loaded);
        }
        // A hit avoids both the request and a second import of the same rows.
        // Never reinsert a track removed or replaced since the last visit.
        self.remote.remember_load = !matches!(query.section, nas::Section::Search(_));
        if self.remote.remember_load {
            if let Some((page, loaded)) = self
                .remote
                .pages
                .take(&(account, query.clone()), Instant::now())
            {
                if page
                    .tracks
                    .iter()
                    .all(|t| self.db.tracks.get(&t.id) == Some(t))
                {
                    self.remote.page = Some(page);
                    self.remote.page_loaded = Some(loaded);
                    return;
                }
            }
        }
        self.remote.load = Some(Job::run(move |stop| profile.browse(&query, &stop)));
    }

    pub(super) fn verify(&mut self) {
        let mut next = self.remote.edit.clone();
        if let Err(e) = next.prepare(self.remote.profile.as_ref()) {
            self.tell(e);
            return;
        }
        if self
            .db
            .nas_account
            .as_ref()
            .is_some_and(|id| id != next.scope())
            && !self.remote.replace
        {
            self.tell("更换连接会移除旧账号在电脑上的曲目索引，请先确认");
            return;
        }
        self.remote.verify = Some(Job::run(move |stop| {
            next.ping(&stop)?;
            Ok(next)
        }));
    }

    pub(super) fn connection(&mut self, store: &mut Store, next: Option<Profile>) -> Outcome<()> {
        // Validation only reads the proposed connection. Replacing or removing
        // the old account is one local operation, after ping and secret staging.
        let raw = next
            .as_ref()
            .map(serde_json::to_string)
            .transpose()
            .map_err(|_| "无法保存飞牛连接")?
            .map(Zeroizing::new);
        store
            .set_secret(nas::SECRET, raw.as_ref().map(|s| s.as_str()))
            .map_err(|_| "无法保存飞牛连接，原连接已保留")?;
        let mut cleanup_failed = false;
        let account_changed = self.db.nas_account.as_deref() != next.as_ref().map(Profile::scope);
        if let Some(old) = self.db.nas_account.clone() {
            if next.as_ref().map(Profile::scope) != Some(&old) {
                if self
                    .db
                    .current()
                    .is_some_and(|t| matches!(&t.source, Source::Nas { .. }))
                {
                    self.cancel_player();
                }
                self.undo = None;
                bridge::detach_nas(store, &self.db, &mut self.export);
                self.offline.cancel();
                self.offline.refresh();
                let saved = self.offline.library(&self.db).0.clone();
                for id in saved {
                    if let Some(track) = self.db.tracks.get(&id) {
                        if matches!(&track.source, Source::Nas { account, .. } if account == &old)
                            && self.offline.remove(track).is_err()
                        {
                            cleanup_failed = true;
                        }
                    }
                }
                self.db.forget_account(&old);
            }
        }
        self.art = Default::default();
        self.words = Default::default();
        self.db.nas_account = next.as_ref().map(|p| p.scope().to_string());
        self.remote = Remote {
            profile: next,
            ..Default::default()
        };
        if account_changed {
            self.clear_local_page_state();
            self.cloud.forget_page_state();
        }
        self.dirty = true;
        self.previous
            .retain(|tab| !matches!(tab, Tab::Nas | Tab::Settings));
        let connected = self.remote.profile.is_some();
        self.set_page(if connected { Tab::Nas } else { Tab::Home });
        if connected {
            self.tell("飞牛验证通过");
            self.browse(nas::Query::default());
        } else {
            self.tell("已移除本机飞牛连接");
        }
        if cleanup_failed {
            self.tell("连接已更新，部分旧账号副本未能清除，已解除关联");
        }
        Ok(())
    }

    pub(super) fn poll_tasks(&mut self, store: &mut Store) {
        if let Some(result) = Job::poll(&mut self.tasks.pick) {
            match result {
                Ok(data) => self.apply_pick(data),
                Err(e) if e != work::CANCELLED => self.tell(e),
                _ => {}
            }
        }
        if let Some(result) = Job::poll(&mut self.remote.verify) {
            if let Err(e) = result.and_then(|p| self.connection(store, Some(p))) {
                self.tell(e);
            }
        }
        if let Some(result) = Job::poll(&mut self.remote.load) {
            match result {
                Ok(page) => {
                    if self.index_tracks(page.tracks.clone()) != page.tracks.len() {
                        self.tell("曲库已满，请先整理本机索引");
                    }
                    self.remote.page_loaded = self.remote.remember_load.then(Instant::now);
                    self.remote.page = Some(page);
                }
                Err(e) => {
                    self.remote.pages.clear();
                    self.tell(e);
                }
            }
        }
    }
}
