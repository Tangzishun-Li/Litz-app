//! Compact, keyboard-focusable rows. All painted text is clipped to its own
//! column, and every click target has a text label for accessibility.
use super::*;
use egui::{vec2, Align2, FontId, Response, StrokeKind, WidgetInfo, WidgetType};

pub(super) fn muted(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(169, 194, 206)
    } else {
        Color32::from_rgb(84, 106, 119)
    }
}

fn text(ui: &Ui, rect: Rect, s: &str, size: f32, rows: usize, color: Color32) -> f32 {
    if rect.width() < 1. {
        return 0.;
    }
    let mut job =
        egui::text::LayoutJob::simple_singleline(s.to_owned(), FontId::proportional(size), color);
    job.wrap.max_width = rect.width();
    job.wrap.max_rows = rows;
    job.wrap.break_anywhere = true;
    let galley = ui.fonts(|f| f.layout_job(job));
    let y = if rows == 1 {
        (rect.height() - galley.size().y) * 0.5
    } else {
        0.
    };
    let height = galley.size().y;
    ui.painter_at(rect)
        .galley(rect.min + vec2(0., y), galley, color);
    height
}

fn target(ui: &Ui, rect: Rect, id: &str, label: &str, selected: Option<bool>) -> Response {
    let hit = ui
        .interact(rect, ui.id().with(id), Sense::click())
        .on_hover_cursor(egui::CursorIcon::PointingHand);
    hit.widget_info(|| match selected {
        Some(value) => WidgetInfo::selected(WidgetType::RadioButton, ui.is_enabled(), value, label),
        None => WidgetInfo::labeled(WidgetType::Button, ui.is_enabled(), label),
    });
    // Hover must not obscure the reading stripe or turn a preview into an open row.
    if (hit.hovered() || hit.has_focus()) && selected != Some(true) {
        let fill = if selected.is_some() {
            ui.visuals()
                .window_fill
                .lerp_to_gamma(ui.visuals().window_stroke.color, 0.4)
        } else {
            ui.visuals().widgets.hovered.weak_bg_fill
        };
        ui.painter().rect_filled(rect, 6, fill);
    }
    if hit.has_focus() {
        ui.painter()
            .rect_stroke(rect, 5, ui.visuals().selection.stroke, StrokeKind::Inside);
    }
    hit
}

fn selection(ui: &Ui, rect: Rect, selected: bool) {
    if selected {
        ui.painter()
            .rect_filled(rect, 6, ui.visuals().selection.bg_fill);
        let marker = Rect::from_min_size(rect.min + vec2(0., 6.), vec2(3., rect.height() - 12.));
        ui.painter().rect_filled(marker, 2, accent(ui));
    }
}

#[derive(Clone, Copy)]
pub(super) enum Branch {
    All,
    Group { collapsed: Option<bool> },
    Source { nested: bool },
}

pub(super) enum Nav {
    Select,
    Toggle,
}

pub(super) const TREE_HEIGHT: f32 = 34.;

pub(super) fn tree(
    ui: &mut Ui,
    branch: Branch,
    name: &str,
    count: usize,
    selected: bool,
) -> Option<Nav> {
    let (rect, _) = ui.allocate_exact_size(vec2(ui.available_width(), TREE_HEIGHT), Sense::hover());
    let label = format!("{name} · 未读 {count} 篇");
    selection(ui, rect, selected);
    let mut button = rect;
    let mut start = 9.;
    let mut action = None;
    let ink = if selected {
        accent(ui)
    } else if matches!(branch, Branch::Source { .. }) && count == 0 {
        muted(ui)
    } else {
        ui.visuals().text_color()
    };
    if let Branch::Group {
        collapsed: Some(folded),
    } = branch
    {
        let toggle = Rect::from_min_size(rect.min, vec2(24., TREE_HEIGHT));
        let hint = if folded {
            "展开分组"
        } else {
            "收起分组"
        };
        if target(ui, toggle, "fold", &format!("{hint} · {name}"), None)
            .on_hover_text(hint)
            .clicked()
        {
            action = Some(Nav::Toggle);
        }
        let d = if folded { vec2(0., 4.) } else { vec2(4., 0.) };
        let offset = if folded { vec2(2., 0.) } else { vec2(0., 2.) };
        let at = toggle.center();
        ui.painter().line(
            vec![at - d - offset, at + offset, at + d - offset],
            egui::Stroke::new(1.5, ink),
        );
        start = 26.;
        button.min.x = toggle.right();
    }
    let response = target(ui, button, "pick", &label, Some(selected));
    if response.on_hover_text(&label).clicked() {
        action = Some(Nav::Select);
    }
    if let Branch::Source { nested } = branch {
        start = if nested { 35. } else { 21. };
        let center = rect.left_center() + vec2(start - 10., 0.);
        if count == 0 {
            ui.painter()
                .circle_stroke(center, 2.8, egui::Stroke::new(1., muted(ui)));
        } else {
            ui.painter().circle_filled(center, 3., accent(ui));
        }
    }
    let mut name_rect = rect;
    name_rect.min.x += start;
    name_rect.max.x -= 6.;
    if count > 0 {
        let bounds = ui.painter().text(
            rect.right_center() - vec2(6., 0.),
            Align2::RIGHT_CENTER,
            count,
            FontId::proportional(13.),
            accent(ui),
        );
        name_rect.max.x = bounds.left() - 5.;
    }
    let size = if matches!(branch, Branch::Source { .. }) {
        14.
    } else {
        15.5
    };
    text(ui, name_rect, name, size, 1, ink);
    action
}

