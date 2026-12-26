//! Only aggregates are rendered here. Never capture the desktop, a window or ledger labels.
use super::report::{annual_start, Series};
use super::*;
use egui::{Color32, FontId, TextureHandle};
use image::{ImageEncoder, Rgb, RgbImage};

const W: u32 = 1080;
const H: u32 = 1350;
const FAIL: &str = "无法生成本机分享卡。请关闭预览后再试。";
type Color = [u8; 3];
const WHITE: Color = [255, 255, 255];
const TEXT: Color = [26, 45, 55];
const MUTED: Color = [87, 105, 117];

pub(super) struct Poster {
    series: Series,
    annual: bool,
    currency: String,
    income: bool,
    palette: usize,
    image: Option<TextureHandle>,
    png: Vec<u8>,
}

impl Poster {
    pub fn new(ctx: &egui::Context, book: &LocalBook, w: Window, annual: bool) -> Result<Self> {
        let from = if annual { annual_start(w) } else { w.first };
        let through = if annual {
            from + Months::new(12)
        } else {
            w.limit
        };
        let to = (through - Days::new(1)).min(Local::now().date_naive());
        require(
            local::currency_code(&book.currency) && from <= to,
            "只能生成已经开始的账期分享卡。",
        )?;
        let (series, _) = Series::collect(book, from, to, if annual { 4 } else { 0 });
        require(series.records != 0, "所选账期截至今天还没有流水。")?;
        let mut poster = Self {
            series,
            annual,
            currency: book.currency.clone(),
            income: false,
            palette: 0,
            image: None,
            png: Vec::new(),
        };
        poster.render(ctx)?;
        Ok(poster)
    }

    fn render(&mut self, ctx: &egui::Context) -> Result<()> {
        self.image = None;
        self.png.clear();
        let pixels = self.page().finish(ctx);
        let mut png = Vec::new();
        image::codecs::png::PngEncoder::new(&mut png)
            .write_image(pixels.as_raw(), W, H, image::ExtendedColorType::Rgb8)
            .map_err(|_| FAIL)?;
        let image = egui::ColorImage::from_rgb([W as usize, H as usize], pixels.as_raw());
        self.image =
            Some(ctx.load_texture("ledger-share-preview", image, egui::TextureOptions::LINEAR));
        self.png = png;
        Ok(())
    }

    pub fn show(&mut self, ui: &mut Ui, a: &mut Action) {
        card(ui, |ui| {
            let previous = (self.palette, self.income);
            ui.horizontal_wrapped(|ui| {
                title(
                    ui,
                    if self.annual {
                        "年度分享卡"
                    } else {
                        "月度分享卡"
                    },
                );
                for (i, label) in ["青瓷", "暮蓝", "秋橙"].into_iter().enumerate() {
                    ui.selectable_value(&mut self.palette, i, label);
                }
                ui.checkbox(&mut self.income, "显示收入与结余");
            });
            if previous != (self.palette, self.income) {
                // A failed refresh must also invalidate the previous, possibly less private image.
                let _ = self.render(ui.ctx());
            }
            muted(ui,"卡片包含汇总金额和日期，不含账本名、账户、分类、备注、小票或编号。保存的 PNG 为明文图片，仅写入你选择的位置。");
            if let Some(texture) = &self.image {
                ui.horizontal_wrapped(|ui| {
                    if primary(ui, "保存 PNG 到本机") {
                        *a = Action::Tool(Run::SavePoster);
                    }
                    if button(ui, "返回") {
                        *a = Action::Back;
                    }
                    muted(ui, "1080 × 1350");
                });
                let width = ui
                    .available_width()
                    .min(530.)
                    .min((ui.ctx().screen_rect().height() * 0.51).max(260.));
                ui.vertical_centered(|ui| {
                    ui.image((texture.id(), egui::vec2(width, width * H as f32 / W as f32)));
                });
            } else {
                muted(ui, FAIL);
            }
        });
    }

    pub fn save(&self) -> Result<bool> {
        require(self.image.is_some() && !self.png.is_empty(), FAIL)?;
        let stamp = self
            .series
            .from
            .format(if self.annual { "%Y" } else { "%Y-%m" });
        export_local(&format!("Litz-{stamp}.png"), "png", &self.png)
    }

