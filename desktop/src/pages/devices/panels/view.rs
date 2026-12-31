use super::data::{Fleet, Host, Nas, Snapshot, Tailnet};
use crate::pages::devices::{
    accent,
    insights::warn,
    matched,
    monitor::{metric, secondary},
    stamp, sub, tile,
};
use egui::{vec2, Color32, OpenUrl, RichText, Ui};
use std::time::Duration;

fn bytes(mut value: f64) -> String {
    if value > i64::MAX as f64 {
        return format!("{value:.1e} B");
    }
    let units = ["B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB"];
    let mut n = 0;
    while value >= 1024. && n + 1 < units.len() {
        n += 1;
        value /= 1024.;
    }
    format!("{value:.1} {}", units[n])
}

fn usage(used: Option<i64>, total: Option<i64>) -> String {
    let size = |n: Option<i64>| n.map_or_else(|| "—".to_owned(), |v| bytes(v as f64));
    format!("{} / {}", size(used), size(total))
}

fn ratio(used: Option<i64>, total: Option<i64>) -> Option<f64> {
    let capacity = total.filter(|n| *n > 0)?;
    Some(100. * used? as f64 / capacity as f64)
}

fn uptime(seconds: Option<i64>) -> String {
    match seconds {
        Some(t) if t >= 86400 => format!("{} 天 {} 小时", t / 86400, t / 3600 % 24),
        Some(t) if t >= 3600 => format!("{} 小时 {} 分", t / 3600, t / 60 % 60),
        Some(t) if t >= 60 => format!("{} 分钟", t / 60),
        Some(t) => format!("{t} 秒"),
        None => "—".into(),
    }
}

fn detail(ui: &mut Ui, value: impl Into<String>) {
    ui.label(RichText::new(value.into()).size(14.).color(secondary(ui)));
}

fn network(ui: &mut Ui, rx: Option<f64>, tx: Option<f64>) {
    let rate =
        |value: Option<f64>| value.map_or_else(|| "—".to_owned(), |n| format!("{}/s", bytes(n)));
    ui.horizontal_wrapped(|ui| {
        ui.label(format!("↓  {}", rate(rx))).on_hover_text("下载");
        ui.label(format!("↑  {}", rate(tx))).on_hover_text("上传");
    });
}

fn memory_color(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(136, 185, 253)
    } else {
        Color32::from_rgb(56, 106, 185)
    }
}

// A snapshot ages while the panel stays open. Repaint once on expiry without
// polling the server or silently extending the life of the sample.
fn fresh(ui: &Ui, age: i64, limit: i64) -> bool {
    if age > limit {
        return false;
    }
    ui.ctx()
        .request_repaint_after(Duration::from_secs((limit - age + 1) as u64));
    true
}

fn host(ui: &mut Ui, host: &Host, age: Option<i64>) {
    tile(ui, |ui| {
        ui.spacing_mut().interact_size.y = 21.;
        let live = age.is_some_and(|age| fresh(ui, age, 120));
        let ink = if live { accent(ui) } else { secondary(ui) };
        ui.horizontal(|ui| {
            let state = if !host.online {
                "离线"
            } else if live {
                "在线"
            } else {
                "读数过期"
            };
            ui.colored_label(if live { ink } else { warn(ui) }, state);
            ui.add(egui::Label::new(RichText::new(&host.name).size(18.).strong()).truncate())
                .on_hover_text(&host.name);
        });
        let os = host.os.as_deref().unwrap_or("系统未知");
        ui.add(egui::Label::new(RichText::new(os).size(14.).color(secondary(ui))).truncate())
            .on_hover_text(os);
        if live {
            let mem_ink = memory_color(ui);
            metric(ui, "CPU", host.cpu, ink);
            metric(
                ui,
                "内存",
                ratio(host.memory_used, host.memory_total),
                mem_ink,
            );
            detail(ui, usage(host.memory_used, host.memory_total));
            metric(ui, "磁盘", ratio(host.disk_used, host.disk_total), ink);
            detail(ui, usage(host.disk_used, host.disk_total));
            ui.separator();
            network(ui, host.received, host.sent);
            detail(ui, format!("运行  {}", uptime(host.uptime)));
        }
        detail(
            ui,
            host.last_seen.map_or_else(
                || "尚无采样".to_owned(),
                |t| format!("上次采样  {}", stamp(t)),
            ),
        );
    });
}

