use super::*;
use base64::{engine::general_purpose::STANDARD, Engine};
use egui::{pos2, vec2, Color32, ColorImage, Rect, TextureHandle};

const BAD: &str = "小票原图已损坏或超出安全显示范围。";
const TILE: u32 = 1024;

/// Decode once per open sheet. Tile the source to avoid the GPU's maximum texture side
/// and keep decrypted receipts in memory unless the user explicitly exports one.
pub(super) struct Original {
    pixels: egui::Vec2,
    tiles: Vec<(egui::Vec2, TextureHandle)>,
    zoom: f32,
    bytes: usize,
    format: String,
    index: usize,
    count: usize,
}

impl Original {
    pub fn load(ctx: &egui::Context, album: &local::Receipt, index: usize) -> Result<Self> {
        let pic = album.images().nth(index).ok_or(CHANGED)?;
        let bytes = STANDARD.decode(&pic.content).map_err(|_| BAD)?;
        require(bytes.len() <= 4 << 20, BAD)?;
        let mut reader = image::ImageReader::new(std::io::Cursor::new(&bytes))
            .with_guessed_format()
            .map_err(|_| BAD)?;
        let mut limits = image::Limits::default();
        limits.max_image_width = Some(7000);
        limits.max_image_height = Some(7000);
        limits.max_alloc = Some(72 << 20);
        reader.limits(limits);
        let img = reader.decode().map_err(|_| BAD)?;
        let (w, h) = (img.width(), img.height());
        require(
            w != 0 && h != 0 && u64::from(w) * u64::from(h) <= 18 * 1024 * 1024,
            BAD,
        )?;
        let mut tiles = Vec::new();
        for y in (0..h).step_by(TILE as usize) {
            for x in (0..w).step_by(TILE as usize) {
                let (tw, th) = ((w - x).min(TILE), (h - y).min(TILE));
                let pixels = img.crop_imm(x, y, tw, th).into_rgba8();
                let data =
                    ColorImage::from_rgba_unmultiplied([tw as usize, th as usize], pixels.as_raw());
                tiles.push((
                    vec2(x as f32, y as f32),
                    ctx.load_texture("local-receipt", data, egui::TextureOptions::LINEAR),
                ));
            }
        }
        Ok(Self {
            index,
            count: album.count(),
            pixels: vec2(w as f32, h as f32),
            tiles,
            zoom: 0.,
            bytes: bytes.len(),
            format: pic.format.to_uppercase(),
        })
    }

    pub fn save(&self, album: &local::Receipt) -> Result<bool> {
        let pic = album.images().nth(self.index).ok_or(CHANGED)?;
        let data = STANDARD.decode(&pic.content).map_err(|_| BAD)?;
        let ext = match image::guess_format(&data).map_err(|_| BAD)? {
            image::ImageFormat::Jpeg => "jpg",
            image::ImageFormat::Png => "png",
            image::ImageFormat::WebP => "webp",
            _ => return Err(BAD),
        };
        export_local(
            &format!("Litz-receipt-{}.{}", self.index + 1, ext),
            ext,
            &data,
        )
    }

    pub fn show(&mut self, ui: &mut Ui, a: &mut Action) {
        card(ui, |ui| {
            let size = vec2(
                ui.available_width().max(1.),
                (ui.ctx().screen_rect().height() * 0.62).max(120.),
            );
            let fit = (size.x / self.pixels.x).min(size.y / self.pixels.y).min(1.);
            ui.horizontal_wrapped(|ui| {
                title(ui, format!("小票原图  {} / {}", self.index + 1, self.count));
                if self.index > 0 && button(ui, "上一张") {
                    *a = Action::Tool(Run::Slide(self.index - 1));
                }
                if self.index + 1 < self.count && button(ui, "下一张") {
                    *a = Action::Tool(Run::Slide(self.index + 1));
                }
                muted(
                    ui,
                    format!(
                        "{}  ·  {} × {}  ·  {} KiB",
                        self.format,
                        self.pixels.x,
                        self.pixels.y,
                        self.bytes.div_ceil(1024)
                    ),
                );
                if button(ui, "适应窗口") {
                    self.zoom = 0.;
                }
                if button(ui, "原始尺寸") {
                    self.zoom = 1.;
                }
                let current = if self.zoom == 0. { fit } else { self.zoom };
                if button(ui, "缩小") {
                    self.zoom = (current / 1.35).max(0.04);
                }
                if button(ui, "放大") {
                    self.zoom = (current * 1.35).min(5.);
                }
            });
            ui.horizontal_wrapped(|ui| {
                if button(ui, "另存当前原图") {
                    *a = Action::Tool(Run::SaveOriginal);
                }
                muted(ui, "原图将以明文保存，可能包含位置等拍摄信息。");
            });
            let scale = if self.zoom == 0. { fit } else { self.zoom };
            egui::ScrollArea::both()
                .id_salt("local-receipt-original")
                .max_height(size.y)
                .auto_shrink([false, true])
                .show(ui, |ui| {
                    let (rect, _) =
                        ui.allocate_exact_size(self.pixels * scale, egui::Sense::hover());
                    for (offset, texture) in &self.tiles {
                        let region = Rect::from_min_size(
                            rect.min + *offset * scale,
                            texture.size_vec2() * scale,
                        );
                        if ui.is_rect_visible(region) {
                            ui.painter().image(
                                texture.id(),
                                region,
                                Rect::from_min_max(pos2(0., 0.), pos2(1., 1.)),
                                Color32::WHITE,
                            );
                        }
                    }
                });
        });
    }
}
