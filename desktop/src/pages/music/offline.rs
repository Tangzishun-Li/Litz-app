//! Only the music UI thread may commit a verified copy. Cancelling or switching
//! accounts drops the receiver and the worker's temporary file with it.
use super::*;
use std::{
    fs::{self, File},
    io::{BufReader, Read, Write},
    path::PathBuf,
    sync::{atomic::AtomicUsize, Arc},
};
use tempfile::NamedTempFile;

const DISK: &str = "无法保存副本，请检查磁盘空间和目录权限";
const INVALID: &str = "音频不完整或格式不支持，未保存副本";

#[derive(Default)]
pub(super) struct Offline {
    root: Option<PathBuf>,
    job: Option<Job<(NamedTempFile, Option<String>)>>,
    receipt: Option<Arc<delivery::Proof>>,
    id: String,
    progress: Arc<AtomicUsize>,
    pending: std::collections::VecDeque<String>,
    failures: BTreeMap<String, &'static str>,
    done: usize,
    total_bytes: Arc<AtomicUsize>,
    summary: Option<(Vec<String>, u64)>,
}

impl Offline {
    pub fn init(&mut self, store: &Store) {
        self.root = Some(store.dir().join("music-offline"));
    }

    fn filename(t: &Track) -> String {
        let scope = match &t.source {
            Source::Online => "online",
            Source::Local(_) => "local",
            Source::Nas { account, .. } => account,
        };
        format!("{}.audio", library::hash(format!("{scope}|{}", t.id)))
    }

    pub fn refresh(&mut self) {
        self.summary = None;
    }

    pub fn library(&mut self, db: &Library) -> &(Vec<String>, u64) {
        self.summary.get_or_insert_with(|| {
            let mut ids = Vec::new();
            let mut bytes = 0;
            if let Some(dir) = self
                .root
                .as_ref()
                .filter(|p| fs::symlink_metadata(p).is_ok_and(|m| m.is_dir() && !files::link(&m)))
            {
                let files: HashMap<_, _> = fs::read_dir(dir)
                    .into_iter()
                    .flatten()
                    .flatten()
                    .filter_map(|e| {
                        let meta = fs::symlink_metadata(e.path()).ok()?;
                        (meta.is_file() && !files::link(&meta) && meta.len() > 0)
                            .then_some((e.file_name().into_string().ok()?, meta.len()))
                    })
                    .collect();
                if !files.is_empty() {
                    for id in &db.sort_ids {
                        if let Some(t) = db
                            .tracks
                            .get(id)
                            .filter(|t| t.accessible(db.nas_account.as_deref()))
                        {
                            if let Some(size) = files.get(&Self::filename(t)) {
                                ids.push(id.clone());
                                bytes += *size;
                            }
                        }
                    }
                }
            }
            (ids, bytes)
        })
    }

    fn path(&self, t: &Track) -> Option<PathBuf> {
        let root = self.root.as_ref()?;
        if fs::symlink_metadata(root).is_ok_and(|m| !m.is_dir() || files::link(&m)) {
            return None;
        }
        Some(root.join(Self::filename(t)))
    }

    pub fn saved(&self, t: &Track) -> Option<(PathBuf, u64)> {
        let path = self.path(t)?;
        let m = fs::symlink_metadata(&path).ok()?;
        (m.is_file() && !files::link(&m) && m.len() > 0).then_some((path, m.len()))
    }

    pub fn busy(&self) -> bool {
        self.job.is_some() || !self.pending.is_empty()
    }

    fn enqueue(&mut self, ids: &[String], db: &Library) -> usize {
        if !self.busy() {
            self.done = 0;
        }
        let mut known: BTreeSet<_> = self.pending.iter().cloned().collect();
        known.insert(self.id.clone());
        let before = self.pending.len();
        for id in ids {
            if db.tracks.contains_key(id) && known.insert(id.clone()) {
                self.failures.remove(id);
                self.pending.push_back(id.clone());
            }
        }
        self.pending.len() - before
    }

    fn skip(&mut self, id: &str) {
        self.pending.retain(|i| i != id);
        self.failures.remove(id);
        if self.id == id {
            self.job = None;
            self.id.clear();
        }
    }

    pub fn cancel(&mut self) {
        self.receipt = None;
        self.pending.clear();
        self.failures.clear();
        self.done = 0;
        self.job = None;
        self.id.clear();
    }

    pub fn remove(&mut self, t: &Track) -> Outcome<()> {
        self.refresh();
        self.skip(&t.id);
        if let Some((path, _)) = self.saved(t) {
            fs::remove_file(path).map_err(|_| "暂时无法清除离线副本，请停止播放后重试")?;
        }
        Ok(())
    }

