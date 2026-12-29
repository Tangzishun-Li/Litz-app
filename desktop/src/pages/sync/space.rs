//! Group existing grants by source. Only a normalized HTTPS origin crosses from
//! the desktop reader into pairing. A matching address is not proof of identity.
use super::{engine, schema, wire, Grants, Store, SyncPage};
use egui::{RichText, Ui};

const GROUPS: [(&str, &str); 4] = [
    ("books", "书房"),
    ("music", "音乐"),
    ("feeds", "RSS 阅读"),
    ("interests", "兴趣馆"),
];

fn choices(store: &Store) -> Grants {
    let mut out = Grants::new();
    for (module, _) in GROUPS {
        let Some(scope) = engine::scope(store, module) else {
            continue;
        };
        for (kind, key, _) in schema::KINDS {
            if module == key {
                out.insert(kind.to_owned(), scope.clone());
            }
        }
    }
    out
}

impl SyncPage {
    // A changed destination must never carry an invitation filled for another server.
    fn suggest_root(&mut self, origin: &str) {
        if self.session.is_some()
            || self.job.is_some()
            || !self.root.trim().is_empty()
            || !self.initial_input.trim().is_empty()
            || !self.code.trim().is_empty()
            || !self.key.is_empty()
        {
            return;
        }
        if let Ok(url) = wire::endpoint(origin) {
            self.root = url;
            self.saved = false;
        }
    }

    pub(super) fn server_overview(
        &mut self,
        ui: &mut Ui,
        store: &Store,
        navigate: &mut Option<String>,
    ) {
        if self.session.is_none() && ui.available_width() >= 790. {
            ui.horizontal_top(|ui| {
                let width = (ui.available_width() * 0.31).min(352.);
                let (rect, _) =
                    ui.allocate_exact_size(egui::vec2(width, width / 2.25), egui::Sense::hover());
                crate::desktop_ui::art(ui, rect, crate::desktop_ui::Scene::Rail, 10);
                ui.vertical(|ui| self.connection_info(ui, store, navigate));
            });
        } else {
            self.connection_info(ui, store, navigate);
        }
    }

    fn connection_info(&mut self, ui: &mut Ui, store: &Store, navigate: &mut Option<String>) {
        let origin = crate::pages::devices::read_origin(store);
        let sync_root = self.session.as_ref().map(|s| s.root.as_str());
        let same_origin = origin
            .as_deref()
            .and_then(|host| wire::endpoint(host).ok())
            .is_some_and(|root| Some(root.as_str()) == sync_root);
        let title = if self.session.is_some() {
            "我的服务器"
        } else {
            "连接与授权"
        };
        super::card(ui, title, |ui| {
            if let Some(s) = &self.session {
                ui.horizontal_wrapped(|ui| {
                    ui.label(if s.owner {
                        "管理设备"
                    } else {
                        "成员设备"
                    });
                    ui.label(RichText::new(&s.root).strong());
                    ui.weak(format!(
                        "已启用 {} / {} 项",
                        self.active.len(),
                        schema::KINDS.len()
                    ));
                });
                // One tick per granted and active content type. The domains
                // keep their order when an account or module becomes unavailable.
                ui.horizontal_wrapped(|ui| {
                    for (kind, _, label) in schema::KINDS {
                        let active = self.active.contains_key(kind);
                        let color = if active {
                            ui.visuals().hyperlink_color
                        } else {
                            ui.visuals().weak_text_color()
                        };
                        let (bar, response) =
                            ui.allocate_exact_size(egui::vec2(20., 7.), egui::Sense::hover());
                        ui.painter().rect_filled(
                            bar,
                            3,
                            if active {
                                color
                            } else {
                                color.gamma_multiply(0.18)
                            },
                        );
                        response.on_hover_text(format!(
                            "{label} · {}",
                            if active { "已启用" } else { "未启用" }
                        ));
                    }
                });
            }
            let note = match (&origin, &self.session) {
                (None, _) if !store.enabled("devices") => {
                    "设备监控已关闭。不会使用它的地址或权限。"
                }
                (None, _) => "尚未配置只读连接。可在设备监控中使用手机配对。",
                (Some(_), None) => {
                    "这台电脑已有只读连接。若同步也在同一台服务器，可沿用地址，再输入同步邀请。"
                }
                (Some(_), Some(_)) if same_origin => {
                    "同步和只读服务使用同一地址，分别授权。可见数据由服务器决定。"
                }
                _ => "同步和只读服务使用不同地址。原有连接均已保留。",
            };
            ui.label(note);
            ui.horizontal_wrapped(|ui| {
                if let Some(host) = origin.as_deref().filter(|_| self.session.is_none()) {
                    if self.root.is_empty()
                        && self.initial_input.is_empty()
                        && self.key.is_empty()
                        && self.code.is_empty()
                        && self.job.is_none()
                        && !store.is_preview()
                        && wire::endpoint(host).is_ok()
                        && ui.button("沿用服务器地址").on_hover_text(host).clicked()
                    {
                        self.suggest_root(host);
                    }
                }
                for (module, label) in [
                    ("devices", "设备监控"),
                    ("ai", "AI 订阅"),
                    ("nodes", "节点管理"),
                ] {
                    if ui
                        .add_enabled(store.enabled(module), egui::Button::new(label))
                        .clicked()
                    {
                        *navigate = Some(module.into());
                    }
                }
            });
            ui.weak("监控、额度和用量由对应服务提供。同步不包含凭据或节点配置。");
        });
    }

