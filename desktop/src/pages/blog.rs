//! Offline Markdown drafts and explicitly confirmed Studio operations.
mod studio;
#[cfg(test)]
mod tests;
mod topics;
mod views;

use crate::shared::{now_ms, Context, Store};
use egui::Ui;
use std::{
    collections::BTreeMap,
    sync::mpsc,
    time::{Duration, Instant},
};
use studio::{Article, Failure, Revisions, Session};
pub(crate) use topics::TopicEntry;
use topics::{Submission, Topic, Workbench};
use zeroize::Zeroizing;

const KEY: &str = "blog.drafts.v1";
const SITE: &str = "blog.site.v1";
const AUTO_DELAY: Duration = Duration::from_millis(680);

#[derive(Clone, Copy, PartialEq, Eq)]
enum Confirm {
    Discard,
    Save,
    Publish,
}

#[derive(Clone, Copy, PartialEq, Eq, Default)]
enum Mode {
    #[default]
    Write,
    Preview,
    Details,
}

struct Editor {
    draft: Article,
    mode: Mode,
    live_preview: bool,
    confirm: Option<Confirm>,
    versions: Option<Revisions>,
    dirty: Option<Instant>,
    close: bool,
}

impl Editor {
    fn new(draft: Article) -> Self {
        Self {
            draft,
            mode: Mode::Write,
            live_preview: true,
            confirm: None,
            versions: None,
            dirty: None,
            close: false,
        }
    }
}

enum Job {
    Login(String, Zeroizing<String>, Zeroizing<String>),
    Logout(Session),
    List(Session),
    Read(Session, Article),
    Save(Session, Article, bool),
    Versions(Session, Article),
    Restore(Session, Article, u64),
    Topics(Session),
    SaveTopic(Session, Submission),
}

enum Done {
    Login(Session),
    Logout,
    List(Vec<Article>),
    Edit(Article),
    Saved(Article, bool),
    Versions(Revisions),
    Restored(Article),
    Topics(Vec<Topic>),
    SavedTopic(Box<Topic>),
}

impl Job {
    async fn run(self) -> Result<Done, Failure> {
        match self {
            Job::Login(site, password, code) => {
                Session::login(site, password, code).await.map(Done::Login)
            }
            Job::Logout(session) => session.logout().await.map(|_| Done::Logout),
            Job::List(session) => session.list().await.map(Done::List),
            Job::Read(session, row) => session.read(&row).await.map(Done::Edit),
            Job::Save(session, row, publish) => session
                .submit(&row, publish)
                .await
                .map(|saved| Done::Saved(saved, publish)),
            Job::Versions(session, row) => session.history(&row).await.map(Done::Versions),
            Job::Restore(session, row, id) => session.revision(&row, id).await.map(Done::Restored),
            Job::Topics(session) => session.topics().await.map(Done::Topics),
            Job::SaveTopic(session, change) => session
                .save_topic(change)
                .await
                .map(|row| Done::SavedTopic(Box::new(row))),
        }
    }
}

struct Pending {
    rx: mpsc::Receiver<Result<Done, Failure>>,
    write: bool,
    _cancel: tokio::sync::oneshot::Sender<()>,
}

#[derive(Default)]
pub struct Blog {
    loaded: bool,
    blocked: bool,
    preview: bool,
    site: String,
    local: BTreeMap<String, Article>,
    editor: Option<Editor>,
    session: Option<Session>,
    login: bool,
    password: Zeroizing<String>,
    otp: Zeroizing<String>,
    remote: Vec<Article>,
    documents_loaded: bool,
    query: String,
    kind_filter: Option<&'static str>,
    pending: Option<Pending>,
    topics: Workbench,
    message: String,
}

impl Blog {
    fn summary(local: &BTreeMap<String, Article>, store: &mut Store) {
        if local.is_empty() {
            store.summary("blog", "本机写作", "新建文章或知识库");
            return;
        }
        let docs = local.values().filter(|a| a.kind == "wiki").count();
        let posts = local.len() - docs;
        let detail = match (posts, docs) {
            (0, _) => "知识库".to_owned(),
            (_, 0) => "博客文章".to_owned(),
            _ => format!("文章 {posts}  ·  知识库 {docs}"),
        };
        store.summary("blog", &format!("{} 篇本机副本", local.len()), &detail);
    }