    fn start(&mut self, t: &Track, profile: Option<&Profile>) -> Outcome<()> {
        if self.job.is_some() {
            return Err("已有歌曲正在保存");
        }
        if !t.accessible(profile.map(Profile::scope)) {
            return Err("请先连接这首歌所属的飞牛曲库");
        }
        let path = self.path(t).ok_or(DISK)?;
        if path.exists() {
            return Err("已有副本，请先清除再保存");
        }
        let track = t.clone();
        let user = profile
            .filter(|_| matches!(t.source, Source::Nas { .. }))
            .cloned();
        self.progress = Arc::default();
        let progress = self.progress.clone();
        self.total_bytes = Arc::default();
        let total = self.total_bytes.clone();
        self.id = t.id.clone();
        self.receipt = Some(delivery::Proof::saving());
        self.job = Some(Job::run(move |stop| {
            let root = path.parent().ok_or(DISK)?;
            fs::create_dir_all(root).map_err(|_| DISK)?;
            if files::link(&fs::symlink_metadata(root).map_err(|_| DISK)?) {
                return Err(DISK);
            }
            let mut route = None;
            let mut temp = NamedTempFile::new_in(root).map_err(|_| DISK)?;
            let mut append = |part: &[u8], size: Option<u64>| {
                if let Some(n) = size {
                    total.store(n as usize, Ordering::Relaxed);
                }
                stop.check()?;
                temp.write_all(part).map_err(|_| DISK)?;
                progress.fetch_add(part.len(), Ordering::Relaxed);
                Ok(())
            };
            match &track.source {
                Source::Online => return Err(INVALID),
                Source::Local(path) => {
                    let mut f = File::open(path).map_err(|_| "找不到原文件，请先连接存储设备")?;
                    let source = f.metadata().map_err(|_| INVALID)?;
                    if !source.is_file() {
                        return Err(INVALID);
                    }
                    let size = source.len();
                    let mut buf = vec![0; 64 * 1024];
                    loop {
                        let n = f.read(&mut buf).map_err(|_| INVALID)?;
                        if n == 0 {
                            break;
                        }
                        append(&buf[..n], Some(size))?;
                    }
                    if progress.load(Ordering::Relaxed) as u64 != size {
                        return Err(INVALID);
                    }
                }
                Source::Nas { .. } => {
                    user.ok_or("飞牛连接不可用")?
                        .stream(&track, &stop, append, |id| route = id)?
                }
            }
            stop.check()?;
            temp.as_file().sync_all().map_err(|_| DISK)?;
            let file = File::open(temp.path()).map_err(|_| DISK)?;
            let mut audio = rodio::Decoder::new(BufReader::new(file)).map_err(|_| INVALID)?;
            audio.next().ok_or(INVALID)?;
            stop.check()?;
            Ok((temp, route))
        }));
        Ok(())
    }

    fn poll(&mut self, db: &Library) -> Option<Outcome<()>> {
        let result = Job::poll(&mut self.job)?;
        self.refresh();
        let id = std::mem::take(&mut self.id);
        Some(result.and_then(|(temp, route)| {
            let t = db
                .tracks
                .get(&id)
                .filter(|t| t.accessible(db.nas_account.as_deref()))
                .ok_or(work::CANCELLED)?;
            let path = self.path(t).ok_or(DISK)?;
            if temp.path().parent() != path.parent() {
                return Err(DISK);
            }
            temp.persist_noclobber(path).map_err(|_| DISK)?;
            if let Some(receipt) = &self.receipt {
                receipt.record(delivery::Kind::Save, route);
            }
            Ok(())
        }))
    }
}

impl Music {
    pub(super) fn decoder_input(&self, mut t: Track) -> Track {
        if let Some((path, _)) = self.offline.saved(&t) {
            t.source = Source::Local(path);
        }
        t
    }

