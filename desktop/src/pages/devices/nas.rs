//! Foreground-only NAS view. Login, readings and filters belong to this panel.
mod api;
mod report;

use super::{error, field, muted, net, page, primary, sub, tile, title, Job, Result, Store, Ui};
use api::{Mode, Session, Status};
use report::Filter;
use std::time::{Duration, Instant};
use zeroize::Zeroizing;

enum Reply {
    Login(Session),
    Data(Status),
    Logout,
}

#[derive(Default)]
pub(super) struct Panel {
    address: String,
    confirmed: Option<reqwest::Url>,
    code: Zeroizing<String>,
    session: Option<Session>,
    job: Option<Job<Reply>>,
    problem: Option<&'static str>,
    data: Option<(Status, Instant)>,
    mode: Mode,
    auto: bool,
    query: String,
    filter: Filter,
    detail: Option<String>,
}

impl Panel {
    pub fn new(origin: Option<String>) -> Self {
        Self {
            address: origin.map_or_else(String::new, |s| format!("{s}/litz-gateway/")),
            ..Self::default()
        }
    }

    pub fn back(&mut self) -> bool {
        self.detail.take().is_some()
    }

    fn reset(&mut self) {
        *self = Self {
            address: std::mem::take(&mut self.address),
            ..Self::default()
        };
    }

    fn refresh(&mut self, store: &Store, ctx: &egui::Context) {
        let Some(session) = self.session.clone() else {
            return;
        };
        let mode = self.mode.clone();
        self.problem = None;
        self.job = Some(Job::network(store, ctx, async move {
            session.status(mode).await.map(Reply::Data)
        }));
    }

    fn poll(&mut self, store: &Store, ctx: &egui::Context) {
        match Job::poll(&mut self.job) {
            Some(Ok(Reply::Login(session))) => {
                self.session = Some(session);
                self.refresh(store, ctx);
            }
            Some(Ok(Reply::Data(status))) => {
                self.data = Some((status, Instant::now()));
            }
            Some(Ok(Reply::Logout)) => self.reset(),
            Some(Err(e)) => {
                if e == net::REVOKED {
                    self.reset();
                }
                self.data = None;
                self.detail = None;
                self.auto = false;
                self.problem = Some(e);
            }
            None => {}
        }
        if self.job.is_none()
            && self.auto
            && ctx.input(|i| i.focused)
            && self
                .data
                .as_ref()
                .is_some_and(|(_, at)| at.elapsed() >= Duration::from_secs(15))
        {
            self.refresh(store, ctx);
        }
        if self.data.is_some() && ctx.input(|i| i.focused) {
            ctx.request_repaint_after(Duration::from_secs(1));
        }
    }