pub(super) enum Intent {
    Read,
    Source,
    Mark(Flag),
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum State {
    Idle,
    Preview,
    Reading,
}

pub(super) fn height(summaries: bool) -> f32 {
    if summaries {
        104.
    } else {
        84.
    }
}

pub(super) fn article(
    ui: &mut Ui,
    images: &mut Pictures,
    cache: Option<&Cache>,
    row: &Entry,
    source: &Source,
    summaries: bool,
    state: State,
) -> Option<Intent> {
    let (rect, _) = ui.allocate_exact_size(
        vec2(ui.available_width(), height(summaries)),
        Sense::hover(),
    );
    let mut result = None;
    let name = display_name(source);
    let status = if row.read { "已读" } else { "未读" };
    let mode = match state {
        State::Idle => "",
        State::Preview => "预览 · ",
        State::Reading => "阅读中 · ",
    };
    let label = format!("{mode}{status} · {name} · {}", row.title);
    let ink = ui.visuals().text_color();
    let secondary = muted(ui);
    let selected = state != State::Idle;
    selection(ui, rect, state == State::Reading);
    let mut top = rect.shrink2(vec2(7., 4.));
    top.max.y = top.top() + 26.;
    let mut main = rect;
    main.min.y = top.bottom();
    let read = target(ui, main, "article", &label, Some(selected));
    if read.on_hover_text(&row.title).clicked() {
        result = Some(Intent::Read);
    }

    let star = Rect::from_min_size(top.right_top() - vec2(26., 0.), vec2(26., 26.));
    let read_flag = star.translate(vec2(-26., 0.));
    let star_hint = if row.starred {
        "移除星标"
    } else {
        "添加星标"
    };
    if target(ui, star, "star", star_hint, None)
        .on_hover_text(star_hint)
        .clicked()
    {
        result = Some(Intent::Mark(Flag::Star));
    }
    toolbar::star(ui, star.center(), row.starred, secondary);
    let hint = if row.read {
        "标为未读"
    } else {
        "标为已读"
    };
    if target(ui, read_flag, "read", hint, None)
        .on_hover_text(hint)
        .clicked()
    {
        result = Some(Intent::Mark(Flag::Read));
    }
    if row.read {
        ui.painter()
            .circle_stroke(read_flag.center(), 3.5, egui::Stroke::new(1., secondary));
    } else {
        ui.painter()
            .circle_filled(read_flag.center(), 4., accent(ui));
    }

    top.max.x = read_flag.left() - 4.;
    if row.date > 0 {
        let date = ui.painter().text(
            top.right_center(),
            Align2::RIGHT_CENTER,
            time_label(row.date),
            FontId::proportional(12.5),
            secondary,
        );
        top.max.x = date.left() - 5.;
    }
    if target(ui, top, "source", &format!("仅看来源 · {name}"), None)
        .on_hover_text(&source.title)
        .clicked()
    {
        result = Some(Intent::Source);
    }
    let icon = Rect::from_center_size(top.left_center() + vec2(12., 0.), Vec2::splat(20.));
    thumb(ui, images, cache, &source.icon, name, icon);
    top.min.x = icon.right() + 6.;
    text(ui, top, name, 13., 1, secondary);

    let mut copy = main.shrink2(vec2(10., 4.));
    if cache.is_some() && !row.thumbnail.is_empty() {
        let size = preview_size(copy.width()).unwrap_or(vec2(62., 54.));
        let size = size * (copy.height() / size.y).min(1.);
        let cover = Rect::from_min_size(copy.right_top() - vec2(size.x, 0.), size);
        thumb(ui, images, cache, &row.thumbnail, name, cover);
        copy.max.x = cover.left() - 8.;
    }
    let mut title = copy;
    title.max.y = (title.top() + 43.).min(copy.bottom());
    let title_ink = if row.read && !selected {
        secondary
    } else {
        ink
    };
    let used = text(ui, title, &row.title, 17., 2, title_ink);
    if summaries && !row.summary.is_empty() {
        let mut excerpt = copy;
        excerpt.min.y += used.min(title.height()) + 3.;
        let lines = if excerpt.height() >= 34. { 2 } else { 1 };
        text(ui, excerpt, &row.summary, 14., lines, secondary);
    }
    if state == State::Preview {
        let outline = accent(ui).lerp_to_gamma(ui.visuals().window_fill, 0.22);
        ui.painter().rect_stroke(
            rect,
            6,
            egui::Stroke::new(1.25, outline),
            StrokeKind::Inside,
        );
    } else if !selected {
        ui.painter().line_segment(
            [
                rect.left_bottom() + vec2(8., 0.),
                rect.right_bottom() - vec2(8., 0.),
            ],
            egui::Stroke::new(
                1.,
                ui.visuals()
                    .window_stroke
                    .color
                    .lerp_to_gamma(ui.visuals().window_fill, 0.42),
            ),
        );
    }
    result
}