fn fleet(ui: &mut Ui, data: &Fleet, query: &str) {
    let now = data.reference();
    let servers = data
        .servers
        .iter()
        .filter(|h| matched(query, &h.name) || matched(query, h.os.as_deref().unwrap_or_default()))
        .collect::<Vec<_>>();
    ui.horizontal_wrapped(|ui| {
        sub(
            ui,
            format!(
                "采样时 {} / {} 台在线",
                servers.iter().filter(|s| s.online).count(),
                servers.len()
            ),
        );
        detail(ui, stamp(data.at));
    });
    if servers.is_empty() {
        ui.label(if data.servers.is_empty() {
            "尚未接入服务器"
        } else {
            "没有匹配的服务器"
        });
        return;
    }
    ui.spacing_mut().item_spacing = vec2(14., 8.);
    let cols = (((ui.available_width() + 14.) / 324.).floor() as usize)
        .clamp(1, 3)
        .min(servers.len());
    for group in servers.chunks(cols) {
        ui.columns(cols, |columns| {
            for (ui, server) in columns.iter_mut().zip(group) {
                ui.push_id(server.id, |ui| {
                    host(ui, server, data.sample_age(server, now))
                });
            }
        });
    }
}

fn overview(ui: &mut Ui, data: &Nas) {
    let now = data.now + data.received.elapsed().as_secs() as i64;
    let live = data.at.is_some_and(|t| fresh(ui, now - t, 30));
    let [cpu, memory, temp, rx, tx] = if live { data.reading } else { [None; 5] };
    tile(ui, |ui| {
        ui.spacing_mut().interact_size.y = 23.;
        ui.horizontal_wrapped(|ui| {
            sub(ui, "主机");
            if !live {
                ui.colored_label(
                    warn(ui),
                    if data.at.is_some() {
                        "请刷新读数"
                    } else {
                        "等待读数"
                    },
                );
            }
            if let Some(t) = temp {
                ui.label(format!("{t:.1} °C"));
            }
        });
        let ink = accent(ui);
        let mem_ink = memory_color(ui);
        metric(ui, "CPU", cpu, ink);
        metric(ui, "内存", memory, mem_ink);
        if let Some(ram) = data.ram.as_ref().filter(|_| live) {
            detail(ui, usage(ram.usada, ram.total));
        }
        ui.separator();
        network(ui, rx, tx);
        detail(
            ui,
            format!("运行  {}", uptime(data.uptime.filter(|_| live))),
        );
    });
    tile(ui, |ui| {
        sub(ui, "容器");
        let Some(report) = &data.docker else {
            ui.label("尚无报告");
            return;
        };
        let running = report
            .items
            .iter()
            .filter(|row| row.state == "running")
            .count();
        let alerts = report.items.iter().filter(|row| row.hot).count();
        ui.horizontal_wrapped(|ui| {
            if !fresh(ui, now - report.at, 90) {
                ui.colored_label(warn(ui), "报告已过期");
            } else {
                ui.label(format!("{running} / {} 运行中", report.items.len()));
                if alerts > 0 {
                    ui.colored_label(warn(ui), format!("{alerts} 项异常"));
                }
            }
            if report.partial {
                ui.label("部分报告");
            }
        });
        detail(ui, stamp(report.at));
    });
}

fn disks(ui: &mut Ui, data: &Nas) {
    tile(ui, |ui| {
        sub(ui, "存储空间");
        let disks = data.disks.as_deref().unwrap_or_default();
        if disks.is_empty() {
            ui.label("尚无磁盘读数");
        }
        for (path, label) in [
            ("/vol1", "存储空间 1"),
            ("/vol2", "存储空间 2"),
            ("/", "系统盘"),
        ] {
            let Some(d) = disks.iter().find(|d| d.ponto == path) else {
                continue;
            };
            ui.separator();
            ui.horizontal_wrapped(|ui| {
                ui.strong(label);
                if !d.presente {
                    ui.colored_label(warn(ui), "未挂载");
                } else if d.ro == Some(true) {
                    ui.colored_label(warn(ui), "只读");
                }
            });
            if d.presente {
                let ink = accent(ui);
                metric(ui, "占用", ratio(d.usado, d.total), ink);
                detail(ui, usage(d.usado, d.total));
            }
        }
    });
}

fn logan(ui: &mut Ui, site: &Tailnet, data: &Nas, browse: bool) {
    ui.horizontal_wrapped(|ui| {
        sub(ui, "飞牛概览");
        if let Some(at) = data.at {
            detail(ui, stamp(at));
        }
        if ui
            .add_enabled(browse, egui::Button::new("浏览原站"))
            .clicked()
        {
            ui.ctx().open_url(OpenUrl::new_tab(site.root()));
        }
    });
    if ui.available_width() >= 680. {
        ui.columns(2, |cols| {
            overview(&mut cols[0], data);
            disks(&mut cols[1], data);
        });
    } else {
        overview(ui, data);
        disks(ui, data);
    }
}

pub(super) fn draw(ui: &mut Ui, snapshot: &Snapshot, query: &str, browse: bool) {
    match snapshot {
        Snapshot::Fleet(data) => fleet(ui, data, query),
        Snapshot::Logan(site, data) => logan(ui, site, data, browse),
    }
}
