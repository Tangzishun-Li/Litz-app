//! An explicit connection window. A background device tick must never create,
//! poll or redeem a QR. Leaving the window drops its private reply channel.
use super::*;
use egui::{vec2, Label, Pos2, Rect, Sense, Vec2};
use session::{Card, Event, Session};
use zeroize::Zeroize;

mod session;
mod wire;

#[derive(Default)]
pub(super) struct Window {
    start: bool,
    session: Option<Session>,
    issue: Option<&'static str>,
}

enum Choice {
    Close,
    Manual,
    Accept(Credentials, gateway::Access),
}

impl Form {
    pub(super) fn connect(
        read: Option<&Credentials>,
        agent: Option<&Credentials>,
        report: Option<&Report>,
    ) -> Self {
        let mut form = read
            .map(|key| Self::replacement(key, report))
            .unwrap_or_default();
        // Only an authenticated desktop gateway may suggest the server.
        // Never reuse the collector's token or an unrelated service address.
        if let Some(keys) = read.or(agent).filter(|keys| keys.checked().is_ok()) {
            form.address = keys.address().to_owned();
        }
        form.scan = Some(Window {
            start: !form.address.is_empty(),
            ..Default::default()
        });
        form
    }

    pub(super) fn switch_to_scan(&mut self) {
        self.input.zeroize();
        self.mode = Mode::Pair;
        self.confirm = None;
        self.allow_replacement = false;
        self.error = None;
        self.discard_foreign_suggestion();
        self.scan = Some(Window {
            start: gateway::origin(&self.address).is_ok(),
            ..Default::default()
        });
    }
}

impl Devices {
    pub(super) fn scanning(&self) -> bool {
        self.form.as_ref().is_some_and(|form| form.scan.is_some())
    }

    pub(super) fn scan_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        if self.blocked || self.work.is_some() {
            self.form = None;
            return;
        }
        let Some(form) = self.form.as_mut() else {
            return;
        };
        let Some(window) = form.scan.as_mut() else {
            return;
        };
        let replace = self.read.is_some();
        let mut choice = None;
        page(ui, "desktop-device-scan", |ui| {
            ui.vertical_centered(|ui| {
                ui.set_width(ui.available_width().min(434.));
                tile(ui, |ui| {
                    choice = window.show(ui, cx.store, &mut form.address, replace);
                });
            });
        });
        form.discard_foreign_suggestion();
        match choice {
            Some(Choice::Close) => self.form = None,
            Some(Choice::Manual) => form.scan = None,
            Some(Choice::Accept(keys, access)) => {
                let count = access.grants.len();
                self.pairing = true;
                let result = self.complete(
                    ui.ctx(),
                    cx,
                    Ok(Outcome::Connected(keys, None, Some(access))),
                );
                if result.is_ok() {
                    self.problem = None;
                    cx.notice = Some(if count == 0 {
                        "已连接 · 仅可逐本申请书籍".into()
                    } else {
                        format!("已连接 · {count} 项只读权限")
                    });
                } else if let Some(scan) = self.form.as_mut().and_then(|form| form.scan.as_mut()) {
                    scan.stop("未能保存连接，请先在手机核对设备授权");
                }
            }
            None => {}
        }
        if !self.scanning() {
            ui.ctx().request_repaint();
        }
    }
}

impl Window {
    fn stop(&mut self, issue: &'static str) {
        self.session = None;
        self.start = false;
        self.issue = Some(issue);
    }

    fn start(
        &mut self,
        ctx: &egui::Context,
        store: &mut Store,
        address: &mut String,
    ) -> Result<()> {
        if store.is_preview() {
            return Err("界面预览不连接真实服务");
        }
        let origin = gateway::origin(address)?;
        store.flush().map_err(|_| SAVE_ERROR)?;
        *address = origin.clone();
        self.session = Some(Session::start(ctx, origin)?);
        self.issue = None;
        Ok(())
    }

    fn advance(&mut self, now: Instant) -> Result<Option<Choice>> {
        let Some(attempt) = &mut self.session else {
            return Ok(None);
        };
        match attempt.advance(now)? {
            Some(Event::Approved(receipt, _)) => {
                let (keys, access) = receipt.authorize(&attempt.origin)?;
                self.session = None;
                return Ok(Some(Choice::Accept(keys, access)));
            }
            Some(Event::Expired | Event::Cancelled) => {
                self.session = None;
                self.start = true;
            }
            Some(Event::Denied) => self.stop("手机已拒绝连接"),
            Some(_) => return Err("扫码状态异常，请重试"),
            None => {}
        }
        Ok(None)
    }

