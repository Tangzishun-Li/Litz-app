use super::{paint, Shell};
use egui::{vec2, Align2, ColorImage, Context, IconData, TextureHandle, Ui, ViewportCommand};
use serde::{Deserialize, Serialize};

#[cfg(windows)]
mod links;
#[cfg(windows)]
pub(super) use links::Links;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum Choice {
    Flowers,
    Music,
    Stretch,
    #[serde(other)]
    Paws,
}

const ALL: [Choice; 4] = [
    Choice::Paws,
    Choice::Flowers,
    Choice::Music,
    Choice::Stretch,
];

impl Choice {
    fn title(self) -> &'static str {
        match self {
            Self::Paws => "搓手手",
            Self::Flowers => "捧花",
            Self::Music => "听音乐",
            Self::Stretch => "伸懒腰",
        }
    }

    fn png(self) -> &'static [u8] {
        match self {
            Self::Paws => include_bytes!("../../../docs/brand/Litz.png"),
            Self::Flowers => {
                include_bytes!("../../../app/src/main/res/drawable-nodpi/litz_flowers.png")
            }
            Self::Music => {
                include_bytes!("../../../app/src/main/res/drawable-nodpi/litz_music.png")
            }
            Self::Stretch => {
                include_bytes!("../../../app/src/main/res/drawable-nodpi/litz_stretch.png")
            }
        }
    }

    pub(super) fn decoded(self) -> IconData {
        let p = image::load_from_memory(self.png())
            .expect("packaged Litz icon")
            .thumbnail(128, 128)
            .into_rgba8();
        IconData {
            width: p.width(),
            height: p.height(),
            rgba: p.into_raw(),
        }
    }

    pub(super) fn texture(self, ctx: &Context) -> TextureHandle {
        let p = self.decoded();
        let image =
            ColorImage::from_rgba_unmultiplied([p.width as usize, p.height as usize], &p.rgba);
        ctx.load_texture(self.title(), image, egui::TextureOptions::LINEAR)
    }

    pub(super) fn apply_runtime(self, ctx: &Context) -> bool {
        ctx.send_viewport_cmd(ViewportCommand::Icon(Some(self.decoded().into())));
        #[cfg(all(target_os = "macos", not(test)))]
        return self.apply_dock();
        #[cfg(any(not(target_os = "macos"), test))]
        true
    }

    #[cfg(all(target_os = "macos", not(test)))]
    fn apply_dock(self) -> bool {
        use objc2::{class, msg_send, rc::Retained, runtime::AnyObject, MainThreadMarker};
        use objc2_foundation::NSData;
        let Some(_main) = MainThreadMarker::new() else {
            return false;
        };
        let data = NSData::with_bytes(self.png());
        // SAFETY: eframe owns NSApplication on the main thread. The image is
        // decoded from a bundled PNG; AppKit retains it for the running app.
        unsafe {
            let app: Retained<AnyObject> = msg_send![class!(NSApplication), sharedApplication];
            let allocated: objc2::rc::Allocated<AnyObject> = msg_send![class!(NSImage), alloc];
            let image: Option<Retained<AnyObject>> = msg_send![allocated, initWithData: &*data];
            let Some(image) = image else { return false };
            let _: () = msg_send![&app, setApplicationIconImage: &*image];
        }
        true
    }
}

impl Shell {
    pub(super) fn apply_icon(&mut self, ctx: &Context) {
        let choice = self.prefs.icon;
        self.art.logo = choice.texture(ctx);
        if self.store.is_preview() {
            return;
        }
        if !choice.apply_runtime(ctx) {
            self.notify("已更换应用内图标，程序坞图标未能更新。");
            return;
        }
        #[cfg(windows)]
        self.icon_links.request(choice, ctx.clone());
    }

    pub(super) fn icon_picker(&mut self, ui: &mut Ui) {
        ui.strong("应用图标");
        let tiles = self
            .art
            .icon_tiles
            .get_or_insert_with(|| ALL.map(|choice| choice.texture(ui.ctx())));
        let cols = if ui.available_width() >= 392. { 4 } else { 2 };
        let width = ((ui.available_width() - ui.spacing().item_spacing.x * (cols - 1) as f32)
            / cols as f32)
            .min(136.);
        for (row, items) in ALL.chunks(cols).enumerate() {
            ui.horizontal(|ui| {
                for (j, &choice) in items.iter().enumerate() {
                    let selected = choice == self.prefs.icon;
                    let active = if selected {
                        "使用中"
                    } else if choice == Choice::Paws {
                        "默认"
                    } else {
                        ""
                    };
                    let (rect, resp) =
                        ui.allocate_exact_size(vec2(width, 124.), egui::Sense::click());
                    resp.widget_info(|| {
                        egui::WidgetInfo::selected(
                            egui::WidgetType::RadioButton,
                            true,
                            selected,
                            choice.title(),
                        )
                    });
                    if resp.clicked() {
                        self.prefs.icon = choice;
                    }
                    if !ui.is_rect_visible(rect) {
                        continue;
                    }
                    let edge = if selected {
                        egui::Stroke::new(2_f32, paint::SEA)
                    } else if resp.hovered() || resp.has_focus() {
                        ui.visuals().widgets.hovered.bg_stroke
                    } else {
                        ui.visuals().window_stroke
                    };
                    let paint = ui.painter();
                    paint.rect(
                        rect,
                        14.,
                        ui.visuals().faint_bg_color,
                        edge,
                        egui::StrokeKind::Inside,
                    );
                    let center = rect.center_top();
                    let side = 64_f32.min(width - 8.);
                    egui::Image::new((tiles[row * cols + j].id(), vec2(side, side))).paint_at(
                        ui,
                        egui::Rect::from_center_size(center + vec2(0., 42.), vec2(side, side)),
                    );
                    paint.text(
                        center + vec2(0., 89.),
                        Align2::CENTER_CENTER,
                        choice.title(),
                        egui::FontId::proportional(15.),
                        ui.visuals().text_color(),
                    );
                    let tint = if selected {
                        if ui.visuals().dark_mode {
                            paint::MINT
                        } else {
                            paint::SEA
                        }
                    } else {
                        paint::quiet(ui)
                    };
                    paint.text(
                        center + vec2(0., 109.),
                        Align2::CENTER_CENTER,
                        active,
                        egui::FontId::proportional(12.),
                        tint,
                    );
                }
            });
        }
        if self.store.is_preview() {
            ui.weak("合成预览只更换应用内图标。");
        } else if cfg!(target_os = "macos") {
            ui.weak("仅此 Mac 生效。程序坞在 Litz 运行时使用所选图标，访达保留默认图标。");
        } else if cfg!(windows) {
            ui.weak("仅此电脑生效。更新窗口及指向当前程序的 Litz 桌面和开始菜单快捷方式。已固定的图标可能需要重新固定。");
        } else {
            ui.weak("仅更换本机窗口和应用内图标。");
        }
    }
}
