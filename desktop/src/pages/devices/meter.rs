//! Opt-in sampling. No machine, interface, disk or process names are retained.
use super::{accent, gauge, muted, sub};
use egui::{Color32, Ui};
use serde::Serialize;
use std::{
    collections::VecDeque,
    path::PathBuf,
    sync::mpsc,
    time::{Duration, Instant},
};
use sysinfo::{Networks, System};

#[derive(Serialize, Clone)]
pub(super) struct Sample {
    pub cpu: f32,
    pub cores: usize,
    pub memory: f64,
    pub memory_gb: f64,
    pub disk: Option<f64>,
    pub disk_gb: Option<f64>,
    pub rx: Option<f64>,
    pub tx: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rx_bytes: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tx_bytes: Option<u64>,
    pub uptime: u64,
}

impl Sample {
    pub fn for_report(mut self, counters: bool) -> Self {
        if !counters {
            self.rx_bytes = None;
            self.tx_bytes = None;
        }
        self
    }

    pub fn complete(&self) -> bool {
        (0.0..=100.).contains(&self.cpu)
            && (1..=100_000).contains(&self.cores)
            && (0.0..=100.).contains(&self.memory)
            && self.memory_gb > 0.
            && self.disk.is_some_and(|pct| (0.0..=100.).contains(&pct))
            && self.disk_gb.is_some_and(|n| n > 0.)
            && [self.rx, self.tx]
                .iter()
                .all(|n| n.is_some_and(|n| (0.0..=1e12).contains(&n)))
    }
}

struct Sampler {
    _stop: mpsc::Sender<()>,
    rx: mpsc::Receiver<(Instant, Sample)>,
}

impl Sampler {
    fn start(ctx: egui::Context, volume: PathBuf) -> Self {
        let (tx, rx) = mpsc::sync_channel(1);
        let (stop, wait) = mpsc::channel();
        let _ = std::thread::Builder::new()
            .name("litz-sample".into())
            .spawn(move || {
                let mut sys = System::new();
                sys.refresh_cpu_usage();
                let mut networks = Networks::new_with_refreshed_list();
                let mut since = Instant::now();
                while let Err(mpsc::RecvTimeoutError::Timeout) =
                    wait.recv_timeout(Duration::from_secs(2))
                {
                    sys.refresh_cpu_usage();
                    sys.refresh_memory();
                    networks.refresh(true);
                    let period = since.elapsed().as_secs_f64().max(0.001);
                    since = Instant::now();
                    let total = sys.total_memory();
                    if total == 0 || sys.cpus().is_empty() || !sys.global_cpu_usage().is_finite() {
                        break;
                    }
                    let disk = fs2::total_space(&volume)
                        .ok()
                        .filter(|n| *n > 0)
                        .zip(fs2::available_space(&volume).ok());
                    let mut traffic = None;
                    let mut bytes = Some((0u64, 0u64));
                    for (_, net) in &networks {
                        let (rx, tx) = traffic.get_or_insert((0., 0.));
                        *rx += net.received() as f64 / period / 1024.;
                        *tx += net.transmitted() as f64 / period / 1024.;
                        bytes = bytes.and_then(|(down, up)| {
                            Some((
                                down.checked_add(net.total_received())?,
                                up.checked_add(net.total_transmitted())?,
                            ))
                        });
                    }
                    let sample = Sample {
                        cpu: sys.global_cpu_usage().clamp(0., 100.),
                        cores: sys.cpus().len(),
                        memory: 100. * sys.used_memory().min(total) as f64 / total as f64,
                        memory_gb: total as f64 / 1_073_741_824.,
                        disk: disk.map(|(total, free)| {
                            100. * total.saturating_sub(free) as f64 / total as f64
                        }),
                        disk_gb: disk.map(|(total, _)| total as f64 / 1_073_741_824.),
                        rx: traffic.map(|pair| pair.0),
                        tx: traffic.map(|pair| pair.1),
                        rx_bytes: traffic.and(bytes).map(|pair| pair.0),
                        tx_bytes: traffic.and(bytes).map(|pair| pair.1),
                        uptime: System::uptime(),
                    };
                    match tx.try_send((since, sample)) {
                        Ok(()) => ctx.request_repaint(),
                        Err(mpsc::TrySendError::Full(_)) => (),
                        Err(mpsc::TrySendError::Disconnected(_)) => break,
                    }
                }
                ctx.request_repaint();
            });
        Self { _stop: stop, rx }
    }
}

