use super::*;

const NAMES: [&str; 5] = ["CPU", "内存", "磁盘", "下行", "上行"];

impl Insights {
    pub(super) fn device(
        &mut self,
        ui: &mut Ui,
        cx: &mut Context<'_>,
        host_data: Option<&Host>,
    ) -> bool {
        let mut refresh = false;
        ui.horizontal_wrapped(|ui| {
            if ui.button("‹  全部设备").clicked() {
                self.back();
            }
            if ui.button("刷新读数").clicked() {
                refresh = true
            }
            if ui.button("巡检与备份").clicked() {
                self.go(View::Ops)
            }
        });
        let Some(h) = host_data else {
            quiet(ui, "此设备已不在当前连接中，请返回列表。");
            return false;
        };
        let r = &h.resources;
        let live = h.live(now());
        ui.horizontal_wrapped(|ui| {
            title(ui, &h.name);
            ui.colored_label(
                if live {
                    accent(ui)
                } else {
                    super::super::monitor::secondary(ui)
                },
                if live {
                    "在线"
                } else {
                    "离线 · 上次采样"
                },
            );
            quiet(ui, time(h.measured_at));
        });
        let details = self.allows("details");
        let values = [h.cpu_percent, h.memory_percent, r.disk, r.rx, r.tx];
        let limits = self
            .cache
            .limits
            .get(&h.id)
            .copied()
            .unwrap_or([85, 85, 90]);
        let n = if details { 5 } else { 2 };
        let columns = ((ui.available_width() / 146.) as usize).clamp(1, n);
        for chunk in (0..n).collect::<Vec<_>>().chunks(columns) {
            ui.columns(columns, |cols| {
                for (col, &i) in cols.iter_mut().zip(chunk) {
                    let high = i < 3 && values[i].is_some_and(|v| v >= f64::from(limits[i]));
                    let ink = if high { warn(col) } else { accent(col) };
                    let frame =
                        Frame::new()
                            .corner_radius(13)
                            .inner_margin(13)
                            .fill(if i == self.metric {
                                col.visuals().selection.bg_fill
                            } else {
                                col.visuals().window_fill
                            });
                    let response = frame
                        .show(col, |ui| {
                            ui.style_mut().interaction.selectable_labels = false;
                            ui.set_width(ui.available_width().max(1.));
                            quiet(
                                ui,
                                format!("{}{}", NAMES[i], if high { " · 偏高" } else { "" }),
                            );
                            ui.label(
                                RichText::new(value(values[i], if i < 3 { "%" } else { " KiB/s" }))
                                    .strong()
                                    .size(if i < 3 { 23. } else { 18. })
                                    .color(ink),
                            );
                        })
                        .response
                        .interact(egui::Sense::click())
                        .on_hover_cursor(egui::CursorIcon::PointingHand);
                    if response.clicked() {
                        self.metric = i;
                        self.selected = None
                    }
                }
            });
        }
        if self.metric >= n {
            self.metric = 0;
        }
        if choices(
            ui,
            &mut self.range,
            &["15 分钟", "1 小时", "24 小时", "7 天"],
        ) {
            self.selected = None
        }
        let period = [900, 3600, 86400, WEEK][self.range];
        let from = now() - period;
        let mut points: Vec<_> = self
            .cache
            .samples
            .get(&h.id)
            .into_iter()
            .flatten()
            .filter(|p| p.at >= from)
            .filter_map(|p| p.values[self.metric].map(|v| (p.at, v)))
            .collect();
        let remote = self.metric == 0
            && self.range == 0
            && details
            && points.len() < 2
            && r.history.len() > 1;
        if remote {
            points.extend(
                r.history
                    .iter()
                    .copied()
                    .filter(|p| p.0 >= from && p.0 <= now() + 300),
            );
            points.sort_by_key(|p| p.0);
            points.dedup_by_key(|p| p.0);
        }
        let bucket = [1, 1, 600, 3600][self.range];
        if bucket > 1 {
            points = points
                .chunk_by(|a, b| a.0 / bucket == b.0 / bucket)
                .map(|g| (g[0].0, g.iter().map(|p| p.1).sum::<f64>() / g.len() as f64))
                .collect();
        }
        let caption = format!(
            "{}  ·  {}  ·  {} 个时间点  ·  点按曲线查看读数",
            NAMES[self.metric],
            if remote {
                "服务器近期采样"
            } else if bucket > 1 {
                "分组均值"
            } else {
                "本机留存"
            },
            points.len()
        );
        plots::chart(
            ui,
            &points,
            &mut self.selected,
            if self.metric < 3 { "%" } else { " KiB/s" },
            &caption,
            (bucket * 2).max(150),
        );
        if !details {
            quiet(ui,"当前连接仅提供 CPU 和内存。重新授权「设备资源与趋势」后可查看磁盘、网速、容量与运行时间。");
        }
        let resources = |ui: &mut Ui| {
            sub(ui, "资源明细");
            let usage = |pct: Option<f64>, gb: Option<f64>| match (pct, gb) {
                (Some(p), Some(g)) => format!("{:.2} / {g:.2} GiB", p * g / 100.),
                _ => value(pct, "%"),
            };
            row(
                ui,
                "处理器",
                r.cores
                    .map_or_else(|| "未提供".into(), |v| format!("{v} 核")),
            );
            row(ui, "内存占用", usage(h.memory_percent, r.memory_gb));
            row(ui, "磁盘占用", usage(r.disk, r.disk_gb));
            row(
                ui,
                "持续运行",
                r.uptime.map_or_else(
                    || "未提供".into(),
                    |s| {
                        format!(
                            "{} 天 {} 小时 {} 分钟",
                            s / 86400,
                            s / 3600 % 24,
                            s / 60 % 60
                        )
                    },
                ),
            );
            row(ui, "上次采样", time(h.measured_at));
        };
        let mut manage = |ui: &mut Ui| {
            sub(ui, "设备管理");
            quiet(ui, "达到阈值时在详情页标出偏高的读数。");
            let mut edits = limits;
            for (v, name) in edits.iter_mut().zip(NAMES).take(n.min(3)) {
                ui.add(egui::Slider::new(v, 1..=100).text(name).suffix("%"));
            }
            if edits != limits {
                self.cache.limits.insert(h.id.clone(), edits);
                self.save(cx.store);
            }
            if h.id == "seoul" && cx.store.enabled("feeds") && ui.button("订阅维护").clicked() {
                cx.navigate = Some("feeds".into())
            }
            if h.id == "pc" && cx.store.enabled("tools") && ui.button("打开电脑工具").clicked()
            {
                cx.navigate = Some("tools".into())
            }
        };
        if ui.available_width() >= 660. {
            ui.columns(2, |cols| {
                tile(&mut cols[0], resources);
                tile(&mut cols[1], manage);
            });
        } else {
            tile(ui, resources);
            tile(ui, &mut manage);
        }
        if self.cache.prefs.enabled {
            if let Some(s) = &self.cache.summary {
                if let Some(m) = s
                    .latest
                    .as_ref()
                    .and_then(|r| r.hosts.iter().find(|m| m.id == h.id))
                {
                    let reasons = m.reasons(s);
                    tile(ui, |ui| {
                        sub(ui, format!("{} · 巡检", host(&m.id)));
                        quiet(
                            ui,
                            format!(
                                "{}  ·  {}",
                                self.host_status(&h.id).unwrap_or("等待巡检"),
                                time(s.latest.as_ref().map(|r| r.checked))
                            ),
                        );
                        if !reasons.is_empty() {
                            ui.colored_label(warn(ui), reasons.join(" · "));
                        }
                    });
                    if ui.button("查看巡检趋势与服务详情").clicked() {
                        self.host = h.id.clone();
                        self.go(View::Trend)
                    }
                }
            }
        }
        if h.id != "pc" {
            tile(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    sub(ui, "进程资源占用");
                    if ui
                        .add_enabled(
                            self.allows("processes") && self.task.is_none(),
                            egui::Button::new("采样一次"),
                        )
                        .clicked()
                    {
                        self.queue(Request::Costs(h.id.clone()));
                    }
                });
                quiet(
                    ui,
                    if self.allows("processes") {
                        "按需读取程序名、实例数与占用，采集器须允许进程采样。缓存最多保留 45 秒。"
                    } else {
                        "需要在只读连接中单独授权「进程占用」。"
                    },
                );
                self.loading(ui);
                if let Some((id, cost)) = &self.costs {
                    if *id != h.id {
                        return;
                    }
                    ui.horizontal_wrapped(|ui| {
                        ui.selectable_value(&mut self.sort_cpu, false, "按内存");
                        ui.selectable_value(&mut self.sort_cpu, true, "按 CPU");
                        quiet(
                            ui,
                            format!(
                                "{}{} · 共 {} 组 · 跳过 {} · {} ms",
                                stamp(cost.at),
                                if cost.cached { " · 缓存" } else { "" },
                                cost.total,
                                cost.skipped,
                                cost.ms
                            ),
                        );
                    });
                    let mut rows: Vec<_> = cost.rows.iter().collect();
                    rows.sort_by(|a, b| {
                        if self.sort_cpu {
                            b.cpu.total_cmp(&a.cpu)
                        } else {
                            b.ram.cmp(&a.ram)
                        }
                    });
                    for p in rows {
                        row(
                            ui,
                            &format!("{} × {}", p.name, p.count),
                            format!("{:.1}%  ·  {}", p.cpu, size(Some(p.ram))),
                        )
                    }
                }
            });
        }
        refresh
    }
}
