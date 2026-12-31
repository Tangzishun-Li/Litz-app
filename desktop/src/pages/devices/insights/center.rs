use super::*;
const HOST_CHOICES: [&str; 6] = ["seoul", "gz", "ca", "tw", "west", "nas"];
fn load(m: &Machine) -> String {
    if m.id == "ca" {
        value(m.load, "%")
    } else {
        m.load
            .map_or_else(|| "未记录".into(), |v| format!("{v:.2}×/核"))
    }
}
pub(super) fn capacity(m: &Machine) -> String {
    match (m.total, m.free) {
        (Some(t), Some(f)) if t > 0 && f <= t => format!(
            "可用 {}  /  {}  ·  已用 {:.1}%",
            size(Some(f)),
            size(Some(t)),
            (t - f) as f64 * 100. / t as f64
        ),
        _ => "容量未记录".into(),
    }
}
pub(super) fn count(v: Option<u64>) -> String {
    v.map_or_else(|| "未记录".into(), |n| n.to_string())
}
pub(super) fn backup_time(value: Option<i64>, checked: i64, collected: Option<i64>) -> String {
    let Some(at) = value else {
        return "未记录".into();
    };
    if at > checked {
        return "晚于巡检".into();
    }
    if valid_time(at) && collected.is_some_and(|t| at < t && t <= checked) {
        return format!("{} · 早于采集", stamp(at));
    }
    time(value)
}

pub(super) fn backup_status(b: &Backup) -> String {
    if b.failed {
        "失败".into()
    } else if b.pending > 0 {
        format!("待传 {}", b.pending)
    } else if b.empty && b.mode == "book" {
        "尚无归档".into()
    } else if b.empty {
        "暂无新增".into()
    } else if b.versions > 0 {
        format!("{} 个版本", b.versions)
    } else {
        "未记录".into()
    }
}

pub(super) fn backup_warnings(r: &Check, events: &[Event]) -> Vec<String> {
    // A source can have several issues and corresponding open events. Count it once.
    let backup_issue = |code: &str| matches!(code, "backup_failed" | "backup_late");
    let host_alerts = events
        .iter()
        .filter(|e| e.active() && e.group.is_none() && e.service.is_none());
    let sources = HOSTS
        .into_iter()
        .filter(|&id| id != "nas")
        .filter(|&id| {
            r.hosts
                .iter()
                .any(|m| m.id == id && m.issues.iter().any(|i| backup_issue(i)))
                || host_alerts
                    .clone()
                    .any(|e| e.host == id && backup_issue(&e.code))
        })
        .count();
    let mut warnings = Vec::new();
    if sources > 0 {
        warnings.push(format!("来源异常 {sources} 台"));
    }
    let nas_issue = r
        .hosts
        .iter()
        .any(|m| m.id == "nas" && !m.issues.is_empty());
    if nas_issue || host_alerts.clone().any(|e| e.host == "nas") {
        warnings.push("存储端需检查".into());
    }
    warnings
}

fn backup_alerts(b: &Backup, s: &Summary) -> Vec<&'static str> {
    let mut notes = Vec::new();
    // v1 alerts belong to a host and group, not to a particular job or archive.
    let active = |code: &str, group: Option<&str>| {
        s.events.iter().any(|e| {
            e.active() && e.host == b.host && e.code == code && e.group.as_deref() == group
        })
    };
    if active("backup_late", Some(&b.group)) {
        notes.push("组内逾期");
    }
    if !b.failed && active("backup_failed", Some(&b.group)) {
        notes.push("组内失败");
    }
    let source = s
        .latest
        .as_ref()
        .and_then(|r| r.hosts.iter().find(|m| m.id == b.host));
    if active("offline", None)
        || source.is_some_and(|m| !m.reachable || m.issues.iter().any(|i| i == "offline"))
    {
        notes.push("来源离线");
    } else if source.is_none() {
        notes.push("来源未记录");
    }
    notes
}

pub(super) fn needs_attention(b: &Backup, s: &Summary) -> bool {
    b.failed || b.pending > 0 || (b.empty && b.mode == "book") || !backup_alerts(b, s).is_empty()
}