#[derive(Default)]
pub(super) struct Meter {
    sampler: Option<Sampler>,
    readings: VecDeque<(Instant, Sample)>,
    failed: bool,
}

impl Meter {
    pub fn running(&self) -> bool {
        self.sampler.is_some()
    }

    pub fn latest(&self) -> Option<&Sample> {
        self.readings
            .back()
            .filter(|(at, _)| at.elapsed() < Duration::from_secs(6))
            .map(|(_, s)| s)
    }

    pub fn tick(&mut self, ctx: &egui::Context) {
        let Some(sampler) = &self.sampler else {
            return;
        };
        ctx.request_repaint_after(Duration::from_secs(3));
        match sampler.rx.try_recv() {
            Ok(reading) => {
                if self.latest().is_none() {
                    self.readings.clear();
                }
                self.readings.push_back(reading);
                if self.readings.len() > 60 {
                    self.readings.pop_front();
                }
            }
            Err(mpsc::TryRecvError::Disconnected) => {
                *self = Self {
                    failed: true,
                    ..Self::default()
                };
            }
            Err(mpsc::TryRecvError::Empty) => (),
        }
    }

    pub fn ui(&mut self, ui: &mut Ui, volume: &std::path::Path, preview: bool, unpaired: bool) {
        if !self.running() {
            if super::monitor::local_panel(ui, preview, unpaired) && !preview {
                self.sampler = Some(Sampler::start(ui.ctx().clone(), volume.to_owned()));
                self.failed = false;
            }
            if self.failed {
                super::error(ui, "本机负载不可用，请检查权限后重试");
            }
            return;
        }
        super::tile(ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                sub(ui, "这台电脑");
                if ui.button("停止采样和上报").clicked() {
                    *self = Self::default();
                }
            });
            self.readouts(ui);
        });
    }

    fn readouts(&self, ui: &mut Ui) {
        let Some(s) = self.latest() else {
            if self.running() {
                muted(ui, "正在等待新的读数…");
            }
            return;
        };
        let mut labels = vec![
            (format!("CPU  ·  {} 核", s.cores), Some(s.cpu as f64)),
            (format!("内存  ·  {:.1} GiB", s.memory_gb), Some(s.memory)),
        ];
        if let Some(gb) = s.disk_gb {
            labels.push((format!("磁盘  ·  {gb:.1} GiB"), s.disk));
        }
        if ui.available_width() > 600. {
            ui.columns(labels.len(), |cols| {
                for (col, (name, n)) in cols.iter_mut().zip(&labels) {
                    gauge(col, name, *n);
                }
            });
        } else {
            for (name, n) in &labels {
                gauge(ui, name, *n);
            }
        }
        if self.readings.len() > 1 {
            let (rect, _) =
                ui.allocate_exact_size(egui::vec2(ui.available_width(), 72.), egui::Sense::hover());
            let draw = ui.painter_at(rect);
            let colors = [
                accent(ui),
                if ui.visuals().dark_mode {
                    Color32::LIGHT_BLUE
                } else {
                    Color32::from_rgb(53, 100, 170)
                },
            ];
            for i in 0..=4 {
                draw.hline(
                    rect.x_range(),
                    rect.top() + i as f32 * rect.height() / 4.,
                    (1., ui.visuals().faint_bg_color),
                );
            }
            for (i, color) in colors.into_iter().enumerate() {
                let points = self
                    .readings
                    .iter()
                    .enumerate()
                    .map(|(j, (_, s))| {
                        let pct = if i == 0 { s.cpu } else { s.memory as f32 };
                        egui::pos2(
                            rect.left()
                                + rect.width() * j as f32 / (self.readings.len() - 1) as f32,
                            rect.bottom() - rect.height() * pct / 100.,
                        )
                    })
                    .collect();
                draw.add(egui::Shape::line(points, (2., color)));
            }
            ui.horizontal_wrapped(|ui| {
                ui.colored_label(colors[0], "CPU");
                ui.colored_label(colors[1], "内存");
                muted(ui, format!("最近 {} 次采样", self.readings.len()));
            });
        }
        let rate = |n: Option<f64>| n.map_or_else(|| "未提供".into(), |v| format!("{v:.1} KiB/s"));
        ui.horizontal_wrapped(|ui| {
            ui.label(format!("接收  {}", rate(s.rx)));
            ui.label(format!("发送  {}", rate(s.tx)));
            muted(
                ui,
                format!(
                    "已运行 {} 小时 {} 分钟",
                    s.uptime / 3600,
                    s.uptime / 60 % 60
                ),
            );
        });
    }
}
