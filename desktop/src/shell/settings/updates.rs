mod catalog;
#[cfg(windows)]
mod windows;

use super::group;
use catalog::{Offer, Target};
use egui::Ui;
use std::sync::mpsc::{self, Receiver, TryRecvError};

enum Reply {
    Checked(Result<Offer, &'static str>),
    Verified(Result<(), &'static str>),
    #[cfg(windows)]
    Local(windows::Local),
}

#[derive(Default)]
pub(super) struct Panel {
    previews: bool,
    job: Option<Receiver<Reply>>,
    offer: Option<Offer>,
    note: &'static str,
    #[cfg(windows)]
    local: Option<windows::Local>,
    #[cfg(windows)]
    probed: bool,
}

impl Panel {
    fn start(
        &mut self,
        ui: &Ui,
        note: &'static str,
        work: impl FnOnce() -> Reply + Send + 'static,
    ) {
        let (tx, rx) = mpsc::channel();
        let ctx = ui.ctx().clone();
        self.job = Some(rx);
        self.note = note;
        std::thread::spawn(move || {
            let _ = tx.send(work());
            ctx.request_repaint();
        });
    }

    fn poll(&mut self, ui: &Ui) {
        let Some(rx) = &self.job else {
            return;
        };
        self.note = match rx.try_recv() {
            Ok(Reply::Checked(Ok(offer))) => {
                self.offer = Some(offer);
                "发现较新的桌面预览，已核对清单和发布附件。"
            }
            Ok(Reply::Verified(Ok(()))) => {
                "所选 ZIP 的长度、SHA-256 和架构已核对。未安装，请保留系统安全检查。"
            }
            Ok(Reply::Checked(Err(e)) | Reply::Verified(Err(e))) => e,
            #[cfg(windows)]
            Ok(Reply::Local(local)) => {
                self.local = Some(local);
                ""
            }
            Err(TryRecvError::Disconnected) => "操作中断，请重试。",
            Err(TryRecvError::Empty) => {
                ui.ctx()
                    .request_repaint_after(std::time::Duration::from_millis(250));
                return;
            }
        };
        self.job = None;
    }

    pub(super) fn show(&mut self, ui: &mut Ui, synthetic: bool) {
        self.poll(ui);
        let target = if synthetic {
            Ok(if cfg!(target_os = "macos") {
                Target::Mac
            } else {
                Target::Windows
            })
        } else {
            Target::local()
        };
        if ui.available_width() >= 800. {
            ui.columns(2, |cols| {
                self.version(&mut cols[0], synthetic, target.ok());
                self.channels(&mut cols[1], synthetic, target);
            });
        } else {
            self.version(ui, synthetic, target.ok());
            self.channels(ui, synthetic, target);
        }
    }

    fn version(&mut self, ui: &mut Ui, _synthetic: bool, target: Option<Target>) {
        group(ui, "本机版本", |ui| {
            ui.strong("桌面主程序");
            ui.label(format!("运行中 · {}", env!("CARGO_PKG_VERSION")));
            if let Some(platform) = target {
                ui.label(platform.label());
            }
            #[cfg(windows)]
            self.components(ui, _synthetic);
        });
    }

    fn channels(&mut self, ui: &mut Ui, synthetic: bool, target: Result<Target, &'static str>) {
        group(ui, "应用更新", |ui| {
            if synthetic {
                ui.weak("演示模式不访问发布仓库或读取安装信息。");
            }
            let target = match target {
                Ok(t) => t,
                Err(e) => {
                    ui.label(e);
                    return;
                }
            };
            ui.label("手动检查 GitHub 公开发行，默认只查正式版。无需登录或连接自建服务。");
            ui.add_enabled_ui(!synthetic && self.job.is_none(), |ui| {
                ui.horizontal_wrapped(|ui| {
                    let before = self.previews;
                    ui.selectable_value(&mut self.previews, false, "正式版");
                    ui.selectable_value(&mut self.previews, true, "桌面预览");
                    if before != self.previews {
                        self.offer = None;
                        self.note = "";
                    }
                    if ui.button("检查更新").clicked() {
                        self.offer = None;
                        let previews = self.previews;
                        self.start(
                            ui,
                            "正在检查发行记录和发布清单…",
                            move || Reply::Checked(catalog::check(target, previews)),
                        );
                    }
                });
                if self.previews {
                    self.download(ui);
                }
            });
            if self.job.is_some() {
                ui.spinner();
            }
            if !self.note.is_empty() {
                ui.label(self.note);
            }
            ui.weak("分项授权需要支持该能力的服务。旧服务仍可使用原功能，检查更新不会改变授权。");
        });
    }

    fn download(&mut self, ui: &mut Ui) {
        #[cfg(windows)]
        ui.weak("Windows 预览包未做发布者签名，不含接收组件。请保留系统安全检查。");
        #[cfg(target_os = "macos")]
        ui.weak("Mac 预览包使用临时签名，未经 Apple 公证。请保留系统安全检查。");
        let Some(offer) = self.offer.clone() else {
            return;
        };
        ui.separator();
        ui.strong(format!(
            "桌面预览 {} · {:.1} MiB",
            offer.version,
            offer.size as f64 / 1048576.
        ));
        ui.add(egui::Label::new(&offer.name).wrap());
        ui.add(egui::Label::new(format!("SHA-256  {}", offer.sha256)).wrap());
        ui.label("续传由浏览器处理。下载完成后回到这里选择 ZIP 校验，应用不会打开或安装文件。");
        ui.horizontal_wrapped(|ui| {
            if ui.button("用浏览器下载 ZIP").clicked() {
                ui.ctx().open_url(egui::OpenUrl::new_tab(offer.url.clone()));
                self.note = "已请求浏览器下载，文件尚未校验。";
            }
            if ui.button("校验已下载的 ZIP").clicked() {
                self.note = "";
                let picker = rfd::FileDialog::new().add_filter("ZIP", &["zip"]);
                if let Some(path) = picker.pick_file() {
                    self.start(ui, "正在校验所选 ZIP…", move || {
                        Reply::Verified(offer.verify(&path))
                    });
                }
            }
        });
    }

    #[cfg(windows)]
    fn components(&mut self, ui: &mut Ui, synthetic: bool) {
        if let Some(state) = &self.local {
            ui.label(&state.main);
            ui.separator();
            ui.strong("手机与 Mac 接收组件");
            ui.label(&state.receiver);
            ui.label(state.listening);
        } else {
            ui.weak("安装文件状态未知");
            ui.separator();
            ui.strong("手机与 Mac 接收组件");
            ui.weak("安装与运行状态未知");
        }
        if synthetic {
            return;
        }
        if ui
            .add_enabled(self.job.is_none(), egui::Button::new("刷新本机状态"))
            .clicked()
            || !self.probed
        {
            self.probed = true;
            self.start(ui, "正在读取本机状态…", || {
                Reply::Local(windows::Local::read())
            });
        }
    }
}