    fn show(
        &mut self,
        ui: &mut Ui,
        store: &mut Store,
        address: &mut String,
        replace: bool,
    ) -> Option<Choice> {
        let now = Instant::now();
        let mut visible = ui.is_enabled()
            && !ui
                .input(|i| i.viewport().minimized == Some(true) || i.viewport().close_requested())
            && !ui.ctx().memory(|m| m.top_modal_layer().is_some());
        if self.session.as_ref().is_some_and(|s| s.origin != *address) {
            *self = Self::default();
        }
        if visible && std::mem::take(&mut self.start) {
            if let Err(message) = self.start(ui.ctx(), store, address) {
                self.stop(message);
            }
        }
        title(
            ui,
            if replace {
                "更换授权"
            } else {
                "连接设备"
            },
        );
        if replace {
            muted(ui, "成功后替换这台电脑的只读连接");
        }
        let mut edit = false;
        if let Some(attempt) = &mut self.session {
            ui.add(Label::new(RichText::new(&attempt.origin).size(14.)).wrap());
            if let Some(card) = attempt.card.as_ref().filter(|card| now < card.end) {
                if card.scanned {
                    ui.label(
                        RichText::new("已扫码，请在手机确认")
                            .strong()
                            .color(accent(ui)),
                    );
                } else {
                    ui.label("打开手机「连接设备」扫码");
                }
                visible &= paint(ui, card);
                ui.add(
                    Label::new(
                        RichText::new(format!("核对码  {}", card.check))
                            .size(21.)
                            .strong(),
                    )
                    .selectable(false),
                );
                let secs = card.end.saturating_duration_since(now).as_secs_f32().ceil() as u32;
                let countdown = if card.scanned {
                    format!("{secs} 秒后过期 · 可在手机查看已授权设备")
                } else {
                    format!("{secs} 秒后过期")
                };
                muted(ui, countdown);
                if ui.link("换一张").clicked() {
                    attempt.replace();
                }
            } else {
                ui.spinner();
                muted(
                    ui,
                    if attempt.replacing {
                        "正在撤销旧码…"
                    } else if attempt.card.is_some() {
                        "正在核对授权…"
                    } else {
                        "正在获取二维码…"
                    },
                );
            }
            edit = ui.link("更改服务器").clicked();
        } else {
            ui.label("填写手机绑定的 HTTPS 服务器地址");
            field(ui, address, "https://…", 1024, false);
            if let Some(issue) = self.issue {
                error(ui, issue);
            }
            if primary(
                ui,
                if self.issue.is_some() {
                    "重新申请"
                } else {
                    "显示二维码"
                },
            ) {
                self.start = true;
                ui.ctx().request_repaint();
            }
        }
        ui.separator();
        let mut choice = None;
        ui.columns(2, |cols| {
            cols[0].vertical_centered(|ui| {
                if ui.link("手动配对").clicked() {
                    choice = Some(Choice::Manual);
                }
            });
            cols[1].vertical_centered(|ui| {
                if ui.link("取消").clicked() {
                    choice = Some(Choice::Close);
                }
            });
        });
        // Handle user actions before receiving this frame's network result.
        if choice.is_some() || edit {
            *self = Self::default();
            ui.ctx().request_repaint();
            return choice;
        }
        if !visible {
            if let Some(attempt) = &mut self.session {
                attempt.pause();
            }
        } else if self.session.is_some() {
            ui.ctx().request_repaint_after(Duration::from_millis(250));
            match self.advance(now) {
                Ok(action) => return action,
                Err(message) => self.stop(message),
            }
        }
        None
    }
}

// A four-module quiet zone on all sides, snapped to physical pixels. The
// black/white mesh is independent of the desktop's current theme and zoom.
fn module_size(n: usize, width: f32, height: f32, scale: f32) -> f32 {
    let available = width.min(height - 8.).min(228.);
    (available * scale / (n + 8) as f32).floor().max(1.) / scale
}

