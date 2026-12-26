//! Foreground-only reception from the owner's existing encrypted library.
mod package;
mod transfer;
mod transport;

use super::{
    action, content, digest, runtime::hex_id, surface, Book, Books, Cache, Cancel, Job,
};
use crate::shared::Store;
use egui::Ui;
use serde_json::json;
use std::{
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};
use transfer::{Ready, Registration, Transfer};
use transport::{access, Api, Gateway};

const E_INVALID: &str = "原件格式或校验不符，已丢弃本次下载。请核对版本并重新申请";
const E_DENIED: &str = "授权已撤销、过期或书库版本已变化，已清理本次接收。请重新申请";
const E_OFFLINE: &str = "连接中断，原书和进度未改变";
const E_OLD: &str = "服务器尚未提供单本接收，仍可使用原有同步";

#[derive(Clone, Copy, PartialEq)]
enum Action {
    Request,
    Refresh,
    Receive,
    Close,
}

enum Outcome {
    Session(Box<Transfer>, bool),
    Received(Ready),
    Closed,
}

#[derive(Default)]
pub(super) struct Receiver {
    pub open: bool,
    identity: String,
    session: String,
    deadline: Option<Instant>,
    active: Option<Box<Transfer>>,
    pending: Option<Job<Outcome>>,
    action: Option<Action>,
    progress: Arc<AtomicUsize>,
    total: usize,
    next_poll: Option<Instant>,
    offline: Option<Instant>,
    message: String,
}

impl Receiver {
    fn reset(&mut self, message: impl Into<String>) {
        *self = Self {
            open: true,
            message: message.into(),
            ..Self::default()
        };
    }

    fn start(&mut self, ctx: &egui::Context, store: &Store, cache: &Cache, action: Action) {
        if action != Action::Close
            && self
                .offline
                .is_some_and(|at| at.elapsed() >= Duration::from_secs(60))
        {
            self.reset("恢复期限已过，请重新申请并由手机批准");
            return;
        }
        if store.is_preview() {
            self.reset("预览状态不会连接书库");
            return;
        }
        let Some(account) = access(store) else {
            self.reset("请先启用书房和设备，并配对这台电脑");
            return;
        };
        if !self.identity.is_empty() && account.identity != self.identity {
            self.reset("电脑连接已变化，请重新申请");
            return;
        }
        self.identity = account.identity.clone();
        self.next_poll = None;
        self.action = Some(action);
        self.message.clear();
        let session = self.session.clone();
        let task = self.active.take();
        let progress = self.progress.clone();
        let cache = cache.clone();
        self.pending = Some(Job::launch(ctx, move |cancel| {
            let api = Gateway::new(account)?;
            if action == Action::Request {
                return Ok(Outcome::Session(
                    Box::new(Transfer::request(&api, &cancel)?),
                    false,
                ));
            }
            if action == Action::Close {
                api.post("close", &json!({"v":1,"session":session}), &cancel)?;
                return Ok(Outcome::Closed);
            }
            let mut task = task.ok_or(E_DENIED)?;
            let result = if action == Action::Receive {
                task.receive(&api, &cache, &progress, &cancel).map(Some)
            } else {
                task.refresh(&api, &cancel).map(|()| None)
            };
            match result {
                Ok(Some(ready)) => Ok(Outcome::Received(ready)),
                Ok(None) => Ok(Outcome::Session(task, false)),
                Err(e) if e == E_OFFLINE => Ok(Outcome::Session(task, true)),
                Err(e) => Err(e),
            }
        }));
    }

    fn tick(&mut self, ctx: &egui::Context, store: &Store, cache: &Cache) -> Option<Ready> {
        if self.identity.is_empty() {
            return None;
        }
        if !access(store).is_some_and(|a| a.identity == self.identity)
            || self.deadline.is_some_and(|end| end <= Instant::now())
        {
            self.reset(E_DENIED);
            return None;
        }
        if self.pending.is_none()
            && self
                .offline
                .is_some_and(|at| at.elapsed() >= Duration::from_secs(60))
        {
            self.reset("连接中断超过一分钟，已清理临时资料。请重新申请");
            return None;
        }
        if let Some(event) = self.pending.as_ref().and_then(Job::poll) {
            self.pending = None;
            let closing = self.action.take() == Some(Action::Close);
            match event {
                Ok(Outcome::Session(task, paused)) => {
                    if task.deadline <= Instant::now() {
                        self.reset(E_DENIED);
                        return None;
                    }
                    self.session = task.registration.session.clone();
                    self.deadline = Some(task.deadline);
                    self.total = task.approved.as_ref().map_or(0, |b| b.ticket.size);
                    self.active = Some(task);
                    if paused {
                        self.offline.get_or_insert_with(Instant::now);
                        self.message = "连接中断。一分钟内可恢复，恢复前将重新核对授权。".into();
                    } else {
                        self.offline = None;
                        self.next_poll = Some(Instant::now() + Duration::from_secs(10));
                    }
                }
                Ok(Outcome::Received(ready)) => {
                    *self = Self::default();
                    return Some(ready);
                }
                Ok(Outcome::Closed) => self.reset("已断开并清理未完成的原件"),
                Err(_) if closing => self.reset("本机已断开，未确认服务端状态。可在手机撤权。"),
                Err(e) => self.reset(e),
            }
        }
        if self.next_poll.is_some_and(|at| Instant::now() >= at) && self.pending.is_none() {
            self.start(ctx, store, cache, Action::Refresh);
        }
        if !self.identity.is_empty() {
            ctx.request_repaint_after(Duration::from_millis(if self.pending.is_some() {
                150
            } else {
                1000
            }));
        }
        None
    }

