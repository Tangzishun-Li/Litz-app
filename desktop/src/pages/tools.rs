mod channel;
mod protocol;
mod tls;

use crate::shared::Context;
use channel::Guard;
use protocol::*;
use std::{sync::mpsc, thread, time::Duration};
pub(crate) use tls::pinned;
use zeroize::{Zeroize, Zeroizing};

const KEY: &str = "tools.pc1.v1";

#[derive(Clone, Copy, PartialEq, Debug)]
enum Action {
    Pair,
    Query,
    Start,
    System,
    Tun,
    Toggle,
    Forget,
}
impl Action {
    fn title(self) -> &'static str {
        match self {
            Self::Pair => "验证并配对",
            Self::Query => "查询状态",
            Self::Start => "启动 RustDesk 服务",
            Self::System => "切到系统代理",
            Self::Tun => "切到虚拟网卡",
            Self::Toggle => "查询并切换模式",
            Self::Forget => "断开并忘记电脑",
        }
    }
    fn permitted(self, start: bool, network: bool) -> bool {
        match self {
            Self::Start => start,
            Self::System | Self::Tun | Self::Toggle => network,
            _ => true,
        }
    }
    fn perform(self, mut send: impl FnMut(Command) -> Result<Status>) -> Result<Status> {
        let cmd = match self {
            Self::Pair | Self::Query => Command::Status,
            Self::Start => Command::Start,
            Self::System => Command::System,
            Self::Tun => Command::Tun,
            Self::Toggle => send(Command::Status)?.next()?,
            Self::Forget => return Err(CANCELLED),
        };
        send(cmd)
    }
}

struct Work {
    action: Action,
    proposal: Option<Zeroizing<String>>,
    result: mpsc::Receiver<Result<Status>>,
    guard: Guard,
}
impl Drop for Work {
    fn drop(&mut self) {
        self.guard.cancel();
    }
}

#[derive(Default)]
pub struct Tools {
    input: String,
    target: Option<String>,
    loaded: bool,
    allow_start: bool,
    allow_mode: bool,
    pending: Option<Action>,
    work: Option<Work>,
    observed: Option<(Status, String)>,
    message: Option<Result<&'static str>>,
}

impl Drop for Tools {
    fn drop(&mut self) {
        self.input.zeroize();
    }
}

impl Tools {
    pub(crate) fn leave(&mut self) {
        self.pending = None;
        self.input.zeroize();
        if self.work.take().is_some() {
            self.message = Some(Err(CANCELLED));
            self.observed = None;
        }
    }
    pub fn back(&mut self) -> bool {
        self.pending.take().is_some()
    }
    pub fn deactivate(&mut self, _: &mut Context<'_>) {
        self.work = None;
        self.input.zeroize();
        self.allow_start = false;
        self.allow_mode = false;
        self.pending = None;
    }

    fn load(&mut self, cx: &Context<'_>) {
        self.loaded = true;
        self.target = cx.store.secret(KEY).map(|s| {
            let raw = Zeroizing::new(s);
            Link::parse(&raw)
                .map(|link| format!("100.•••.•••.{}", link.ip.octets()[3]))
                .unwrap_or_else(|_| "连接资料待检查".into())
        });
    }

    fn save(&mut self, cx: &mut Context<'_>, value: Option<&str>) -> Result<()> {
        let old = cx.store.secret(KEY).map(Zeroizing::new);
        cx.store
            .set_secret(KEY, value)
            .map_err(|_| "无法写入本机凭据。")?;
        if cx.store.flush().is_err() {
            let restored = cx.store.set_secret(KEY, old.as_ref().map(|s| s.as_str()));
            if restored.is_err() {
                self.loaded = false;
            }
            return Err("本机凭据未确认保存，请检查存储后重试。");
        }
        self.load(cx);
        self.allow_mode = false;
        self.allow_start = false;
        self.observed = None;
        self.input.zeroize();
        Ok(())
    }

