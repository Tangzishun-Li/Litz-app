#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

mod desktop_ui;
#[cfg(windows)]
mod local_windows;
mod pages;
mod platform;
mod scroll;
mod setup;
mod shared;
mod shell;

use shared::Store;
use shell::Shell;
use std::{
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc,
    },
    time::{Duration, Instant},
};

fn renderer() -> eframe::Renderer {
    if std::env::args_os().skip(1).any(|s| s == "--opengl") {
        return eframe::Renderer::Glow;
    }
    // Some Apple Silicon VMs expose a software GL context but no Metal
    // device. Pick a backend before creating the one native event loop.
    #[cfg(target_os = "macos")]
    if metal::Device::all().is_empty() {
        return eframe::Renderer::Glow;
    }
    eframe::Renderer::Wgpu
}

fn main() -> eframe::Result<()> {
    #[cfg(windows)]
    local_windows::handle_command();
    let preview = std::env::args_os().skip(1).any(|s| s == "--smoke");
    #[cfg(windows)]
    let _instance = if preview {
        None
    } else {
        let Some(instance) = local_windows::Instance::enter() else {
            return Ok(());
        };
        Some(instance)
    };
    let done = Arc::new(AtomicBool::new(false));
    let completed = done.clone();
    let small = preview && std::env::var_os("LITZ_PREVIEW_COMPACT").is_some();
    let renderer = renderer();
    let options = eframe::NativeOptions {
        renderer,
        #[cfg(windows)]
        wgpu_options: local_windows::graphics(renderer),
        viewport: egui::ViewportBuilder::default()
            .with_app_id("site.litzs.desktop")
            .with_title(if preview {
                "Litz · 合成预览"
            } else {
                "Litz"
            })
            .with_icon(shell::icon())
            .with_inner_size(if small { [760., 570.] } else { [1260., 820.] })
            .with_min_inner_size([680., 490.]),
        ..Default::default()
    };
    if preview {
        eprintln!("Synthetic workspace renderer: {:?}", options.renderer);
    }
    eframe::run_native(
        "Litz",
        options,
        Box::new(move |cc| {
            shell::configure(&cc.egui_ctx);
            let app = Desktop::open(&cc.egui_ctx, preview.then(|| Smoke::new(completed)));
            Ok(Box::new(app))
        }),
    )?;
    if preview && !done.load(Ordering::Acquire) {
        return Err(eframe::Error::AppCreation("合成启动验证没有完成".into()));
    }
    Ok(())
}

enum Stage {
    Opening(mpsc::Receiver<Result<Store, String>>, Instant),
    Locked(String),
    Ready(Box<Shell>),
}

struct Desktop {
    stage: Stage,
    smoke: Option<Smoke>,
    #[cfg(windows)]
    wheel: egui::Vec2,
}

impl Desktop {
    fn open(ctx: &egui::Context, smoke: Option<Smoke>) -> Self {
        let preview = smoke.is_some();
        let (tx, rx) = mpsc::sync_channel(1);
        let repaint = ctx.clone();
        // Keychain/Credential Manager can wait for a user prompt. The native
        // event loop stays live and no second profile is opened in parallel.
        let task = std::thread::Builder::new()
            .name("Litz profile".into())
            .spawn(move || {
                let loaded = if preview {
                    synthetic_store()
                } else {
                    Store::open()
                };
                let _ = tx.send(loaded);
                repaint.request_repaint();
            });
        let stage = if task.is_ok() {
            Stage::Opening(rx, Instant::now())
        } else {
            Stage::Locked("无法启动本机资料读取任务。".into())
        };
        Self {
            stage,
            smoke,
            #[cfg(windows)]
            wheel: egui::Vec2::ZERO,
        }
    }

    fn poll(&mut self, ctx: &egui::Context) {
        let Stage::Opening(rx, _) = &self.stage else {
            return;
        };
        self.stage = match rx.try_recv() {
            Ok(Ok(store)) => Stage::Ready(Box::new(Shell::new(ctx, store))),
            Ok(Err(error)) => Stage::Locked(error),
            Err(mpsc::TryRecvError::Disconnected) => {
                Stage::Locked("本机资料读取中断，未用空白资料替换。".into())
            }
            Err(mpsc::TryRecvError::Empty) => return,
        };
    }
}