fn paint(ui: &mut Ui, card: &Card) -> bool {
    let n = card.code.width();
    let scale = ui.ctx().pixels_per_point();
    let unit = module_size(n, ui.available_width(), ui.clip_rect().height(), scale);
    let side = (n + 8) as f32 * unit;
    let (rect, hit) = ui.allocate_exact_size(Vec2::splat(side), Sense::hover());
    hit.widget_info(|| {
        egui::WidgetInfo::labeled(egui::WidgetType::Image, hit.enabled(), "设备连接二维码")
    });
    let start = Pos2::new(
        (rect.left() * scale).round() / scale,
        (rect.top() * scale).round() / scale,
    );
    let mut mesh = egui::Mesh::default();
    mesh.add_colored_rect(
        Rect::from_min_size(start, Vec2::splat(side)),
        Color32::WHITE,
    );
    for y in 0..n {
        for x in 0..n {
            if card.code[(x, y)] == qrcode::Color::Dark {
                let min = start + vec2((x + 4) as f32, (y + 4) as f32) * unit;
                mesh.add_colored_rect(Rect::from_min_size(min, Vec2::splat(unit)), Color32::BLACK);
            }
        }
    }
    ui.painter().add(egui::Shape::mesh(mesh));
    ui.is_rect_visible(rect)
}

#[cfg(test)]
mod checks {
    use super::*;
    use serde_json::json;

    #[test]
    fn explicit_entry_prefills_only_a_validated_origin_and_exit_keeps_the_binding() {
        let mut store = Store::memory();
        let mut cx = tests::context(&mut store);
        let ctx = tests::ui_context();
        let mut devices = Devices {
            form: Some(Form::connect(None, None, None)),
            ..Default::default()
        };
        for width in [330., 660.] {
            tests::layout(&ctx, width, |ui| devices.ui(ui, &mut cx));
        }
        let form = devices.form.as_ref().unwrap();
        assert!(form.address.is_empty() && form.scan.as_ref().unwrap().session.is_none());
        assert!(devices.back() && !devices.scanning());
        let origin = "https://gateway.example.invalid";
        let agent = Credentials::Agent {
            origin: origin.into(),
            token: "b".repeat(64),
        };
        let suggested = Form::connect(None, Some(&agent), None);
        assert_eq!(suggested.address, origin);
        assert!(suggested.input.is_empty() && suggested.scan.unwrap().start);
        devices.read = Some(Credentials::Read {
            origin: origin.into(),
            token: "r".repeat(43),
        });
        devices.form = Some(Form::connect(devices.read.as_ref(), None, None));
        assert!(devices.pairing());
        devices.leave_gateway();
        assert!(!devices.scanning() && devices.form.is_none());
        assert_eq!(devices.read.as_ref().unwrap().address(), origin);
        assert!(cx.store.pending().is_empty());
    }

    #[test]
    fn scoped_receipt_survives_restart_before_any_snapshot() {
        let mut store = Store::memory();
        let keys = Credentials::Read {
            origin: "https://device.example.invalid".into(),
            token: "z".repeat(43),
        };
        let access = gateway::Access {
            device: "a".repeat(16),
            grants: vec!["monitor".into()],
        };
        store
            .install(|draft| {
                draft.set_secret(READ_KEY, Some(&serde_json::to_string(&keys).unwrap()))?;
                Insights::stage_access(draft, &keys, Some(access))
            })
            .unwrap();
        let mut restored = Devices::default();
        restored.restore(&mut store).unwrap();
        restored.insights.restore(&store, restored.read.as_ref());
        let mut report: Report = serde_json::from_value(json!({
            "version":1, "generatedAt":now(), "device":"a".repeat(16), "grants":["monitor"],
        }))
        .unwrap();
        assert!(restored.insights.accepts(&report));
        report.grants = Some(vec!["usage".into()]);
        assert!(!restored.insights.accepts(&report));
        report.device = None;
        report.grants = None;
        assert!(!restored.insights.accepts(&report));
    }

    #[test]
    fn the_whole_code_and_quiet_zone_fit_even_with_a_short_viewport() {
        for (width, height, scale) in [(320., 188., 1.4), (180., 580., 1.25), (480., 680., 2.)] {
            let cell = module_size(33, width, height, scale);
            let side = cell * 41.;
            assert!(side <= width && side <= height - 8.);
            assert!((cell * scale - (cell * scale).round()).abs() < 0.001);
        }
    }
}
