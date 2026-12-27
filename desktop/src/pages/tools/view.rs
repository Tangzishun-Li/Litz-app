use super::{Action, Context, Link, Mode, Service, Tools};
use egui::{vec2, Align2, FontId, Rect, Stroke, StrokeKind, Ui};

impl Tools {
    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        ui.horizontal_wrapped(|ui| {
            ui.heading("电脑工具");
            #[cfg(windows)]
            {
                let local = self.host.local;
                self.host.tabs(ui);
                if local != self.host.local {
                    self.leave();
                    self.allow_start = false;
                    self.allow_mode = false;
                }
            }
        });
        crate::scroll::vertical()
            .id_salt("pc1")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                #[cfg(windows)]
                if self.host.local {
                    self.host.show(ui, cx.store.is_preview());
                    return;
                }
                if !self.loaded {
                    self.load(cx);
                }
                let mut start = None;
                // Keep the PC1 editor under the same UI namespace when resizing.
                let columns = if ui.available_width() >= 768. { 2 } else { 1 };
                ui.columns(columns, |cols| {
                    self.remote_status(&mut cols[0], &mut start);
                    self.remote_controls(&mut cols[columns - 1], cx, &mut start);
                });
                if let Some(a) = start {
                    if let Err(e) = self.begin(a, ui.ctx(), cx) {
                        self.message = Some(Err(e));
                    }
                }
                if let Some(work) = &self.work {
                    ui.horizontal_wrapped(|ui| {
                        ui.spinner();
                        ui.label(work.action.title());
                    });
                }
                match self.message {
                    Some(Ok(msg)) => {
                        ui.label(msg);
                    }
                    Some(Err(msg)) => {
                        ui.colored_label(ui.visuals().error_fg_color, msg);
                    }
                    None => {}
                }
            });
    }

    fn remote_status(&self, ui: &mut Ui, start: &mut Option<Action>) {
        let busy = self.work.is_some();
        self.channel_diagram(ui);
        ui.weak("通过 Tailscale 连接自己的 Windows 电脑");
        if self.target.is_some() {
            card(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.strong("电脑状态");
                    if ui
                        .add_enabled(!busy, egui::Button::new(Action::Query.title()))
                        .clicked()
                    {
                        *start = Some(Action::Query);
                    }
                    if let Some((_, checked)) = &self.observed {
                        ui.weak(format!("上次查询  {checked}"));
                    }
                });
                if let Some((status, _)) = &self.observed {
                    ui.horizontal_wrapped(|ui| {
                        ui.label(match status.service {
                            Service::Running => "RustDesk  运行中",
                            Service::Stopped => "RustDesk  已停止",
                            Service::Disabled => "RustDesk  已禁用",
                            Service::Missing => "RustDesk  未登记",
                            Service::Unknown => "RustDesk  状态未知",
                        });
                        ui.separator();
                        ui.label(match status.mode {
                            Mode::System => "Bettbox  系统代理",
                            Mode::Tun => "Bettbox  虚拟网卡",
                            Mode::Unknown => "Bettbox  模式未知",
                        });
                    });
                } else {
                    ui.weak("仅在你发起操作时连接，当前没有已确认的状态。");
                }
            });
        }
    }

    fn remote_controls(&mut self, ui: &mut Ui, cx: &mut Context<'_>, start: &mut Option<Action>) {
        let busy = self.work.is_some();
        if self.target.is_some() {
            card(ui, |ui| self.permissions(ui, busy, start));
        } else {
            card(ui, |ui| {
                ui.strong("配对自己的电脑");
                ui.label("请在 Litz 电脑助手中为本机单独生成连接串。");
                ui.add_enabled_ui(!busy, |ui| {
                    let mut field = egui::TextEdit::singleline(&mut self.input)
                        .password(true)
                        .char_limit(193)
                        .id_salt("pc1-pair")
                        .margin(egui::Margin::symmetric(12, 9))
                        .hint_text("在此粘贴 PC1 连接串")
                        .desired_width(ui.available_width())
                        .show(ui);
                    field.state.clear_undoer();
                    field.state.store(ui.ctx(), field.response.id);
                    match Link::parse(&self.input) {
                        Ok(link) => {
                            ui.label(format!("核对地址   {}", link.ip));
                            ui.label("核对电脑助手显示的完整证书指纹");
                            for part in link.fingerprint.as_bytes().chunks(24) {
                                ui.monospace(String::from_utf8_lossy(part).to_string());
                            }
                            if ui.button(Action::Pair.title()).clicked() {
                                *start = Some(Action::Pair);
                            }
                        }
                        Err(msg) if !self.input.is_empty() => {
                            ui.label(msg);
                        }
                        _ => {}
                    }
                    ui.weak("配对只查询状态。启动服务和改变网络模式需另行开启并确认。");
                });
            });
            if cx.store.enabled("devices") {
                ui.horizontal_wrapped(|ui| {
                    ui.label("用的是手机「连接 Mac 或 Windows」里的配对码？");
                    if ui.link("去设备监控，连接只读服务").clicked() {
                        cx.navigate = Some("devices".into());
                    }
                });
            }
        }
    }

    fn permissions(&mut self, ui: &mut Ui, busy: bool, start: &mut Option<Action>) {
        ui.strong("本次运行的快捷权限");
        ui.add_enabled_ui(!busy, |ui| {
            ui.checkbox(&mut self.allow_start, "允许启动 RustDesk 服务");
            if self.allow_start && ui.button(Action::Start.title()).clicked() {
                self.pending = Some(Action::Start);
            }
            ui.separator();
            ui.checkbox(&mut self.allow_mode, "允许切换 Bettbox 网络模式");
            if self.allow_mode {
                ui.horizontal_wrapped(|ui| {
                    for op in [Action::System, Action::Tun, Action::Toggle] {
                        if ui.button(op.title()).clicked() {
                            self.pending = Some(op);
                        }
                    }
                });
            }
            if ui.button(Action::Forget.title()).clicked() {
                self.pending = Some(Action::Forget);
            }
            self.pending = self
                .pending
                .filter(|a| a.permitted(self.allow_start, self.allow_mode));
            if let Some(a) = self.pending {
                ui.separator();
                ui.label(match a {
                    Action::Forget => "仅移除本机授权信息，其他客户端不受影响。",
                    Action::Start => "将请求启动已有服务，无法安装或启用已禁用的服务。",
                    _ => "切换网络可能中断远程连接。请确认能重新连接到这台电脑。",
                });
                ui.horizontal_wrapped(|ui| {
                    if ui.button(format!("确认{}", a.title())).clicked() {
                        *start = Some(a);
                    }
                    if ui.button("取消").clicked() {
                        self.pending = None;
                    }
                });
            }
        });
    }

    fn channel_diagram(&self, ui: &mut Ui) {
        let w = ui.available_width();
        let tint = ui.visuals().hyperlink_color;
        let quiet = ui.visuals().weak_text_color();
        let target = self.target.as_deref().unwrap_or("Windows 助手");
        let state = if self.work.is_some() {
            "请求中"
        } else if self.target.is_some() {
            "已配对"
        } else {
            "未配对"
        };
        if w < 340. {
            ui.horizontal_wrapped(|ui| {
                ui.strong(target);
                ui.colored_label(tint, state);
                ui.weak("PC1  ·  TLS");
            });
            return;
        }
        let (area, response) = ui.allocate_exact_size(vec2(w, 128.), egui::Sense::hover());
        response.widget_info(|| {
            egui::WidgetInfo::labeled(
                egui::WidgetType::Label,
                true,
                format!("本机与电脑助手{state}"),
            )
        });
        let p = ui.painter();
        p.rect(
            area,
            10,
            ui.visuals().window_fill.lerp_to_gamma(tint, 0.06),
            ui.visuals().window_stroke,
            StrokeKind::Inside,
        );
        let a = area.center() - vec2((w * 0.30).min(244.), 14.);
        let b = area.center() + vec2((w * 0.30).min(244.), -14.);
        let stroke = Stroke::new(2.0f32, tint);
        for (pos, label) in [(a, "这台电脑"), (b, target)] {
            p.circle_filled(pos, 32., tint.gamma_multiply(0.10));
            p.rect(
                Rect::from_center_size(pos, vec2(48., 31.)),
                4,
                ui.visuals().window_fill,
                stroke,
                StrokeKind::Inside,
            );
            p.line_segment([pos + vec2(-15., -6.), pos + vec2(2., -6.)], stroke);
            p.line_segment([pos + vec2(-15., 1.), pos + vec2(14., 1.)], (1.5, quiet));
            p.line_segment([pos + vec2(-15., 7.), pos + vec2(-2., 7.)], (1.5, quiet));
            p.text(
                pos + vec2(0., 40.),
                Align2::CENTER_CENTER,
                label,
                FontId::proportional(15.),
                ui.visuals().text_color(),
            );
        }
        p.line_segment([a + vec2(-27., 19.), a + vec2(27., 19.)], stroke);
        p.line_segment([b + vec2(0., 15.), b + vec2(0., 22.)], stroke);
        p.line_segment([b + vec2(-13., 22.), b + vec2(13., 22.)], stroke);
        let n = ((b.x - a.x - 90.) / 11.).max(3.) as i32;
        for i in 0..=n {
            let x = (b.x - a.x - 80.) * i as f32 / n as f32;
            p.circle_filled(
                a + vec2(40. + x, 0.),
                1.7,
                if self.target.is_some() { tint } else { quiet },
            );
        }
        p.text(
            area.center() - vec2(0., 35.),
            Align2::CENTER_CENTER,
            "PC1  ·  TLS",
            FontId::proportional(13.),
            quiet,
        );
        p.text(
            area.center() + vec2(0., 9.),
            Align2::CENTER_CENTER,
            state,
            FontId::proportional(15.),
            tint,
        );
    }
}

fn card(ui: &mut Ui, add: impl FnOnce(&mut Ui)) {
    egui::Frame::new()
        .fill(ui.visuals().window_fill)
        .stroke(ui.visuals().window_stroke)
        .corner_radius(10)
        .inner_margin(14)
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            add(ui);
        });
}