    fn page(&self) -> Page {
        let (main, glow, accent, paper) = match self.palette {
            1 => (
                [29, 50, 104],
                [53, 84, 156],
                [164, 210, 255],
                [238, 242, 251],
            ),
            2 => (
                [137, 55, 34],
                [182, 84, 40],
                [255, 213, 147],
                [253, 243, 232],
            ),
            _ => (
                [6, 81, 75],
                [15, 119, 105],
                [154, 238, 198],
                [235, 245, 241],
            ),
        };
        let s = &self.series;
        let cur = &self.currency;
        let mut page = Page {
            canvas: RgbImage::from_pixel(W, H, Rgb(paper)),
            labels: Vec::new(),
        };
        page.rect(0, 0, 1080, 590, 0, main);
        page.rect(678, -330, 780, 780, 390, glow);
        page.rect(792, -167, 600, 600, 300, main);
        page.rect(925, 155, 42, 42, 21, accent);
        page.rect(866, 225, 14, 14, 7, WHITE);
        page.rect(972, 277, 26, 26, 13, glow);
        page.text(74, 72, 33, 570, accent, "LITZ     /     蜜蜂记账");
        let headline = if self.annual {
            format!("{}  年度账单", s.from.year())
        } else {
            format!("{} 年 {} 月账单", s.from.year(), s.from.month())
        };
        page.text(74, 163, 65, 770, WHITE, headline);
        page.text(
            74,
            235,
            29,
            895,
            accent,
            format!("{}   —   {}", s.from, s.to),
        );
        page.text(74, 328, 31, 900, WHITE, "总支出");
        page.text(72, 412, 85, 940, WHITE, money(s.sum.expense, cur));

        page.rect(56, 505, 968, 213, 34, WHITE);
        page.rect(538, 549, 2, 126, 1, paper);
        let cells = if self.income {
            [
                ("收入", money(s.sum.income, cur)),
                ("结余", money(s.sum.income - s.sum.expense, cur)),
            ]
        } else {
            [
                ("记账天数", format!("{} 天", s.active)),
                ("流水笔数", format!("{} 笔", s.records)),
            ]
        };
        for (i, (label, value)) in cells.into_iter().enumerate() {
            let x = 98 + i as i32 * 484;
            page.text(x, 565, 30, 390, MUTED, label);
            page.text(x, 641, 52, 390, main, value);
        }

        page.rect(56, 746, 968, 363, 34, WHITE);
        page.text(
            98,
            805,
            35,
            333,
            TEXT,
            if self.annual {
                "每月支出"
            } else {
                "每日支出"
            },
        );
        let peak = s.spans.iter().map(|b| b.sum.expense).max().unwrap_or(0);
        page.right(
            978,
            805,
            28,
            532,
            MUTED,
            format!("最高  {}", money(peak, cur)),
        );
        let n = s.spans.len().max(1) as i32;
        let plot = 886;
        for i in 0..=3 {
            page.rect(97, 866 + i * 52, plot, 2, 1, paper);
        }
        for (i, b) in s.spans.iter().enumerate() {
            let idx = i as i32;
            let high = if peak == 0 {
                0
            } else {
                (b.sum.expense as f64 / peak as f64 * 158.).round() as i32
            };
            let bar = (plot / n - 7).clamp(6, 49);
            let center = 97 + (2 * idx + 1) * plot / (2 * n);
            let color = if high == 0 {
                paper
            } else if b.sum.expense == peak {
                main
            } else {
                glow
            };
            page.rect(
                center - bar / 2,
                1024 - high.max(4),
                bar,
                high.max(4),
                6,
                color,
            );
            let step = (n + 7) / 8;
            if idx % step == 0 {
                let caption = if self.annual {
                    format!("{}月", b.from.month())
                } else {
                    format!("{}/{}", b.from.month(), b.from.day())
                };
                page.center(center, 1061, 22, 75, MUTED, caption);
            }
        }

        let average = if self.annual {
            s.sum.expense / n as Amount
        } else {
            s.sum.expense / Amount::from((s.to - s.from).num_days() + 1)
        };
        page.text(
            80,
            1172,
            30,
            438,
            MUTED,
            if self.annual {
                "月均支出"
            } else {
                "日均支出"
            },
        );
        page.text(
            80,
            1235,
            42,
            434,
            main,
            super::super::model::money(average, cur),
        );
        page.text(588, 1172, 30, 396, MUTED, "最长连续记账");
        page.text(588, 1235, 42, 396, main, format!("{} 天", s.longest));
        let caption = if self.income {
            format!("记账 {} 天   ·   共 {} 笔", s.active, s.records)
        } else {
            "收入与结余已隐藏".into()
        };
        page.text(80, 1302, 24, 494, MUTED, caption);
        page.right(1000, 1302, 24, 430, MUTED, "按记账时汇率折算  ·  不含转账");
        page
    }
}