    fn load(&mut self, store: &mut Store) -> Result<(), String> {
        self.loaded = true;
        self.preview = store.is_preview();
        self.site = store
            .get::<String>(SITE)
            .and_then(|value| studio::origin(&value).ok())
            .unwrap_or_default();
        if let Some(raw) = store.get::<serde_json::Value>(KEY) {
            let drafts: BTreeMap<String, Article> =
                serde_json::from_value(raw).map_err(|_| "草稿格式不兼容，已保护旧档")?;
            for (key, draft) in &drafts {
                if *key != draft.local {
                    return Err("草稿编号不匹配，已保护旧档".into());
                }
                draft.check()?;
            }
            self.local = drafts;
        }
        Self::summary(&self.local, store);
        Ok(())
    }

    fn save_local(&mut self, store: &mut Store) -> Result<(), String> {
        let Some(editor) = self.editor.as_mut() else {
            return Ok(());
        };
        editor.draft.check()?;
        let mut next = self.local.clone();
        editor.draft.updated = now_ms();
        next.insert(editor.draft.local.clone(), editor.draft.clone());
        store.put(KEY, &next)?;
        Self::summary(&next, store);
        store.flush()?;
        self.local = next;
        editor.dirty = None;
        Ok(())
    }

    fn discard(&mut self, store: &mut Store) -> Result<(), String> {
        let draft = &self.editor.as_ref().ok_or("请重新打开草稿")?.draft;
        let mut next = self.local.clone();
        next.remove(&draft.local);
        store.put(KEY, &next)?;
        Self::summary(&next, store);
        if let Err(error) = store.flush() {
            store.put(KEY, &self.local)?;
            Self::summary(&self.local, store);
            return Err(error);
        }
        self.local = next;
        self.editor = None;
        self.message = "已移除本机副本，站点不变".into();
        Ok(())
    }

    fn begin(&mut self, job: Job) -> Result<(), String> {
        if self.preview {
            return Err("合成预览仅支持本机写作".into());
        }
        if self.pending.is_some() {
            return Err("上一个站点操作仍在进行".into());
        }
        let write = matches!(job, Job::Save(..) | Job::SaveTopic(..));
        let (tx, rx) = mpsc::channel();
        let (cancel, listener) = tokio::sync::oneshot::channel();
        self.pending = Some(Pending {
            rx,
            write,
            _cancel: cancel,
        });
        self.message.clear();
        std::thread::spawn(move || {
            let response = match tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
            {
                Ok(runtime) => runtime.block_on(async {
                    tokio::select! {
                        biased;
                        _=listener=>Err(Failure::from("已取消")),
                        reply=job.run()=>reply,
                    }
                }),
                Err(_) => Err(Failure::from("无法启动工作室连接")),
            };
            let _ = tx.send(response);
        });
        Ok(())
    }

    fn login(&mut self) -> Result<(), String> {
        let site = studio::origin(&self.site)?;
        if self.password.is_empty() {
            return Err("请输入工作室密码".into());
        }
        let password = std::mem::take(&mut self.password);
        let code = std::mem::take(&mut self.otp);
        self.begin(Job::Login(site, password, code))
    }

    fn logout(&mut self) -> Result<(), String> {
        if self.pending.is_some() || self.topics.open && self.topics.unsaved() {
            return Err("请先完成当前请求并保存或放弃选题修改。".into());
        }
        let session = self.session.take().ok_or("请先登录工作室")?;
        self.topics = Workbench::default();
        self.remote.clear();
        self.documents_loaded = false;
        self.begin(Job::Logout(session))
    }

    fn perform(&mut self, store: &mut Store, action: Confirm) -> Result<(), String> {
        let editor = self.editor.as_mut().ok_or("请重新打开草稿")?;
        if editor.confirm.take() != Some(action) {
            return Err("请先确认操作".into());
        }
        if action == Confirm::Discard {
            return self.discard(store);
        }
        let session = self.session.clone().ok_or("请重新登录工作室")?;
        let draft = &editor.draft;
        if !draft.site.is_empty() && session.site != draft.site {
            return Err("请登录草稿原站点".into());
        }
        if draft.title.trim().is_empty() {
            return Err("请填写标题".into());
        }
        // A successful durable local write is a precondition for any remote write.
        self.save_local(store)?;
        let draft = self.editor.as_ref().ok_or("草稿已关闭")?.draft.clone();
        self.begin(Job::Save(session, draft, action == Confirm::Publish))
    }