pub(super) fn backup_notes(
    b: &Backup,
    s: &Summary,
    elapsed: i64,
    cached: bool,
) -> Vec<&'static str> {
    let mut notes = backup_alerts(b, s);
    if s.stale(elapsed) {
        notes.push("巡检过期");
    } else if cached {
        notes.push("缓存记录");
    }
    notes
}

fn nas_card(ui: &mut Ui, check: &Check) -> bool {
    let mut open = false;
    if let Some(m) = check.hosts.iter().find(|m| m.id == "nas") {
        tile(ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                mark_icon(ui, Mark::Server, accent(ui));
                sub(ui, "飞牛 NAS");
                ui.colored_label(
                    if m.reachable { accent(ui) } else { warn(ui) },
                    if m.reachable {
                        "上次可达"
                    } else {
                        "上次不可达"
                    },
                );
                quiet(ui, capacity(m));
                open = ui.button("线路与容器").clicked();
            });
            if let (Some(total), Some(free)) = (m.total, m.free) {
                if total > 0 {
                    ui.add(
                        egui::ProgressBar::new(1. - free as f32 / total as f32)
                            .desired_height(6.)
                            .fill(accent(ui)),
                    );
                }
            }
            quiet(
                ui,
                format!(
                    "完整校验 {}  ·  空书库 {}",
                    count(m.verified),
                    count(m.empty_books)
                ),
            );
        });
    }
    open
}
impl Insights {
    pub(super) fn center(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let nas = self.view == View::Nas;
        let enabled = self.cache.prefs.enabled;
        let allowed = self.allows(if nas { "nas" } else { "ops" });
        ui.horizontal_wrapped(|ui| {
            if ui.button("‹  返回").clicked() {
                self.back();
                return;
            }
            title(ui, if nas { "飞牛 NAS" } else { "巡检与备份" });
            if allowed
                && (nas || enabled)
                && self.view != View::Settings
                && ui
                    .add_enabled(self.task.is_none(), egui::Button::new("立即刷新"))
                    .clicked()
            {
                self.queue(if nas && self.delivery.showing {
                    Request::Delivery
                } else if nas {
                    Request::Nas
                } else if self.view == View::Trend {
                    Request::History(self.host.clone())
                } else {
                    self.summary_request()
                });
            }
        });
        if matches!(self.view, View::List | View::Device(_)) {
            return;
        }
        if !nas {
            ui.horizontal_wrapped(|ui| {
                for (tab, name) in [
                    (View::Ops, "概览"),
                    (View::Trend, "30 天趋势"),
                    (View::Backups, "备份中心"),
                    (View::Events, "事件"),
                    (View::Settings, "巡检设置"),
                ] {
                    if ui.selectable_label(self.view == tab, name).clicked() {
                        self.go(tab)
                    }
                }
            });
        }
        if nas && allowed {
            ui.horizontal_wrapped(|ui| {
                if ui
                    .selectable_label(!self.delivery.showing, "网关与容器")
                    .clicked()
                    && self.delivery.showing
                {
                    self.queue(Request::Nas);
                }
                if self.delivery.live {
                    if ui
                        .selectable_label(self.delivery.showing, "业务线路")
                        .clicked()
                        && !self.delivery.showing
                    {
                        self.queue(Request::Delivery);
                    }
                } else {
                    quiet(
                        ui,
                        "网关尚未声明支持业务线路，请返回设备刷新或继续查看网关与容器。",
                    );
                }
            });
        }
        self.loading(ui);
        if nas && allowed && self.delivery.showing {
            self.delivery.show(ui, cx.store.enabled("music"));
            return;
        }
        if nas {
            if enabled {
                if let Some(check) = self.cache.summary.as_ref().and_then(|s| s.latest.as_ref()) {
                    if let Some(m) = check.hosts.iter().find(|m| m.id == "nas") {
                        tile(ui, |ui| {
                            sub(ui, "NAS 容量与归档");
                            ui.label(capacity(m));
                            quiet(
                                ui,
                                format!(
                                    "{} · {} · 完整校验 {} · 空书库 {}",
                                    self.status(),
                                    stamp(check.checked),
                                    count(m.verified),
                                    count(m.empty_books)
                                ),
                            );
                        });
                    }
                }
                ui.horizontal_wrapped(|ui| {
                    if ui.button("备份中心").clicked() {
                        self.go(View::Backups)
                    }
                    if ui.button("巡检详情").clicked() {
                        self.host = "nas".into();
                        self.go(View::Trend)
                    }
                });
            }
            if allowed {
                self.nas_details(ui);
                return;
            }
        }
        if !allowed {
            tile(ui, |ui| {
                sub(
                    ui,
                    if nas {
                        "需要 NAS 线路与容器权限"
                    } else {
                        "需要巡检与备份权限"
                    },
                );
                quiet(
                    ui,
                    "请先刷新设备。若仍未授权，点「更换授权」，用手机「连接设备」扫码选择权限。",
                );
                if ui.button("返回设备与连接").clicked() {
                    self.home()
                }
            });
        }
        if nas {
            return;
        }
        if self.view == View::Settings {
            self.settings(ui, cx);
            return;
        }
        if !enabled || !allowed {
            if !enabled && allowed {
                tile(ui, |ui| {
                    sub(ui, "开启巡检与备份");
                    quiet(
                        ui,
                        "读取主机健康、30 天趋势、备份校验和事件。只读查看，不执行备份或还原。",
                    );
                    if primary(ui, "开启并刷新") {
                        self.cache.prefs.enabled = true;
                        self.save(cx.store);
                        self.view = View::Ops;
                        self.queue(self.summary_request());
                    }
                });
            }
            return;
        }
        let status = self.status();
        if self.view != View::Ops {
            ui.horizontal_wrapped(|ui| {
                ui.colored_label(
                    if status == "巡检正常" {
                        accent(ui)
                    } else {
                        warn(ui)
                    },
                    &status,
                );
                quiet(
                    ui,
                    format!(
                        "采样  {}",
                        time(
                            self.cache
                                .summary
                                .as_ref()
                                .and_then(|s| s.latest.as_ref())
                                .map(|c| c.checked)
                        )
                    ),
                );
            });
        }
        match self.view {
            View::Trend => self.trend(ui),
            View::Backups => self.backups(ui),
            View::Events => self.events(ui),
            _ => self.overview(ui),
        }
    }
    fn overview(&mut self, ui: &mut Ui) {
        let Some((s, elapsed)) = self.cache.summary_at(now()) else {
            quiet(ui, "暂未收到巡检报告");
            return;
        };
        let mut destination = None;
        let status = self.status();
        let open = s.events.iter().filter(|e| e.active()).count();
        let latest = s.latest.as_ref();
        let mut ok = 0;
        let mut failed = 0;
        let mut pending = 0u64;
        let mut empty = 0;
        if let Some(r) = latest {
            ok = r
                .hosts
                .iter()
                .filter(|m| m.id != "nas" && m.reasons(s).is_empty())
                .count();
            for b in &r.backups {
                failed += usize::from(b.failed);
                pending += u64::from(b.pending);
                empty += usize::from(b.empty && b.mode == "book");
            }
        }
        let historical = s.stale(elapsed) || self.cached;
        let ink = if status == "巡检正常" {
            accent(ui)
        } else {
            warn(ui)
        };
        Frame::new()
            .fill(ui.visuals().window_fill.lerp_to_gamma(ink, 0.09))
            .stroke(ui.visuals().window_stroke)
            .inner_margin(14)
            .corner_radius(10)
            .show(ui, |ui| {
                ui.set_width(ui.available_width().max(1.));
                ui.horizontal_wrapped(|ui| {
                    mark_icon(ui, Mark::Meter, ink);
                    ui.label(RichText::new(&status).size(21.).strong().color(ink));
                    quiet(
                        ui,
                        format!(
                            "采样  {}   ·   同步  {}",
                            time(latest.map(|c| c.checked)),
                            time(Some(self.cache.received))
                        ),
                    );
                });
                if let Some(r) = latest {
                    ui.horizontal_wrapped(|ui| {
                        let total = r.hosts.iter().filter(|h| h.id != "nas").count();
                        if s.stale(elapsed) {
                            ui.label("服务器状态待更新");
                        } else if total == 0 {
                            ui.label("服务器未记录");
                        } else {
                            ui.label(format!(
                                "{}正常  {ok} / {total} 台",
                                if historical { "上次" } else { "" }
                            ));
                        }
                        if ui.button(format!("活动事件  {open}")).clicked() {
                            destination = Some(View::Events)
                        }
                        if ui
                            .button(format!(
                                "归档失败 {failed}  ·  待传 {pending}  ·  尚无归档 {empty}"
                            ))
                            .clicked()
                        {
                            destination = Some(View::Backups)
                        }
                        for warning in backup_warnings(r, &s.events) {
                            ui.colored_label(warn(ui), warning);
                        }
                    });
                    if !r.issues.is_empty() {
                        ui.colored_label(
                            warn(ui),
                            r.issues
                                .iter()
                                .map(|k| issue(k))
                                .collect::<Vec<_>>()
                                .join(" · "),
                        );
                    }
                }
            });
        if let Some(r) = latest {
            ui.add_space(4.);
            sub(ui, "主机健康");
            let hosts: Vec<_> = HOST_CHOICES
                .iter()
                .filter_map(|&id| r.hosts.iter().find(|m| m.id == id))
                .collect();
            let columns = (((ui.available_width() + 10.) / 308.).floor() as usize).clamp(1, 3);
            for chunk in hosts.chunks(columns) {
                ui.columns(columns, |cols| {
                    for (col, m) in cols.iter_mut().zip(chunk) {
                        col.push_id(&m.id, |ui| {
                            tile(ui, |ui| {
                                ui.spacing_mut().interact_size.y = 20.;
                                ui.spacing_mut().item_spacing.y = 6.;
                                let reasons = m.reasons(s);
                                let good = reasons.is_empty();
                                let ink = if good && !historical {
                                    accent(ui)
                                } else {
                                    warn(ui)
                                };
                                ui.horizontal_wrapped(|ui| {
                                    mark_icon(ui, Mark::Server, ink);
                                    sub(ui, host(&m.id));
                                    ui.colored_label(
                                        ink,
                                        if s.stale(elapsed) {
                                            "数据过期"
                                        } else if self.cached {
                                            "待刷新"
                                        } else if !m.reachable {
                                            "不可达"
                                        } else if good {
                                            "正常"
                                        } else {
                                            "需关注"
                                        },
                                    );
                                });
                                if m.id == "nas" {
                                    row(ui, "总容量", size(m.total));
                                    row(ui, "可用容量", size(m.free));
                                    row(ui, "完整校验", count(m.verified));
                                    ui.horizontal_wrapped(|ui| {
                                        if ui.button("备份中心").clicked() {
                                            destination = Some(View::Backups)
                                        }
                                        if ui.button("线路与容器").clicked() {
                                            destination = Some(View::Nas)
                                        }
                                    });
                                } else {
                                    row(
                                        ui,
                                        if m.id == "ca" {
                                            "CPU"
                                        } else {
                                            "5 分钟每核负载"
                                        },
                                        load(m),
                                    );
                                    row(ui, "可用内存", value(m.avail, " MiB"));
                                    row(ui, "剩余磁盘", size(m.free));
                                    ui.horizontal_wrapped(|ui| {
                                        if !good {
                                            ui.colored_label(ink, &reasons[0])
                                                .on_hover_text(reasons.join(" · "));
                                        } else if m.services.is_empty() {
                                            quiet(ui, "服务未记录");
                                        } else {
                                            quiet(
                                                ui,
                                                format!(
                                                    "服务 {}/{}",
                                                    m.services
                                                        .iter()
                                                        .filter(|e| e.state == "up")
                                                        .count(),
                                                    m.services.len()
                                                ),
                                            );
                                        }
                                        if ui.button("趋势与详情").clicked() {
                                            self.host = m.id.clone();
                                            destination = Some(View::Trend)
                                        }
                                    });
                                }
                            })
                        });
                    }
                });
            }
        }
        tile(ui, |ui| {
            sub(ui, "近期事件");
            for e in s
                .events
                .iter()
                .rev()
                .filter(|e| e.active())
                .take(3)
                .chain(self.cache.recovered.iter().take(2))
            {
                row(
                    ui,
                    &e.title(),
                    format!(
                        "{} · {}",
                        if e.active() { "持续中" } else { "已恢复" },
                        stamp(e.at)
                    ),
                );
            }
            if open == 0 && self.cache.recovered.is_empty() {
                quiet(ui, "没有活动或恢复事件")
            }
            if ui.link("查看全部事件").clicked() {
                destination = Some(View::Events)
            }
        });
        if let Some(v) = destination {
            self.go(v)
        }
    }
    fn trend(&mut self, ui: &mut Ui) {
        ui.horizontal_wrapped(|ui| {
            for id in HOST_CHOICES {
                if ui.selectable_label(self.host == id, host(id)).clicked() && self.host != id {
                    self.host = id.into();
                    self.selected = None;
                    self.queue(Request::History(self.host.clone()));
                }
            }
        });
        let cpu = self.host == "ca";
        if choices(
            ui,
            &mut self.ops_metric,
            &[if cpu { "CPU" } else { "5 分钟每核负载" }, "内存", "磁盘"],
        ) {
            self.selected = None
        }
        let mut data = Vec::new();
        if let Some(h) = self.cache.history.get(&self.host) {
            let from = h.now - 2592000;
            data = h
                .points
                .iter()
                .filter(|p| p.checked >= from)
                .filter_map(|p| {
                    [p.load, p.memory_pct, p.disk_pct][self.ops_metric].map(|v| (p.checked, v))
                })
                .collect();
            quiet(ui, format!("趋势读取于 {} · 缺失指标不补零", stamp(h.now)));
        }
        plots::chart(
            ui,
            &data,
            &mut self.selected,
            if !cpu && self.ops_metric == 0 {
                "×/核"
            } else {
                "%"
            },
            &format!(
                "{}  ·  最近 30 天  ·  按小时汇总  ·  {} 个时间点",
                host(&self.host),
                data.len()
            ),
            7200,
        );
        let Some(s) = &self.cache.summary else { return };
        let Some(m) = s
            .latest
            .as_ref()
            .and_then(|r| r.hosts.iter().find(|m| m.id == self.host))
        else {
            quiet(ui, "这台主机尚无巡检明细");
            return;
        };
        let values = |ui: &mut Ui| {
            sub(ui, format!("{} · 巡检详情", host(&m.id)));
            row(ui, "可达", if m.reachable { "是" } else { "否" });
            let reasons = m.reasons(s);
            if !reasons.is_empty() {
                ui.colored_label(warn(ui), reasons.join(" · "));
            }
            for (k, v) in [
                ("总容量", size(m.total)),
                ("可用容量", size(m.free)),
                ("内存", value(m.mem, " MiB")),
                ("可用内存", value(m.avail, " MiB")),
                (if cpu { "CPU" } else { "5 分钟每核负载" }, load(m)),
                ("日志", value(m.logs, " MiB")),
                ("journal", value(m.journal, " MiB")),
                ("日志上限", value(m.cap, " MiB")),
                ("检查项", count(m.checks)),
                ("容器", count(m.containers)),
                ("待传", count(m.pending)),
                ("轮转", count(m.rotated)),
                ("完整校验", count(m.verified)),
                ("空书库", count(m.empty_books)),
                ("维护时间", time(m.maintained_at)),
                ("释放空间", size(m.freed_bytes)),
                ("保留", count(m.retained)),
            ] {
                row(ui, k, v);
            }
        };
        let services = |ui: &mut Ui| {
            sub(ui, "服务状态");
            row(ui, "巡检采样", time(s.latest.as_ref().map(|r| r.checked)));
            row(ui, "本次巡检可用业务", m.available());
            if m.services.is_empty() {
                quiet(ui, "未记录")
            }
            for item in &m.services {
                row(ui, label(&item.id), label(&item.state));
            }
            if cpu {
                ui.separator();
                sub(ui, "系统防护");
                if let Some(d) = &m.defender {
                    row(ui, "运行", if d.running { "是" } else { "否" });
                    row(
                        ui,
                        "实时防护",
                        match d.realtime {
                            Some(true) => "开启",
                            Some(false) => "关闭",
                            None => "未记录",
                        },
                    );
                    row(ui, "工作集", value(d.working, " MiB"));
                    row(ui, "CPU", value(d.cpu, "%"));
                } else {
                    quiet(ui, "未记录")
                }
            }
        };
        if ui.available_width() >= 630. {
            ui.columns(2, |cols| {
                tile(&mut cols[0], values);
                tile(&mut cols[1], services);
            });
        } else {
            tile(ui, values);
            tile(ui, services);
        }
    }
    fn backups(&mut self, ui: &mut Ui) {
        let Some((s, elapsed)) = self.cache.summary_at(now()) else {
            quiet(ui, "尚无备份记录");
            return;
        };
        let Some(r) = s.latest.as_ref() else {
            quiet(ui, "尚无备份记录");
            return;
        };
        if nas_card(ui, r) {
            self.go(View::Nas);
            return;
        }
        ui.horizontal_wrapped(|ui| {
            ui.selectable_value(&mut self.by_service, false, "按服务器");
            ui.selectable_value(&mut self.by_service, true, "按业务");
            ui.checkbox(&mut self.backup_issues, "只看需关注")
                .on_hover_text("失败、待传、尚无书籍归档、组内告警或来源异常");
        });
        ui.horizontal_wrapped(|ui| {
            for warning in backup_warnings(r, &s.events) {
                ui.colored_label(warn(ui), warning);
            }
            if s.events.iter().any(|e| {
                e.active() && e.host == "fleet" && e.group.is_none() && e.code == "backup_late"
            }) {
                ui.colored_label(warn(ui), "备份检查逾期");
            }
            for (label, at) in [
                ("备份检查", r.backup_at),
                ("恢复演练", r.drill_at),
                ("数据库演练", r.pg_drill_at),
            ] {
                quiet(ui, format!("{label} {}", backup_time(at, r.checked, None)));
            }
        });
        if r.backups.is_empty() {
            quiet(ui, "尚无归档记录")
        }
        let mut groups: BTreeMap<&str, Vec<&Backup>> = BTreeMap::new();
        for b in &r.backups {
            if self.backup_issues && !needs_attention(b, s) {
                continue;
            }
            groups
                .entry(if self.by_service { &b.group } else { &b.host })
                .or_default()
                .push(b);
        }
        if groups.is_empty() && !r.backups.is_empty() {
            quiet(ui, "没有符合筛选条件的备份。");
        }
        for (group, items) in groups {
            sub(
                ui,
                format!(
                    "{}  ·  {} 项",
                    if self.by_service {
                        label(group)
                    } else {
                        host(group)
                    },
                    items.len()
                ),
            );
            tile(ui, |ui| {
                for (i, b) in items.into_iter().enumerate() {
                    if i > 0 {
                        ui.separator();
                    }
                    ui.horizontal_wrapped(|ui| {
                        let key = if self.by_service {
                            host(&b.host)
                        } else {
                            label(&b.group)
                        };
                        let mode = label(&b.mode);
                        sub(
                            ui,
                            if key == mode {
                                key.into()
                            } else {
                                format!("{key} · {mode}")
                            },
                        );
                        let problem = b.failed || b.pending > 0;
                        if problem {
                            ui.colored_label(warn(ui), backup_status(b));
                        } else {
                            quiet(ui, backup_status(b));
                        }
                        for note in backup_notes(b, s, elapsed, self.cached) {
                            ui.colored_label(warn(ui), note);
                        }
                        if problem || b.empty || b.versions == 0 {
                            quiet(ui, format!("{} 个版本", b.versions));
                        }
                        if b.failed && b.pending > 0 {
                            quiet(ui, format!("待传 {}", b.pending));
                        }
                        if problem && b.empty {
                            quiet(
                                ui,
                                if b.mode == "book" {
                                    "尚无归档"
                                } else {
                                    "暂无新增"
                                },
                            );
                        }
                        let parts: Vec<_> = [(b.days, "天"), (b.months, "月"), (b.keep, "版")]
                            .into_iter()
                            .filter_map(|(v, u)| v.map(|n| format!("{n} {u}")))
                            .collect();
                        let retention = if parts.is_empty() {
                            "未记录".to_owned()
                        } else {
                            parts.join(" · ")
                        };
                        quiet(ui, format!("留存 {retention}"));
                    });
                    let steps = [
                        ("采集", b.collected_at),
                        ("上传", b.uploaded_at),
                        ("存在核对", b.present_at),
                        ("完整解密", b.verified_at),
                        ("实际演练", b.drill_at),
                    ];
                    let columns =
                        ((ui.available_width() + 10.) / 155.).floor().clamp(1., 5.) as usize;
                    for chunk in steps.chunks(columns) {
                        ui.columns(columns, |cols| {
                            for (col, &(k, v)) in cols.iter_mut().zip(chunk) {
                                col.colored_label(
                                    if v.is_some_and(|t| t > r.checked) {
                                        warn(col)
                                    } else {
                                        monitor::secondary(col)
                                    },
                                    k,
                                );
                                let text = backup_time(v, r.checked, b.collected_at);
                                col.label(RichText::new(text).size(14.));
                            }
                        });
                    }
                }
            });
        }
    }
    fn events(&self, ui: &mut Ui) {
        let Some((s, delta)) = self.cache.summary_at(now()) else {
            quiet(ui, "尚未同步事件");
            return;
        };
        let active: Vec<_> = s.events.iter().rev().filter(|e| e.active()).collect();
        let recovered: Vec<_> = self.cache.recovered.iter().collect();
        let list = |ui: &mut Ui, heading: &str, items: &[&Event]| {
            tile(ui, |ui| {
                sub(ui, format!("{heading}  ·  {}", items.len()));
                if items.is_empty() {
                    quiet(ui, "暂无记录");
                }
                for e in items {
                    ui.separator();
                    let seconds = if e.active() { s.now + delta } else { e.at } - e.since;
                    ui.colored_label(if e.active() { warn(ui) } else { accent(ui) }, e.title());
                    quiet(
                        ui,
                        format!(
                            "发生  {}    ·    {}    ·    持续 {} 分钟",
                            stamp(e.since),
                            if e.active() {
                                "尚未恢复".into()
                            } else {
                                format!("恢复  {}", stamp(e.at))
                            },
                            seconds.max(0) / 60
                        ),
                    );
                }
            });
        };
        if ui.available_width() >= 824. {
            ui.columns(2, |cols| {
                list(&mut cols[0], "持续中", &active);
                list(&mut cols[1], "最近恢复", &recovered);
            });
        } else {
            list(ui, "持续中", &active);
            list(ui, "最近恢复", &recovered);
        }
    }