    pub(super) fn content_groups(&mut self, ui: &mut Ui, store: &Store) {
        let all = choices(store);
        let allowed: Option<std::collections::BTreeSet<String>> = self
            .session
            .as_ref()
            .and_then(|session| session.grants.as_ref())
            .map(|grants| grants.iter().cloned().collect());
        let server_allows = |kind: &str| allowed.as_ref().map_or(true, |set| set.contains(kind));
        let available: Grants = all
            .iter()
            .filter(|(kind, _)| server_allows(kind))
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect();
        // Paused sync does not run the scheduler's scope cleanup. Never apply
        // a hidden selection from a different account, even after Undo.
        let current = |draft: &mut Grants| draft.retain(|k, v| available.get(k) == Some(v));
        current(&mut self.staged);
        let mut previous = self.settings.grants.clone();
        current(&mut previous);
        ui.horizontal_wrapped(|ui| {
            if ui
                .add_enabled(!available.is_empty(), egui::Button::new("勾选全部可用项"))
                .clicked()
            {
                self.staged = available.clone();
            }
            if ui
                .add_enabled(!self.staged.is_empty(), egui::Button::new("取消勾选"))
                .clicked()
            {
                self.staged.clear();
            }
            if self.staged != previous && ui.button("撤回更改").clicked() {
                self.staged = previous;
            }
        });
        let mut draw_group = |ui: &mut Ui, (module, name): (&str, &str)| {
            ui.separator();
            ui.horizontal_wrapped(|ui| {
                ui.label(
                    RichText::new(name)
                        .color(ui.visuals().hyperlink_color)
                        .strong(),
                );
                for (kind, key, label) in schema::KINDS {
                    if key != module {
                        continue;
                    }
                    let scope = all.get(kind);
                    let granted = server_allows(kind);
                    let available_here = scope.is_some() && granted;
                    let mut checked = available_here && self.staged.get(kind) == scope;
                    if ui
                        .add_enabled(available_here, egui::Checkbox::new(&mut checked, label))
                        .changed()
                    {
                        if let Some(scope) = scope.filter(|_| checked && granted) {
                            self.staged.insert(kind.into(), scope.clone());
                        } else {
                            self.staged.remove(kind);
                        }
                    }
                    if !granted {
                        ui.weak("（未获服务端授权）");
                    } else if scope.is_none() {
                        ui.weak("（本机不可用）");
                    }
                }
            });
            if !store.enabled(module) {
                ui.weak("模块已关闭");
            } else if !schema::KINDS
                .iter()
                .any(|&(k, m, _)| m == module && available.contains_key(k))
            {
                if schema::KINDS
                    .iter()
                    .any(|&(k, m, _)| m == module && all.contains_key(k))
                {
                    ui.weak("当前设备未获此模块的同步授权");
                } else {
                    ui.weak("请先打开此模块并选择账号");
                }
            } else if module == "books" {
                let n = store
                    .get::<Vec<String>>("books.sync.ids.v1")
                    .unwrap_or_default()
                    .len();
                ui.weak(format!(
                    "本机允许同步的书目 {n} 本。书架和阅读位置不含原书文件。"
                ));
            }
        };
        if ui.available_width() >= 884. {
            for pair in GROUPS.chunks_exact(2) {
                ui.columns(2, |columns| {
                    for (column, group) in columns.iter_mut().zip(pair) {
                        draw_group(column, *group);
                    }
                });
            }
        } else {
            for group in GROUPS {
                draw_group(ui, group);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn selecting_a_server_only_prefills_clean_pairing_forms() {
        let mut store = Store::memory();
        let mut page = SyncPage::default();
        let origin = "https://reader.example.org:8443";
        let token = "T".repeat(43);
        assert!(crate::pages::devices::read_origin(&store).is_none());
        crate::pages::devices::set_read_for_test(&mut store, origin, Some(&token));
        let host = crate::pages::devices::read_origin(&store).unwrap();
        assert_eq!(host, origin);
        page.suggest_root(&host);
        assert_eq!(page.root, format!("{origin}/litz-sync/v1/"));
        assert!(page.job.is_none() && page.session.is_none() && page.key.is_empty() && !page.saved);
        assert!(store.secret(super::super::SECRET).is_none());
        page.suggest_root("https://other.example.org");
        assert!(page.root.starts_with(origin));
        page.root.clear();
        page.code = "previous-invite".into();
        page.suggest_root(&host);
        assert!(page.root.is_empty());
        page.code.clear();
        page.suggest_root("https://reader.example.org/?code=bad");
        assert!(page.root.is_empty());
        store.put("shell.disabled.v1", &vec!["devices"]).unwrap();
        assert!(crate::pages::devices::read_origin(&store).is_none());
    }

    #[test]
    fn paused_scope_change_cannot_reactivate_a_hidden_draft() {
        let mut store = Store::memory();
        store.put("feeds.sync.scope.v1", &"a".repeat(64)).unwrap();
        let mut page = SyncPage::default();
        page.settings.grants = choices(&store);
        page.staged = page.settings.grants.clone();
        store.put("feeds.sync.scope.v1", &"b".repeat(64)).unwrap();
        store.put("shell.disabled.v1", &vec!["music"]).unwrap();
        let ctx = egui::Context::default();
        for w in [360., 1080.] {
            let input = egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::vec2(w, 650.),
                )),
                ..Default::default()
            };
            let _ = ctx.run(input, |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| {
                    page.content_groups(ui, &store);
                    assert!(ui.min_rect().right() <= w + 1.);
                });
            });
            assert_eq!(page.staged.len(), 2);
            assert!(page.staged.contains_key("book") && page.staged.contains_key("position"));
            assert!(!page.settings.running && page.job.is_none());
            assert_eq!(page.settings.grants.len(), 8);
        }
    }

    #[test]
    fn bulk_selection_does_not_activate_unavailable_or_changed_accounts() {
        let mut store = Store::memory();
        let mut page = SyncPage::default();
        assert_eq!(choices(&store).len(), 6);
        store.put("feeds.sync.scope.v1", &"a".repeat(64)).unwrap();
        store
            .put("interests.sync.scope.v1", &"b".repeat(64))
            .unwrap();
        page.staged = choices(&store);
        assert_eq!(page.staged.len(), schema::KINDS.len());
        assert!(page.settings.grants.is_empty() && !page.settings.running);
        page.settings.grants = page.staged.clone();
        page.settings.running = true;
        store.put("feeds.sync.scope.v1", &"c".repeat(64)).unwrap();
        store.put("shell.disabled.v1", &vec!["books"]).unwrap();
        let active = page.settings.active(&store);
        assert_eq!(active.len(), 5);
        assert!(!active.contains_key("read") && !active.contains_key("book"));
        assert!(active.contains_key("interest") && active.contains_key("playlist"));
        assert!(!active.contains_key("devices") && !active.contains_key("nodes"));
    }

    #[test]
    fn content_groups_only_offer_server_granted_daily_kinds() {
        let mut store = Store::memory();
        store.put("feeds.sync.scope.v1", &"a".repeat(64)).unwrap();
        store
            .put("interests.sync.scope.v1", &"b".repeat(64))
            .unwrap();
        let all = choices(&store);
        assert_eq!(all.len(), schema::KINDS.len());
        let mut page = SyncPage {
            session: Some(wire::Session {
                root: "https://sync.example.invalid/litz-sync/v1/".into(),
                token: "A".repeat(43),
                vault: "01".repeat(16),
                device: "ab".repeat(8),
                owner: false,
                secret: wire::new_secret().unwrap(),
                grants: Some(vec!["read".into()]),
            }),
            ..Default::default()
        };
        page.staged = all.clone();
        page.settings.grants = all;
        let ctx = egui::Context::default();
        for w in [360., 1080.] {
            let input = egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::vec2(w, 900.),
                )),
                ..Default::default()
            };
            let out = ctx.run(input, |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| {
                    page.content_groups(ui, &store);
                    assert!(ui.min_rect().right() <= w + 1.);
                });
            });
            assert_eq!(
                page.staged.keys().map(String::as_str).collect::<Vec<_>>(),
                vec!["read"]
            );
            assert_eq!(page.settings.grants.len(), schema::KINDS.len());
            let text = out
                .shapes
                .into_iter()
                .filter_map(|shape| match shape.shape {
                    egui::Shape::Text(text) => Some(text.galley.text().to_owned()),
                    _ => None,
                })
                .collect::<Vec<_>>()
                .join("\n");
            assert!(text.contains("未获服务端授权"));
            assert!(text.contains("当前设备未获此模块的同步授权"));
        }
    }
}
