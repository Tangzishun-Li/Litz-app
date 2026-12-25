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
    job: Option<Job<NamedTempFile>>,
    id: String,
    progress: Arc<AtomicUsize>,
    summary: Option<(Vec<String>, u64)>,
}

impl Offline {
    pub fn init(&mut self, store: &Store) {
        self.root = Some(store.dir().join("music-offline"));
    }

    fn filename(t: &Track) -> String {
        let scope = match &t.source {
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
        self.job.is_some()
    }

    pub fn cancel(&mut self) {
        self.job = None;
        self.id.clear();
    }

    pub fn remove(&mut self, t: &Track) -> Outcome<()> {
        self.refresh();
        if self.id == t.id {
            self.cancel();
        }
        if let Some((path, _)) = self.saved(t) {
            fs::remove_file(path).map_err(|_| "暂时无法清除离线副本，请停止播放后重试")?;
        }
        Ok(())
    }

    fn start(&mut self, t: &Track, profile: Option<&Profile>) -> Outcome<()> {
        if self.busy() {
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
        self.id = t.id.clone();
        self.job = Some(Job::run(move |stop| {
            let root = path.parent().ok_or(DISK)?;
            fs::create_dir_all(root).map_err(|_| DISK)?;
            if files::link(&fs::symlink_metadata(root).map_err(|_| DISK)?) {
                return Err(DISK);
            }
            let mut temp = NamedTempFile::new_in(root).map_err(|_| DISK)?;
            let mut append = |part: &[u8], _: Option<u64>| {
                stop.check()?;
                temp.write_all(part).map_err(|_| DISK)?;
                progress.fetch_add(part.len(), Ordering::Relaxed);
                Ok(())
            };
            match &track.source {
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
                Source::Nas { .. } => user
                    .ok_or("飞牛连接不可用")?
                    .stream(&track, &stop, append)?,
            }
            stop.check()?;
            temp.as_file().sync_all().map_err(|_| DISK)?;
            let file = File::open(temp.path()).map_err(|_| DISK)?;
            let mut audio = rodio::Decoder::new(BufReader::new(file)).map_err(|_| INVALID)?;
            audio.next().ok_or(INVALID)?;
            stop.check()?;
            Ok(temp)
        }));
        Ok(())
    }

    fn poll(&mut self, db: &Library) -> Option<Outcome<()>> {
        let result = Job::poll(&mut self.job)?;
        self.refresh();
        let id = std::mem::take(&mut self.id);
        Some(result.and_then(|temp| {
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
        match self.offline.poll(&self.db) {
            Some(Ok(())) => self.tell("已保存到这台电脑，播放时优先使用离线副本"),
            Some(Err(e)) if e != work::CANCELLED => self.tell(e),
            _ => {}
        }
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
        } else if self.offline.busy() {
            ui.horizontal_wrapped(|ui| {
                ui.spinner();
                let title = self
                    .db
                    .tracks
                    .get(&self.offline.id)
                    .map(|song| song.title.as_str())
                    .unwrap_or("歌曲");
                ui.label(format!(
                    "正在保存《{}》 · {:.1} MB",
                    title,
                    self.offline.progress.load(Ordering::Relaxed) as f64 / 1048576.
                ));
                if link(ui, "取消保存").clicked() {
                    self.offline.cancel();
                }
            });
        } else {
            ui.label(match &t.source {
                Source::Nas { .. } => {
                    "通过已连接的飞牛曲库保存个人音频。仅此电脑可用，不随歌单同步。"
                }
                Source::Local(_) => "直接播放原文件。另存副本后，即使拔出原来的存储设备也能播放。",
            });
            if primary(ui, "保存到这台电脑").clicked() {
                if let Err(e) = self.offline.start(t, self.remote.profile.as_ref()) {
                    self.tell(e);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