    fn begin(&mut self, action: Action, ctx: &egui::Context, cx: &mut Context<'_>) -> Result<()> {
        if !ctx.input(|i| i.focused)
            || cx.store.is_preview()
            || self.work.is_some()
            || !cx.store.enabled("tools")
            || !action.permitted(self.allow_start, self.allow_mode)
        {
            return Err("操作已阻止，请检查当前权限。");
        }
        self.pending = None;
        self.message = None;
        if action == Action::Forget {
            self.save(cx, None)?;
            self.message = Some(Ok("已移除本机连接。电脑端授权可在助手中撤销。"));
            return Ok(());
        }
        let raw = Zeroizing::new(if action == Action::Pair {
            self.input.trim().to_owned()
        } else {
            cx.store.secret(KEY).ok_or("请先配对电脑。")?
        });
        let link = Link::parse(&raw)?;
        let (tx, result) = mpsc::sync_channel(1);
        let guard = Guard::default();
        let cancel = guard.clone();
        let ctx = ctx.clone();
        thread::Builder::new()
            .name("PC1".into())
            .spawn(move || {
                let outcome = action.perform(|cmd| channel::exchange(&link, cmd, &cancel));
                let _ = tx.send(outcome);
                ctx.request_repaint();
            })
            .map_err(|_| "无法开始请求。")?;
        self.work = Some(Work {
            action,
            proposal: (action == Action::Pair).then_some(raw),
            result,
            guard,
        });
        Ok(())
    }

    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        if !ctx.input(|i| i.focused) || !cx.store.enabled("tools") {
            self.leave();
            return;
        }
        let Some(work) = self.work.as_ref() else {
            return;
        };
        let reply = match work.result.try_recv() {
            Ok(r) => r,
            Err(mpsc::TryRecvError::Disconnected) => Err(UNKNOWN),
            Err(mpsc::TryRecvError::Empty) => {
                ctx.request_repaint_after(Duration::from_millis(250));
                return;
            }
        };
        let work = self.work.take().unwrap();
        self.observed = None;
        self.message = Some(reply.and_then(|status| {
            if let Some(raw) = work.proposal.as_ref() {
                self.save(cx, Some(raw.as_str()))?;
            }
            self.observed = Some((
                status,
                chrono::Local::now().format("%m-%d  %H:%M:%S").to_string(),
            ));
            Ok(match work.action {
                Action::Pair => "电脑身份已核对，已保存本机授权。",
                Action::Query => "状态已更新。",
                _ if status.already => "已处于指定状态。",
                _ => "操作已确认。",
            })
        }));
    }

    pub fn ui(&mut self, ui: &mut egui::Ui, cx: &mut Context<'_>) {
        if !self.loaded {
            self.load(cx);
        }
        egui::ScrollArea::vertical().id_salt("pc1").auto_shrink([false,false]).show(ui,|ui|{
            ui.heading("电脑工具");
            ui.weak("通过 Tailscale 连接自己的 Windows 电脑");
            ui.add_space(12.);
            let busy=self.work.is_some();
            let mut start=None;
            if let Some(host)=&self.target {
                card(ui,|ui|{
                    ui.horizontal_wrapped(|ui|{
                        ui.strong(host);
                        if ui.add_enabled(!busy,egui::Button::new(Action::Query.title())).clicked() {start=Some(Action::Query);}
                    });
                    if let Some((status,checked))=&self.observed {ui.weak(format!("上次查询  {checked}"));
                        ui.horizontal_wrapped(|ui|{
                            ui.label(match status.service {
                                Service::Running=>"RustDesk  运行中", Service::Stopped=>"RustDesk  已停止",
                                Service::Disabled=>"RustDesk  已禁用", Service::Missing=>"RustDesk  未登记",
                                Service::Unknown=>"RustDesk  状态未知",
                            });
                            ui.separator();
                            ui.label(match status.mode { Mode::System=>"Bettbox  系统代理",Mode::Tun=>"Bettbox  虚拟网卡", Mode::Unknown=>"Bettbox  模式未知"});
                        });
                    } else {ui.weak("仅在你发起操作时连接，当前没有已确认的状态。");}
                });
                ui.add_space(10.);
                card(ui,|ui|{
                    ui.strong("本次运行的快捷权限");
                    ui.add_enabled_ui(!busy,|ui|{
                        ui.checkbox(&mut self.allow_start,"允许启动 RustDesk 服务");
                        if self.allow_start && ui.button(Action::Start.title()).clicked(){self.pending=Some(Action::Start);}
                        ui.separator();
                        ui.checkbox(&mut self.allow_mode,"允许切换 Bettbox 网络模式");
                        if self.allow_mode {
                            ui.horizontal_wrapped(|ui|for op in [Action::System,Action::Tun,Action::Toggle] {
                                if ui.button(op.title()).clicked(){ self.pending=Some(op); }
                            });
                        }
                        if ui.button(Action::Forget.title()).clicked(){self.pending=Some(Action::Forget);}
                        self.pending=self.pending.filter(|a|a.permitted(self.allow_start,self.allow_mode));
                        if let Some(a)=self.pending {
                            ui.separator();
                            ui.label(match a{
                                Action::Forget=>"仅移除本机授权信息，其他客户端不受影响。",
                                Action::Start=>"将请求启动已有服务，无法安装或启用已禁用的服务。",
                                _=>"切换网络可能中断远程连接。请确认能重新连接到这台电脑。",
                            });
                            ui.horizontal_wrapped(|ui|{
                                if ui.button(format!("确认{}",a.title())).clicked(){ start=Some(a); }
                                if ui.button("取消").clicked(){self.pending=None;}
                            });
                        }
                    });
                });
            } else {
                card(ui,|ui|{
                    ui.strong("配对自己的电脑");
                    ui.label("在 Litz 电脑助手中为本机生成专属连接串。请勿复用手机、旧 Mac 或服务器的授权。");
                    ui.add_enabled_ui(!busy,|ui|{
                        let mut field=egui::TextEdit::singleline(&mut self.input).password(true).char_limit(193)
                            .hint_text("在此粘贴 PC1 连接串").desired_width(ui.available_width()).show(ui); field.state.clear_undoer(); field.state.store(ui.ctx(),field.response.id);
                        match Link::parse(&self.input){
                            Ok(link)=>{
                                ui.label(format!("核对地址   {}",link.ip));
                                ui.label("核对电脑助手显示的完整证书指纹");
                                for part in link.fingerprint.as_bytes().chunks(24) {
                                    ui.monospace(String::from_utf8_lossy(part).to_string());
                                }
                                if ui.button(Action::Pair.title()).clicked(){start=Some(Action::Pair);}
                            }
                            Err(msg) if !self.input.is_empty()=>{ui.label(msg);}
                            _=>{}
                        }
                        ui.weak("配对只查询状态。启动服务和改变网络模式需另行开启并确认。");
                    });
                });
            }
            ui.add_space(10.);
            if let Some(a)=start {
                if let Err(e)=self.begin(a,ui.ctx(),cx){self.message=Some(Err(e));}
            }
            if let Some(work)=&self.work {
                ui.horizontal_wrapped(|ui|{ui.spinner();ui.label(work.action.title());});
            }
            match self.message {
                Some(Ok(msg))=>{ui.label(msg);}
                Some(Err(msg))=>{ui.colored_label(ui.visuals().error_fg_color,msg);}
                None=>{}
            }
        });
    }
}

fn card(ui: &mut egui::Ui, add: impl FnOnce(&mut egui::Ui)) {
    egui::Frame::new()
        .fill(ui.visuals().extreme_bg_color)
        .corner_radius(16)
        .inner_margin(18)
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            add(ui);
        });
}

#[cfg(test)]
mod tests;