    fn finish(&mut self, store: &mut Store, done: Done) -> Result<(), String> {
        match done {
            Done::Login(session) => {
                self.topics.check_site(&session.site);
                self.site = session.site.clone();
                self.session = Some(session.clone());
                self.remote.clear();
                self.documents_loaded = false;
                self.login = false;
                store.put(SITE, &self.site)?;
                if self.topics.open {
                    self.begin(Job::Topics(session))?;
                } else {
                    self.begin(Job::List(session))?;
                }
            }
            Done::Topics(rows) => self.topics.loaded(rows),
            Done::SavedTopic(row) => {
                self.message = format!("已保存 {} · 第 {} 版", row.repo, row.version);
                self.topics.saved(*row);
            }
            Done::Logout => self.message = "已退出工作室".into(),
            Done::List(rows) => {
                self.remote = rows;
                self.documents_loaded = true;
            }
            Done::Edit(remote) => {
                // Avoid overwriting local edits when opening a new copy from the site.
                let draft = self
                    .local
                    .values()
                    .find(|draft| draft.same_document(&remote))
                    .cloned()
                    .unwrap_or(remote);
                self.editor = Some(Editor::new(draft));
            }
            Done::Versions(list) => self.editor.as_mut().ok_or("草稿已关闭")?.versions = Some(list),
            Done::Restored(copy) => {
                self.editor = Some(Editor::new(copy));
                self.editor.as_mut().expect("created above").dirty = Some(Instant::now());
                self.save_local(store)?;
                self.message = "历史版本已存为独立副本，站点未改动".into();
            }
            Done::Saved(row, published) => {
                let version = row.version;
                self.remote.retain(|doc| doc.id != row.id);
                self.remote.insert(0, row.clone());
                self.editor = Some(Editor::new(row));
                self.editor.as_mut().expect("created above").dirty = Some(Instant::now());
                self.save_local(store)
                    .map_err(|e| format!("站点已更新至第 {version} 版，本机副本未写入。{e}"))?;
                self.message = if published {
                    format!("已发布第 {version} 版")
                } else {
                    format!("已保存站点草稿，第 {version} 版")
                };
            }
        }
        Ok(())
    }

    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        if !self.loaded {
            if let Err(e) = self.load(cx.store) {
                self.blocked = true;
                self.message = e;
            }
        }
        if self.blocked {
            return;
        }
        if let Some(job) = &self.pending {
            let reply = match job.rx.try_recv() {
                Ok(reply) => Some(reply),
                Err(mpsc::TryRecvError::Empty) => None,
                Err(mpsc::TryRecvError::Disconnected) => {
                    Some(Err(Failure::from("连接中断，请核对站点状态")))
                }
            };
            if let Some(reply) = reply {
                let write = job.write;
                self.pending = None;
                match reply {
                    Ok(done) => {
                        if let Err(e) = self.finish(cx.store, done) {
                            self.message = e;
                        }
                    }
                    Err(error) => {
                        if error.topics_denied {
                            if let Some(session) = &self.session {
                                self.topics.restrict(&session.site);
                            } else {
                                self.topics = Workbench::default();
                            }
                        } else if write {
                            self.topics.interrupted();
                        }
                        if error.expired {
                            self.remote.clear();
                            self.documents_loaded = false;
                            self.session = None;
                        }
                        self.message = error.message;
                    }
                }
                ctx.request_repaint();
            } else {
                ctx.request_repaint_after(Duration::from_millis(100));
            }
        }
        if let Some(editor) = &self.editor {
            let close = editor.close;
            if let Some(dirty) = editor.dirty {
                if !close && dirty.elapsed() < AUTO_DELAY {
                    ctx.request_repaint_after(AUTO_DELAY.saturating_sub(dirty.elapsed()));
                    return;
                }
                if let Err(e) = self.save_local(cx.store) {
                    self.message = e;
                    if let Some(editor) = &mut self.editor {
                        editor.close = false;
                        editor.dirty = Some(Instant::now());
                    }
                    return;
                }
            }
            if close {
                self.editor = None;
                ctx.request_repaint();
            }
        }
    }

    pub fn back(&mut self) -> bool {
        if let Some(job) = self.pending.take() {
            if job.write {
                self.topics.interrupted();
            }
            self.message = if job.write {
                "已停止等待，操作可能已到达站点。请先刷新核对再提交"
            } else {
                "已停止请求"
            }
            .into();
            return true;
        }
        self.message.clear();
        if self.login {
            self.login = false;
            self.password = Zeroizing::default();
            self.otp = Zeroizing::default();
            return true;
        }
        if self.topics.open {
            self.topics.back();
            if !self.topics.open && self.editor.is_none() && !self.documents_loaded {
                if let Some(session) = self.session.clone() {
                    if let Err(error) = self.begin(Job::List(session)) {
                        self.message = error;
                    }
                }
            }
            return true;
        }
        if let Some(editor) = self.editor.as_mut() {
            if editor.confirm.take().is_some() || editor.versions.take().is_some() {
                return true;
            }
            if editor.mode != Mode::Write {
                editor.mode = Mode::Write;
                return true;
            }
            editor.close = true;
            return true;
        }
        false
    }

    /// The host calls this before removing a session from its slot, including on exit.
    pub(crate) fn prepare_close(&mut self, store: &mut Store) -> Result<(), String> {
        if self.topics.unsaved()
            || self.topics.open && self.pending.as_ref().is_some_and(|j| j.write)
        {
            return Err("选题有未保存的更改。请返回博客工作室保存或放弃修改。".into());
        }
        if self.editor.as_ref().is_some_and(|e| e.dirty.is_some()) {
            if let Err(error) = self.save_local(store) {
                if let Some(editor) = self.editor.as_mut() {
                    editor.close = false;
                }
                self.message = format!("博客草稿尚未保存。{error}");
                return Err(self.message.clone());
            }
        }
        Ok(())
    }

    pub fn deactivate(&mut self, cx: &mut Context<'_>) {
        self.pending = None;
        self.session = None;
        self.topics = Workbench::default();
        self.remote.clear();
        self.password = Zeroizing::default();
        self.otp = Zeroizing::default();
        if let Err(error) = self.prepare_close(cx.store) {
            cx.notice = Some(error);
            return;
        }
        *self = Self::default();
    }

    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        ui.horizontal_wrapped(|ui| {
            if (self.editor.is_some() || self.login || self.topics.open)
                && ui.button("返回").clicked()
            {
                self.back();
            }
            ui.label(
                egui::RichText::new(if self.topics.open && !self.login {
                    "选题工作台"
                } else if self.editor.is_some() {
                    "编辑文档"
                } else {
                    "博客工作室"
                })
                .size(24.)
                .strong(),
            );
            if let Some(editor) = &self.editor {
                let row = &editor.draft;
                ui.label(
                    egui::RichText::new(row.label())
                        .strong()
                        .color(views::accent(ui)),
                );
                ui.weak(format!("{} 字", row.body.chars().count()));
                if editor.dirty.is_some() {
                    ui.weak("正在保存");
                } else if self.local.contains_key(&row.local) {
                    ui.weak("已存本机");
                }
                if !row.id.is_empty() {
                    ui.weak(format!("站点第 {} 版", row.version));
                }
            }
            if !self.blocked
                && self.pending.is_none()
                && self.editor.is_none()
                && !self.login
                && !self.topics.open
                && (!self.local.is_empty() || self.session.is_some())
            {
                if views::primary(ui, "＋ 写文章", true) {
                    self.create("post");
                }
                if ui.button("＋ 知识库").clicked() {
                    self.create("wiki");
                }
            }
            if !self.blocked
                && self.pending.is_none()
                && self.editor.is_none()
                && !self.login
                && !self.topics.open
                && ui
                    .button(if self.topics.recovery_site().is_some() {
                        "选题工作台 · 待核对"
                    } else {
                        "选题工作台"
                    })
                    .clicked()
            {
                if let Err(error) = self.open_topics(TopicEntry::Board) {
                    self.message = error;
                }
            }
        });
        ui.add_space(10.);
        if !self.message.is_empty() {
            ui.label(&self.message);
            ui.add_space(6.);
        }
        if self.blocked {
            if ui.button("重新读取").clicked() {
                *self = Self::default();
            }
            return;
        }
        if self.pending.is_some() {
            ui.horizontal_wrapped(|ui| {
                ui.spinner();
                ui.label("正在连接工作室");
                if ui.button("停止等待").clicked() {
                    self.back();
                }
            });
        }
        ui.add_enabled_ui(self.pending.is_none(), |ui| {
            let result = if self.login {
                self.login_form(ui)
            } else if self.topics.open {
                self.topics_ui(ui)
            } else if self.editor.is_some() {
                self.edit(ui, cx.store)
            } else {
                self.shelf(ui, cx.query)
            };
            if let Err(e) = result {
                self.message = e;
                ui.ctx().request_repaint();
            }
        });
        if self.pending.is_some() || self.editor.as_ref().is_some_and(|e| e.close) {
            ui.ctx().request_repaint();
        }
    }

    fn create(&mut self, kind: &str) {
        let site = self.session.as_ref().map_or("", |s| s.site.as_str());
        self.editor = Some(Editor::new(Article::blank(site, kind)));
        self.message.clear();
    }
}