    pub fn show(&mut self, ui: &mut Ui, store: &Store) -> bool {
        self.poll(store, ui.ctx());
        let mut leave = false;
        page(
            ui,
            ("nas-console", self.session.is_some(), self.detail.is_some()),
            |ui| {
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .button(if self.detail.is_some() {
                            "返回容器列表"
                        } else {
                            "返回设备监控"
                        })
                        .clicked()
                    {
                        leave = !self.back();
                    }
                    title(ui, "飞牛网关");
                    muted(ui, "线路与容器  ·  只读");
                });
                if leave {
                    return;
                }
                if let Some(msg) = self.problem {
                    error(ui, msg)
                }
                if self.job.is_some() {
                    ui.horizontal(|ui| {
                        ui.spinner();
                        ui.label("正在连接网关…");
                    });
                }
                if self.session.is_none() {
                    if self.job.is_none() {
                        self.login(ui, store)
                    }
                    return;
                }
                let mut refresh = false;
                let mut logout = false;
                ui.horizontal_wrapped(|ui| {
                    refresh = ui
                        .add_enabled(self.job.is_none(), egui::Button::new("刷新"))
                        .clicked();
                    ui.checkbox(&mut self.auto, "前台每 15 秒刷新");
                    if ui.button("打开网页面板").clicked() && !store.is_preview() {
                        if let Some(session) = &self.session {
                            ui.ctx()
                                .open_url(egui::OpenUrl::new_tab(session.site.to_string()));
                        }
                    }
                    logout = ui.button("退出登录").clicked();
                });
                if logout {
                    let session = self.session.take().unwrap();
                    self.reset();
                    self.job = Some(Job::network(store, ui.ctx(), async move {
                        session
                            .logout()
                            .await
                            .map_err(|_| "已清除本机会话，服务器未确认退出")?;
                        Ok(Reply::Logout)
                    }));
                    return;
                }
                let previous = self.mode.clone();
                if self.detail.is_none() {
                    ui.add_enabled_ui(self.job.is_none(), |ui| {
                        ui.horizontal_wrapped(|ui| {
                            ui.strong("选路");
                            ui.selectable_value(&mut self.mode, Mode::Auto, "自动");
                            ui.selectable_value(&mut self.mode, Mode::Latency, "延迟优先");
                            ui.selectable_value(&mut self.mode, Mode::Stable, "稳定优先");
                        });
                    });
                }
                if let Some((data, at)) = &self.data {
                    if let Some(name) = &self.detail {
                        report::detail(ui, data, at.elapsed(), name);
                    } else {
                        report::routes(ui, data, at.elapsed(), &mut self.mode, self.job.is_none());
                        self.detail = report::list(ui, data, &mut self.query, &mut self.filter);
                    }
                }
                if previous != self.mode {
                    self.data = None;
                    self.detail = None;
                    refresh = true;
                }
                if refresh {
                    self.refresh(store, ui.ctx())
                }
            },
        );
        leave
    }

    fn login(&mut self, ui: &mut Ui, store: &Store) {
        tile(ui, |ui| {
            sub(ui, "连接网关面板");
            muted(
                ui,
                "查看线路延迟、容器健康状态和资源读数。使用网关网页登录口令，无需桌面配对。",
            );
            if let Some(site) = self.confirmed.clone() {
                ui.strong(site.as_str());
                if ui.button("更改地址").clicked() {
                    self.reset();
                    return;
                }
                ui.label("网页登录口令");
                field(ui, &mut self.code, "仅用于本次登录", 128, true);
                muted(
                    ui,
                    "请先核对上方域名。离开页面会清除本机登录信息，退出登录还会注销服务端会话。",
                );
                if ui
                    .add_enabled_ui(!self.code.is_empty() && !store.is_preview(), |ui| {
                        primary(ui, "登录并查看")
                    })
                    .inner
                {
                    let code = std::mem::take(&mut self.code);
                    self.problem = None;
                    self.job = Some(Job::network(store, ui.ctx(), async move {
                        Session::login(net::client()?, site, code)
                            .await
                            .map(Reply::Login)
                    }));
                }
            } else {
                ui.label("HTTPS 面板地址");
                field(
                    ui,
                    &mut self.address,
                    "https://example.org/litz-gateway/",
                    1024,
                    false,
                );
                muted(
                    ui,
                    "请核对地址是否与网关网页一致，尤其是自动填入的域名和路径。",
                );
                ui.horizontal_wrapped(|ui| {
                    let native = primary(ui, "核对地址");
                    let browser = ui
                        .add_enabled(!store.is_preview(), egui::Button::new("打开网页面板"))
                        .clicked();
                    if native || browser {
                        self.problem = None;
                        match api::base(&self.address) {
                            Ok(site) if browser => {
                                ui.ctx().open_url(egui::OpenUrl::new_tab(site.to_string()))
                            }
                            Ok(site) => self.confirmed = Some(site),
                            Err(msg) => self.problem = Some(msg),
                        }
                    }
                });
            }
        });
    }
}

#[cfg(test)]
mod tests;