    pub(super) fn poll_offline(&mut self) {
        let jobs = &mut self.offline;
        if jobs.job.is_some() {
            let id = jobs.id.clone();
            match jobs.poll(&self.db) {
                None => return,
                Some(Ok(())) => jobs.done += 1,
                Some(Err(e)) if e != work::CANCELLED => {
                    jobs.failures.insert(id, e);
                }
                _ => {}
            }
        } else if jobs.pending.is_empty() {
            return;
        }
        // Keep disk probes bounded even for a playlist of thousands of cached songs.
        for _ in 0..16 {
            let Some(id) = jobs.pending.pop_front() else {
                self.notice = Some(format!(
                    "离线任务结束 · 已就绪 {} 首 · 失败 {} 首",
                    jobs.done,
                    jobs.failures.len()
                ));
                break;
            };
            let Some(t) = self.db.tracks.get(&id) else {
                continue;
            };
            if jobs.saved(t).is_some() {
                jobs.done += 1;
                continue;
            }
            match jobs.start(t, self.remote.profile.as_ref()) {
                Ok(()) => break,
                Err(e) => {
                    jobs.failures.insert(id, e);
                }
            }
        }
    }

    pub(super) fn batch_save(&mut self, ids: &[String]) {
        let count = self.offline.enqueue(ids, &self.db);
        self.tell(if count == 0 {
            "歌曲已在离线队列中".into()
        } else {
            format!("已加入 {count} 首 · 在「已离线」查看进度")
        });
    }