    fn disconnect(&mut self, ctx: &egui::Context, store: &Store, cache: &Cache) {
        // Drop the old receiver first. A late finish or chunk can no longer be installed.
        self.pending = None;
        self.active = None;
        self.offline = None;
        if self.session.is_empty() {
            self.reset("申请已取消");
        } else {
            self.start(ctx, store, cache, Action::Close);
        }
    }

    pub fn ui(&mut self, ui: &mut Ui, store: &Store, cache: &Cache) {
        let ctx = ui.ctx().clone();
        surface(ui).show(ui, |ui| {
            ui.heading("接收手机原书");
            ui.label("每次只接收一本。请在手机「书房 → 云端书库」中核对电脑和核对码后批准。");
            ui.weak(
                "断网后可在本页一分钟内恢复。退出接收页或重启后，需要重新申请并由手机再次批准。",
            );
            ui.weak("撤权不会删除已导出的本机副本。书目和进度仍按同步设置处理。");
            if !self.message.is_empty() {
                ui.label(&self.message);
            }
            let mut start = None;
            if let Some(task) = &self.active {
                let seconds = task
                    .deadline
                    .saturating_duration_since(Instant::now())
                    .as_millis()
                    .div_ceil(1000);
                ui.label(format!(
                    "电脑 {} · 核对码 {}",
                    task.registration.device, task.fingerprint
                ));
                ui.weak(format!("申请剩余 {} 分 {} 秒", seconds / 60, seconds % 60));
                if self.offline.is_none() {
                    if let Some(b) = &task.approved {
                        ui.strong(format!("《{}》 · {}", b.title, b.ext.to_uppercase()));
                        ui.label(format!("{} 字节 · 原件 {}", b.length, &b.ticket.blob[..12]));
                    } else {
                        ui.weak("等待手机批准，暂无可接收的原书");
                    }
                }
                ui.horizontal_wrapped(|ui| {
                    if ui.button("刷新授权列表").clicked() {
                        start = Some(Action::Refresh);
                    }
                    if task.approved.is_some() {
                        let label = if self.offline.is_some() {
                            "恢复接收"
                        } else {
                            "接收入库"
                        };
                        if action(ui, label).clicked() {
                            start = Some(Action::Receive);
                        }
                    }
                    if ui.button("断开并清理").clicked() {
                        start = Some(Action::Close);
                    }
                });
            } else if let Some(kind) = self.action {
                ui.spinner();
                if kind == Action::Receive && self.total > 0 {
                    let n = self.progress.load(Ordering::Acquire);
                    ui.add(egui::ProgressBar::new(n as f32 / self.total as f32).show_percentage());
                    ui.weak(if n == self.total {
                        "正在核验原件与最终授权"
                    } else {
                        "正在接收加密原件"
                    });
                }
                if kind != Action::Close && ui.button("取消接收").clicked() {
                    start = Some(Action::Close);
                }
            } else if access(store).is_none() {
                ui.weak("请启用「设备」并逐台配对，可选择「只申请书籍」。旧版令牌无法申请原书。");
            } else if action(ui, "向手机申请接收").clicked() {
                start = Some(Action::Request);
            }
            if let Some(kind) = start {
                if kind == Action::Close {
                    self.disconnect(&ctx, store, cache);
                } else {
                    self.start(&ctx, store, cache, kind);
                }
            }
            if ui.button("返回书架").clicked() {
                *self = Self::default();
            }
        });
    }
}

impl Books {
    pub(super) fn receive_tick(&mut self, ctx: &egui::Context, store: &Store) {
        if !self.receiver.open {
            return;
        }
        let Some(cache) = self.cache.as_ref() else {
            return;
        };
        if let Some(ready) = self.receiver.tick(ctx, store, cache) {
            self.message = match self.install_received(ready) {
                Ok(()) => "原书已入库，打开即可接续已有进度".into(),
                Err(e) => e,
            };
        }
    }

    fn install_received(&mut self, ready: Ready) -> Result<(), String> {
        let Ready {
            dir,
            mut book,
            deadline,
        } = ready;
        if deadline <= Instant::now() || !book.has_file() {
            return Err(E_DENIED.into());
        }
        if let Some(old) = self.shelf.book(&book.id) {
            if old.hidden
                || old.archived
                || old.web.is_some()
                || (old.local() && old.hash != book.hash)
                || (!old.kind.is_empty() && old.kind != book.kind)
            {
                return Err("本地版本或隐私设置不同，已保留原书和阅读进度".into());
            }
        } else if self.shelf.books.len() >= 4096 {
            return Err("书架已满，未改动本机资料".into());
        }
        self.cache
            .as_ref()
            .ok_or(E_INVALID)?
            .install(&dir, &book.hash)?;
        if let Some(old) = self.shelf.book_mut(&book.id) {
            old.hash = book.hash;
            old.ext = book.ext;
            old.kind = book.kind;
            old.cover = book.cover;
        } else {
            if let Some(position) = self.shelf.orphans.remove(&book.id) {
                book.position = position;
            }
            self.shelf.books.push(book);
        }
        // Receiving an original neither publishes metadata nor changes sync grants.
        self.changes.dirty = true;
        Ok(())
    }
}

#[cfg(test)]
mod tests;