struct Label {
    x: i32,
    y: i32,
    size: u32,
    width: u32,
    align: f32,
    color: Color,
    text: String,
}

struct Page {
    canvas: RgbImage,
    labels: Vec<Label>,
}

impl Page {
    fn rect(&mut self, x: i32, y: i32, width: i32, height: i32, radius: i32, color: Color) {
        let r = radius.min(width / 2).min(height / 2).max(0);
        for yy in y.max(0)..(y + height).min(H as i32) {
            let dy = (r - (yy - y).min(y + height - 1 - yy)).max(0);
            let inset = r - ((r * r - dy * dy) as f32).sqrt().round() as i32;
            let start = (x + inset).clamp(0, W as i32);
            let end = (x + width - inset).clamp(start, W as i32);
            let row = yy as usize * W as usize;
            let bytes: &mut [u8] = self.canvas.as_mut();
            for px in
                bytes[(row + start as usize) * 3..(row + end as usize) * 3].chunks_exact_mut(3)
            {
                px.copy_from_slice(&color);
            }
        }
    }

    fn text(
        &mut self,
        x: i32,
        y: i32,
        size: u32,
        width: u32,
        color: Color,
        text: impl Into<String>,
    ) {
        self.labels.push(Label {
            x,
            y,
            size,
            width,
            align: 0.,
            color,
            text: text.into(),
        });
    }
    fn center(
        &mut self,
        x: i32,
        y: i32,
        size: u32,
        width: u32,
        color: Color,
        text: impl Into<String>,
    ) {
        self.labels.push(Label {
            x,
            y,
            size,
            width,
            align: 0.5,
            color,
            text: text.into(),
        });
    }
    fn right(
        &mut self,
        x: i32,
        y: i32,
        size: u32,
        width: u32,
        color: Color,
        text: impl Into<String>,
    ) {
        self.labels.push(Label {
            x,
            y,
            size,
            width,
            align: 1.,
            color,
            text: text.into(),
        });
    }

    // Rasterize only the curated text above with the application's registered fonts.
    // Rendering in physical pixels keeps the exported resolution independent of Windows DPI.
    fn finish(mut self, ctx: &egui::Context) -> RgbImage {
        let density = ctx.pixels_per_point().max(0.1);
        ctx.fonts(|fonts| {
            let layouts: Vec<_> = self
                .labels
                .iter()
                .map(|label| {
                    let mut size = label.size as f32 / density;
                    let layout = |pt| {
                        fonts.layout_no_wrap(
                            label.text.clone(),
                            FontId::proportional(pt),
                            Color32::WHITE,
                        )
                    };
                    let mut galley = layout(size);
                    for _ in 0..3 {
                        let measure = galley.size().x * density;
                        if measure <= label.width as f32 {
                            break;
                        }
                        size *= label.width as f32 / measure * 0.97;
                        galley = layout(size);
                    }
                    galley
                })
                .collect();
            let atlas = fonts.texture_atlas();
            let atlas = atlas.lock();
            let map = atlas.image();
            for (label, galley) in self.labels.iter().zip(layouts) {
                let left = label.x as f32 - galley.size().x * density * label.align;
                let top = label.y as f32 - galley.size().y * density / 2.;
                for glyph in galley.rows.iter().flat_map(|line| &line.glyphs) {
                    let uv = glyph.uv_rect;
                    let x = (left + (glyph.pos.x + uv.offset.x) * density).round() as i32;
                    let y = (top + (glyph.pos.y + uv.offset.y) * density).round() as i32;
                    for v in uv.min[1]..uv.max[1] {
                        let py = y + i32::from(v - uv.min[1]);
                        if !(0..H as i32).contains(&py) {
                            continue;
                        }
                        for u in uv.min[0]..uv.max[0] {
                            let px = x + i32::from(u - uv.min[0]);
                            if !(0..W as i32).contains(&px) {
                                continue;
                            }
                            let index = usize::from(v) * map.size[0] + usize::from(u);
                            let Some(&alpha) = map.pixels.get(index) else {
                                continue;
                            };
                            if alpha <= 0. {
                                continue;
                            }
                            let alpha = alpha.clamp(0., 1.).powf(0.75);
                            let pixel = self.canvas.get_pixel_mut(px as u32, py as u32);
                            for (out, c) in pixel.0.iter_mut().zip(label.color) {
                                *out = (f32::from(*out) * (1. - alpha) + f32::from(c) * alpha)
                                    .round() as u8;
                            }
                        }
                    }
                }
            }
        });
        self.canvas
    }
}