// A wheel notch is 40 logical points in egui. Move about three RSS text
// lines per notch while preserving fractional input and the horizontal axis.
#[cfg(windows)]
fn speed_up_vertical_wheel(events: &mut [egui::Event]) {
    for event in events {
        if let egui::Event::MouseWheel {
            unit: egui::MouseWheelUnit::Line,
            delta,
            modifiers,
        } = event
        {
            if !(modifiers.shift || modifiers.ctrl || modifiers.command || modifiers.mac_cmd) {
                delta.y *= 2.5;
            }
        }
    }
}

impl eframe::App for Desktop {
    fn raw_input_hook(&mut self, _: &egui::Context, input: &mut egui::RawInput) {
        #[cfg(windows)]
        speed_up_vertical_wheel(&mut input.events);
        if self.smoke.is_some() {
            input
                .events
                .retain(|event| matches!(event, egui::Event::Screenshot { .. }));
            input.hovered_files.clear();
            input.dropped_files.clear();
        }
        #[cfg(windows)]
        if input.viewport_id == egui::ViewportId::ROOT {
            self.wheel = scroll::take_wheel(input);
        }
    }

    fn update(&mut self, ctx: &egui::Context, _: &mut eframe::Frame) {
        #[cfg(windows)]
        scroll::apply_wheel(ctx, std::mem::take(&mut self.wheel));
        self.poll(ctx);
        let mut retry = false;
        match &mut self.stage {
            Stage::Ready(app) => {
                if let Some(smoke) = &mut self.smoke {
                    if !smoke.frame(ctx, app) {
                        return;
                    }
                }
                app.show(ctx);
            }
            stage => {
                egui::CentralPanel::default().show(ctx, |ui| {
                    ui.add_space(ui.available_height() * 0.28);
                    ui.vertical_centered(|ui| {
                        ui.heading("Litz");
                        match stage {
                            Stage::Opening(_, start) => {
                                ui.spinner();
                                ui.label(if start.elapsed() > Duration::from_secs(4) {
                                    "正在等待本机资料，请检查系统凭据库的解锁提示。"
                                } else {
                                    "正在打开本机资料…"
                                });
                            }
                            Stage::Locked(message) => {
                                ui.label(message.as_str());
                                if ui.button("重试打开").clicked() {
                                    retry = true;
                                }
                                if self.smoke.is_some() {
                                    ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                                }
                            }
                            Stage::Ready(_) => unreachable!(),
                        }
                        if ui.button("退出").clicked() {
                            ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                        }
                    });
                });
            }
        }
        if retry {
            *self = Self::open(ctx, self.smoke.take());
        }
    }

    fn on_exit(&mut self, _: Option<&eframe::glow::Context>) {
        if let Stage::Ready(app) = &mut self.stage {
            // The regular close path already offers recovery before exit.
            let _ = app.shutdown();
        }
    }
}

fn synthetic_store() -> Result<Store, String> {
    let mut store = Store::memory();
    store.put("shell.disabled.v1", &Vec::<String>::new())?;
    Ok(store)
}

// Exercise the Release event loop and real independent pages without invoking
// a credential manager. A harness can also request screenshots of this viewport.
const STEPS: &[&str] = &[
    "home",
    "library",
    "settings",
    "books",
    "music",
    "feeds",
    "interests",
    "blog",
    "devices",
    "ai",
    "nodes",
    "tools",
    "ledger",
    "sync",
    "music-wall",
    "music-playlist",
    "home",
    "search",
];
struct Smoke {
    done: Arc<AtomicBool>,
    start: Instant,
    step: usize,
    frame_no: u16,
    output: Option<PathBuf>,
}
impl Smoke {
    fn new(done: Arc<AtomicBool>) -> Self {
        Self {
            done,
            start: Instant::now(),
            step: 0,
            frame_no: 0,
            output: std::env::var_os("LITZ_PREVIEW_DIR").map(PathBuf::from),
        }
    }