    fn reminders(ui: &mut Ui, p: &mut Prefs, allowed: bool) {
        tile(ui, |ui| {
            sub(ui, "巡检与提醒");
            ui.add_enabled_ui(allowed, |ui| {
                ui.checkbox(&mut p.enabled, "开启巡检与备份");
            });
            ui.checkbox(&mut p.card, "在工作台显示巡检摘要");
            ui.checkbox(&mut p.floating, "显示独立置顶巡检卡片");
            ui.checkbox(&mut p.notify, "故障与恢复提醒");
            ui.add_enabled_ui(p.notify, |ui| {
                ui.checkbox(&mut p.important, "重要故障提醒");
            });
            quiet(ui,"Litz 运行时在应用内提醒并请求系统关注。重要故障使用持续提醒，恢复消息使用普通提醒。退出应用后停止检查。");
        });
    }

    fn timing(ui: &mut Ui, p: &mut Prefs) {
        tile(ui, |ui| {
            sub(ui, "后台检查与静默");
            ui.horizontal_wrapped(|ui| {
                ui.label("后台间隔");
                ui.add(
                    egui::DragValue::new(&mut p.interval)
                        .range(15..=1440)
                        .suffix(" 分钟"),
                );
                ui.label("重复提醒");
                ui.add(
                    egui::DragValue::new(&mut p.repeat)
                        .range(0..=10080)
                        .suffix(" 分钟"),
                );
            });
            quiet(ui, "重复提醒可设为 30 至 10080 分钟，填 0 只提醒一次。");
            for (i, title) in [(0, "静默时段"), (2, "预期离线")] {
                ui.horizontal_wrapped(|ui| {
                    ui.label(title);
                    for j in [i, i + 1] {
                        if i != j {
                            ui.label("至");
                        }
                        ui.add(
                            crate::desktop_ui::field(&mut p.windows[j])
                                .char_limit(5)
                                .hint_text("HH:mm")
                                .desired_width(76.),
                        );
                    }
                });
            }
            quiet(ui,"使用电脑本地时间，可跨午夜。两栏都留空即关闭。静默暂停全部提醒，预期离线只暂停断报提醒。");
        });
    }