    pub(super) fn downloads(&mut self, ui: &mut egui::Ui) {
        use views::*;
        let jobs = &mut self.offline;
        let failed = jobs.failures.len();
        let busy = jobs.busy();
        if !busy && failed == 0 && jobs.done == 0 {
            return;
        }
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            let total = jobs.done + failed + jobs.pending.len() + usize::from(jobs.job.is_some());
            ui.horizontal_wrapped(|ui| {
                ui.strong(format!("离线任务   {}/{} 首就绪", jobs.done, total));
                if failed > 0 && link(ui, &format!("重试失败的 {failed} 首")).clicked() {
                    jobs.enqueue(&jobs.failures.keys().cloned().collect::<Vec<_>>(), &self.db);
                }
                if link(ui, if busy { "取消全部" } else { "清除记录" }).clicked() {
                    jobs.cancel();
                }
            });
            if jobs.busy() {
                let bytes = jobs.progress.load(Ordering::Relaxed);
                let length = jobs.total_bytes.load(Ordering::Relaxed);
                let fraction = if length == 0 || jobs.job.is_none() {
                    0.
                } else {
                    bytes as f32 / length as f32
                };
                ui.add(
                    egui::ProgressBar::new(
                        (jobs.done as f32 + failed as f32 + fraction) / total.max(1) as f32,
                    )
                    .fill(accent(ui)),
                );
                if let Some(t) = self.db.tracks.get(&jobs.id) {
                    ui.horizontal_wrapped(|ui| {
                        ui.label(format!(
                            "正在保存  {}   ·   {:.1} MB   ·   等待 {} 首",
                            t.title,
                            bytes as f32 / 1048576.,
                            jobs.pending.len()
                        ));
                        if link(ui, "跳过").clicked() {
                            jobs.skip(&t.id);
                        }
                    });
                }
            }
            let mut retry = None;
            if !jobs.failures.is_empty() {
                crate::scroll::vertical()
                    .id_salt("music.errors")
                    .max_height(94.)
                    .show(ui, |ui| {
                        for (id, reason) in &jobs.failures {
                            if let Some(t) = self.db.tracks.get(id) {
                                ui.horizontal_wrapped(|ui| {
                                    if link(ui, "重试").clicked() {
                                        retry = Some(id.clone());
                                    }
                                    ui.label(format!("{}   ·   {reason}", t.title));
                                });
                            }
                        }
                    });
            }
            if let Some(id) = retry {
                jobs.enqueue(&[id], &self.db);
            }
        });
    }

    pub(super) fn offline_ui(&mut self, ui: &mut egui::Ui, t: &Track) {
        use views::*;
        if let Some((_, bytes)) = self.offline.saved(t) {
            ui.label(format!(
                "已离线 · {:.1} MB · 播放时优先使用副本",
                bytes as f64 / 1048576.
            ));
            ui.menu_button("清除离线副本", |ui| {
                ui.label("保留原文件、收藏和歌单。");
                if ui.button("确认清除副本").clicked() {
                    match self.offline.remove(t) {
                        Ok(()) => self.tell("已清除离线副本"),
                        Err(e) => self.tell(e),
                    }
                    ui.close_menu();
                }
            });
        } else if self.offline.id == t.id || self.offline.pending.contains(&t.id) {
            ui.horizontal_wrapped(|ui| {
                ui.spinner();
                if self.offline.id == t.id {
                    ui.label(format!(
                        "正在保存 · {:.1} MB",
                        self.offline.progress.load(Ordering::Relaxed) as f64 / 1048576.
                    ));
                } else {
                    ui.label("等待保存");
                }
                if link(ui, "取消保存").clicked() {
                    self.offline.skip(&t.id);
                }
                if link(ui, "查看进度").clicked() {
                    self.go(Tab::Offline);
                }
            });
        } else {
            ui.label(match &t.source {
                Source::Nas { .. } => {
                    "通过已连接的飞牛曲库保存个人音频。仅此电脑可用，不随歌单同步。"
                }
                Source::Online => "在线歌曲仅可串流播放",
                Source::Local(_) => "直接播放原文件。另存副本后，即使拔出原来的存储设备也能播放。",
            });
            if primary(ui, "保存到这台电脑").clicked() {
                self.batch_save(std::slice::from_ref(&t.id));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn batch_deduplicates_continues_and_retries_only_failed_tracks() {
        let store = Store::memory();
        let mut app = Music::default();
        app.restore(&store);
        let mut a = library::fixture("a");
        let mut b = library::fixture("b");
        let missing = store.dir().join("missing.wav");
        let good = store.dir().join("good.wav");
        fs::write(&good, files::sample_wav()).unwrap();
        a.source = Source::Local(missing.clone());
        b.source = Source::Local(good);
        app.index_tracks(vec![a.clone(), b.clone()]);
        let drain = |app: &mut Music| {
            let deadline = Instant::now() + Duration::from_secs(5);
            while app.offline.busy() {
                app.poll_offline();
                assert!(Instant::now() < deadline);
                std::thread::sleep(Duration::from_millis(3));
            }
        };
        app.batch_save(&[a.id.clone(), b.id.clone(), a.id.clone()]);
        assert_eq!(app.offline.pending.len(), 2);
        drain(&mut app);
        assert_eq!(app.offline.done, 1);
        assert!(app.offline.failures.contains_key(&a.id));
        fs::write(missing, files::sample_wav()).unwrap();
        app.batch_save(std::slice::from_ref(&a.id));
        drain(&mut app);
        assert!(app.offline.failures.is_empty());
        assert_eq!(app.offline.library(&app.db).0.len(), 2);
    }

    fn finish(offline: &mut Offline, db: &Library) -> Outcome<()> {
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            if let Some(answer) = offline.poll(db) {
                return answer;
            }
            assert!(Instant::now() < deadline);
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    #[test]
    fn verified_copy_survives_restart_and_does_not_replace_source_or_queue() {
        let store = Store::memory();
        let path = store.dir().join("sample.wav");
        let audio = files::sample_wav();
        fs::write(&path, &audio).unwrap();
        let mut track = library::fixture("test");
        track.source = Source::Local(path.clone());
        let mut app = Music::default();
        app.restore(&store);
        app.index_tracks(vec![track.clone()]);
        app.db.queue.add(track.id.clone(), false);
        app.offline.start(&track, None).unwrap();
        finish(&mut app.offline, &app.db).unwrap();
        app.offline = Offline::default();
        app.offline.init(&store);
        let input = app.decoder_input(track.clone());
        assert!(app.db.current() == Some(&track));
        assert!(app.offline.library(&app.db).0 == [track.id.clone()]);
        let Source::Local(copy) = input.source else {
            panic!()
        };
        assert_ne!(copy, path);
        assert_eq!(fs::read(&copy).unwrap(), audio);
        app.offline.remove(&track).unwrap();
        assert!(app.offline.library(&app.db).0.is_empty());
        assert!(!copy.exists());
        assert_eq!(fs::read(&path).unwrap(), audio);
    }

    #[test]
    fn invalid_cancelled_and_unlinked_copies_never_become_playable() {
        let store = Store::memory();
        let path = store.dir().join("fixture.wav");
        fs::write(&path, b"invalid").unwrap();
        let mut track = library::fixture("test");
        track.source = Source::Local(path.clone());
        let mut db = Library::default();
        db.upsert(track.clone());
        let mut offline = Offline::default();
        offline.init(&store);
        offline.start(&track, None).unwrap();
        assert_eq!(finish(&mut offline, &db), Err(INVALID));
        fs::write(path, files::sample_wav()).unwrap();
        offline.start(&track, None).unwrap();
        offline.cancel();
        assert!(offline.saved(&track).is_none());
        offline.start(&track, None).unwrap();
        db.remove(&track.id);
        assert_eq!(finish(&mut offline, &db), Err(work::CANCELLED));
        assert!(offline.saved(&track).is_none());
        track.source = Source::Nas {
            account: "old".into(),
            song: "a".into(),
            cover: String::new(),
            album_art: String::new(),
        };
        assert!(offline.start(&track, None).is_err());
    }
}