    fn frame(&mut self, ctx: &egui::Context, app: &mut Shell) -> bool {
        if self.start.elapsed() > Duration::from_secs(45)
            || ctx.input(|i| i.viewport().close_requested())
        {
            ctx.send_viewport_cmd(egui::ViewportCommand::Close);
            return false;
        }
        if self.step == STEPS.len() {
            if app.shutdown().is_ok() {
                self.done.store(true, Ordering::Release);
            }
            ctx.send_viewport_cmd(egui::ViewportCommand::Close);
            return false;
        }
        let id = STEPS[self.step];
        if !app.smoke_step(id) {
            ctx.send_viewport_cmd(egui::ViewportCommand::Close);
            return false;
        }
        if self.frame_no == 0 && id == "music-wall" {
            ctx.set_theme(if std::env::var_os("LITZ_PREVIEW_COMPACT").is_some() {
                egui::Theme::Dark
            } else {
                egui::Theme::Light
            });
        } else if self.frame_no == 0 && id == "home" {
            ctx.set_theme(egui::ThemePreference::System);
        }
        self.frame_no += 1;
        let mut advance = self.frame_no >= 3;
        if let Some(dir) = &self.output {
            if self.frame_no == 3 {
                ctx.send_viewport_cmd(egui::ViewportCommand::Screenshot(egui::UserData::default()));
            }
            let shot = ctx.input(|i| {
                i.events.iter().find_map(|event| match event {
                    egui::Event::Screenshot {
                        image,
                        viewport_id: egui::ViewportId::ROOT,
                        ..
                    } => Some(image.clone()),
                    _ => None,
                })
            });
            advance = shot.is_some();
            if let Some(image) = shot {
                let path = dir.join(format!("{:02}-{id}.png", self.step));
                if write_capture(path, &image).is_err() {
                    ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                    return false;
                }
            }
        }
        if advance {
            self.step += 1;
            self.frame_no = 0;
        }
        ctx.request_repaint();
        true
    }
}

fn write_capture(path: PathBuf, shot: &egui::ColorImage) -> Result<(), Box<dyn std::error::Error>> {
    use image::ImageEncoder;
    let file = std::fs::File::create_new(path)?;
    let rgba: Vec<_> = shot
        .pixels
        .iter()
        .flat_map(egui::Color32::to_srgba_unmultiplied)
        .collect();
    image::codecs::png::PngEncoder::new_with_quality(
        std::io::BufWriter::new(file),
        image::codecs::png::CompressionType::Fast,
        image::codecs::png::FilterType::Adaptive,
    )
    .write_image(
        &rgba,
        shot.width() as u32,
        shot.height() as u32,
        image::ExtendedColorType::Rgba8,
    )?;
    Ok(())
}

#[cfg(all(test, windows))]
#[test]
fn vertical_wheel_scales_only_line_scrolling() {
    use egui::{
        vec2, Event, Modifiers,
        MouseWheelUnit::{Line, Page, Point},
    };
    let wheel = |unit, modifiers, y| Event::MouseWheel {
        unit,
        delta: vec2(0.5, y),
        modifiers,
    };
    let mut events = [
        wheel(Line, Modifiers::NONE, -1.),
        wheel(Line, Modifiers::NONE, 0.5),
        wheel(Line, Modifiers::SHIFT, -1.),
        wheel(Line, Modifiers::CTRL, -1.),
        wheel(Line, Modifiers::COMMAND, -1.),
        wheel(Point, Modifiers::NONE, 2.),
        wheel(Page, Modifiers::NONE, 1.),
    ];
    let original = events.clone();
    speed_up_vertical_wheel(&mut events);
    assert_eq!(events[0], wheel(Line, Modifiers::NONE, -2.5));
    assert_eq!(events[1], wheel(Line, Modifiers::NONE, 1.25));
    assert_eq!(events[2..], original[2..]);
}