    fn settings(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let allowed = self.allows("ops");
        let p = self.editing.get_or_insert_with(|| self.cache.prefs.clone());
        if ui.available_width() >= 832. {
            ui.columns(2, |cols| {
                Self::reminders(&mut cols[0], p, allowed);
                Self::timing(&mut cols[1], p);
            });
        } else {
            Self::reminders(ui, p, allowed);
            Self::timing(ui, p);
        }
        let valid = p.valid() && (!p.enabled || allowed);
        if !p.valid() {
            error(
                ui,
                "请检查重复间隔和时间格式，静默及预期离线需成对填写 HH:mm。",
            )
        }
        if ui
            .add_enabled(valid, egui::Button::new("保存设置"))
            .clicked()
        {
            let enabled = p.enabled;
            self.cache.prefs = p.clone();
            self.editing = None;
            self.cancel();
            if !enabled {
                self.next = None;
                self.cached = true;
            }
            if !self.cache.prefs.notify || !enabled {
                self.cache.notified.clear();
                self.cache.pending_recovery = false;
            }
            self.save(cx.store);
            cx.notice = Some("巡检设置已保存".into());
            if enabled {
                self.go(View::Ops)
            }
        }
        ui.collapsing("提醒记录与未送达原因", |ui| {
            if self.cache.log.is_empty() {
                quiet(ui, "暂无记录")
            }
            for text in &self.cache.log {
                quiet(ui, text);
            }
        });
    }
    fn nas_details(&self, ui: &mut Ui) {
        let Some(n) = &self.nas else {
            quiet(ui, "暂无线路与容器数据");
            return;
        };
        let elapsed = self
            .nas_received
            .map_or(0, |at| at.elapsed().as_secs() as i64);
        let expired = n.expired(elapsed) || self.error.is_some();
        let old_routes = elapsed > 90 || self.error.is_some();
        if !expired || !old_routes {
            ui.ctx().request_repaint_after(Duration::from_secs(1));
        }
        tile(ui, |ui| {
            sub(ui, format!("{} · 设备快照线路与容器", n.name));
            quiet(
                ui,
                format!(
                    "{}  ·  {}  ·  {}",
                    label(&n.mode),
                    stamp(n.now),
                    if n.snapshot.is_none() {
                        "容器快照未知"
                    } else if expired {
                        "快照已过期 · 上次记录"
                    } else {
                        "只读快照"
                    }
                ),
            );
            for r in &n.routes {
                ui.separator();
                ui.horizontal_wrapped(|ui| {
                    ui.colored_label(
                        if r.online && !old_routes {
                            accent(ui)
                        } else {
                            warn(ui)
                        },
                        if old_routes {
                            "上次记录"
                        } else if r.online {
                            "在线"
                        } else {
                            "离线"
                        },
                    );
                    sub(ui, &r.name);
                    if !old_routes && n.selected == r.id && r.online {
                        ui.label("当前线路");
                    }
                    if r.local {
                        ui.label("局域网");
                    }
                });
                quiet(
                    ui,
                    format!(
                        "{} ms  ·  丢包 {:.1}%  ·  上次可达 {}",
                        r.rtt_ms,
                        r.loss_percent,
                        time(Some(r.last_seen))
                    ),
                );
            }
        });
        let Some(s) = &n.snapshot else {
            quiet(ui, "尚未采集容器");
            return;
        };
        sub(ui, format!("容器  {} / {}", s.containers.len(), s.total));
        quiet(
            ui,
            format!(
                "{}  ·  {}",
                stamp(s.captured_at),
                if s.partial {
                    "部分记录"
                } else {
                    "完整快照"
                }
            ),
        );
        records(
            ui,
            &s.containers,
            |c| egui::Id::new(&c.name),
            |ui, c, column| match column {
                Column::Name => {
                    sub(ui, &c.name);
                    quiet(
                        ui,
                        format!(
                            "{}  ·  {}",
                            label(&c.state),
                            c.health.as_deref().map(label).unwrap_or("未记录健康状态")
                        ),
                    );
                }
                Column::Usage => {
                    row(ui, "CPU", value(c.cpu, "%"));
                    row(
                        ui,
                        "内存",
                        format!("{} / {}", size(c.memory), size(c.memory_limit)),
                    );
                    row(ui, "累计接收", size(c.rx));
                    row(ui, "累计发送", size(c.tx));
                    quiet(ui, "流量从容器启动时累计，多核 CPU 可超过 100%。");
                }
                Column::Manage => {
                    row(ui, "重启次数", count(c.restarts));
                    row(ui, "启动时间", time(c.started_at));
                }
            },
        );
    }
}
