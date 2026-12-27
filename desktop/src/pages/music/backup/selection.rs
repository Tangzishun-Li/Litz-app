//! A selection lives only as long as the inspected playlist, inventory and proof.
use super::*;
use std::collections::BTreeSet;

#[cfg(test)]
mod tests;

const LIMIT: usize = 100;
const PAGE: usize = 8;

#[derive(Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Reason {
    Found,
    Queued,
    Missing,
    Failed,
    Removed,
    Manual,
    Verify,
    Deferred,
}

impl Reason {
    fn eligible(self) -> bool {
        matches!(self, Self::Missing | Self::Failed | Self::Removed)
    }
}

#[derive(Deserialize)]
pub(super) struct Item {
    key: String,
    name: String,
    artist: String,
    reason: Reason,
    detail: String,
}

impl Item {
    fn title(&self) -> String {
        if self.artist.is_empty() {
            self.name.clone()
        } else {
            format!("{} · {}", self.name, self.artist)
        }
    }

    // Do not render arbitrary upstream diagnostics or identifiers.
    fn why(&self) -> &'static str {
        use Reason::*;
        match (self.reason, self.detail.as_str()) {
            (Found, "marker") => "已入库 · 找到对应文件标记",
            (Found, _) => "已入库 · 已核对文件标签",
            (Queued, "working") => "飞牛正在处理，请勿重复提交",
            (Queued, _) => "正在队列中等待飞牛领取",
            (Missing, _) => "扫描未找到对应文件，可补入",
            (Removed, _) => "曾写入，最近扫描时文件缺失，可补入",
            (Failed, "unavailable") => "上次失败 · 音源暂不可用，请先核对授权",
            (Failed, "storage") => "上次失败 · 请检查飞牛可用空间和写入权限",
            (Failed, "invalid") => "上次失败 · 无法验证音频文件",
            (Failed, "timeout") => "上次失败 · 连接超时，可重试",
            (Failed, "engine") => "上次失败 · 请检查飞牛接收端",
            (Failed, _) => "上次失败 · 未取得具体原因，请检查入库任务",
            (Verify, "written_after_scan") => "上次扫描后已写入，请重新扫描确认",
            (Verify, _) => "文件尚待核实，请重新扫描",
            (Manual, "ambiguous") => "同名或版本不明确，请手动核对",
            (Manual, "album_mismatch") => "同名同歌手，专辑不同或缺失，请核对版本",
            (Manual, "account") => "账号已变化，请核对账号和原任务",
            (Manual, "revoked") => "已撤销，请先核对原任务",
            (Manual, "quality_rights" | "quality_paid" | "quality_preview") => {
                "指定音质授权不足，请核对播放与保存权限"
            }
            (Manual, "quality_limit") => "指定音质超出限制，请核对原任务",
            (Manual, "quality_receiver" | "quality_format" | "quality_unsupported") => {
                "接收端或格式不支持指定音质，请检查原任务"
            }
            (Manual, "quality_lossless_disabled") => "无损音质未启用，请核对原任务",
            (Manual, "quality" | "quality_upstream" | "quality_unavailable") => {
                "指定音质暂不可用，请核对原任务"
            }
            (Manual, _) => "需要手动核对，请查看入库任务",
            (Deferred, _) => "等待后续批次，请勿重复提交",
        }
    }
}

impl Audit {
    pub(super) fn valid_items(&self, groups: [usize; 8]) -> bool {
        if self.items.len() != self.total {
            return false;
        }
        let mut counts = [0; 8];
        let mut keys = BTreeSet::new();
        for item in &self.items {
            if !hex(&item.key, 24)
                || !keys.insert(&item.key)
                || item.name.trim().is_empty()
                || item.name.chars().count() > 80
                || item.artist.chars().count() > 64
                || item
                    .name
                    .chars()
                    .chain(item.artist.chars())
                    .any(char::is_control)
                || item.detail.len() > 64
            {
                return false;
            }
            counts[item.reason as usize] += 1;
        }
        counts == groups
    }
}

#[derive(Default)]
pub(super) struct Selection {
    selected: BTreeSet<String>,
    search: String,
    filter: Filter,
    page: usize,
}

#[derive(Clone, Copy, Default, PartialEq, Eq)]
enum Filter {
    #[default]
    All,
    Eligible,
    Failed,
    Blocked,
    Selected,
}

impl Selection {
    pub(super) fn len(&self) -> usize {
        self.selected.len()
    }

    pub(super) fn receipt_matches(&self, status: &Status) -> bool {
        if !status.issue.is_empty() {
            return status.added == 0;
        }
        status.selective
            && status.added == self.len()
            && self.len() > 0
            && status.audit.as_ref().is_some_and(|audit| {
                audit
                    .items
                    .iter()
                    .filter(|item| {
                        self.selected.contains(&item.key)
                            && item.reason == Reason::Queued
                            && item.detail == "waiting"
                    })
                    .count()
                    == self.len()
            })
    }

    pub(super) fn keys(&self, s: &Status) -> Outcome<&BTreeSet<String>> {
        if !s.selective || !(1..=LIMIT).contains(&self.len()) {
            return Err(INVALID);
        }
        let matched = s
            .repair()
            .ok_or(INVALID)?
            .items
            .iter()
            .filter(|item| item.reason.eligible() && self.selected.contains(&item.key))
            .count();
        (matched == self.len())
            .then_some(&self.selected)
            .ok_or(INVALID)
    }

    pub(super) fn review(&self, ui: &mut Ui, s: &Status) -> bool {
        let (Ok(keys), Some(audit)) = (self.keys(s), s.repair()) else {
            return false;
        };
        ui.strong(format!("仅将所选 {} 首交给飞牛", keys.len()));
        ui.label("请确认你有权保存以下全部歌曲。本次不改变自动同步设置。");
        for (i, item) in audit
            .items
            .iter()
            .filter(|r| keys.contains(&r.key))
            .enumerate()
        {
            ui.label(format!("{}. {}", i + 1, item.title()));
        }
        true
    }

    fn rows<'a>(&self, a: &'a Audit) -> Vec<&'a Item> {
        let search = self.search.trim().to_lowercase();
        a.items
            .iter()
            .filter(|item| {
                let matched = match self.filter {
                    Filter::All => true,
                    Filter::Eligible => item.reason.eligible(),
                    Filter::Failed => item.reason == Reason::Failed,
                    Filter::Blocked => matches!(item.reason, Reason::Manual | Reason::Verify),
                    Filter::Selected => self.selected.contains(&item.key),
                };
                matched && (search.is_empty() || item.title().to_lowercase().contains(&search))
            })
            .collect()
    }

    pub(super) fn show(&mut self, ui: &mut Ui, a: &Audit, allowed: bool) -> bool {
        let mut review = false;
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.strong("逐首核对");
            if allowed {
                ui.label("仅补入勾选的歌曲，最多 100 首。刷新或重新扫描会清空选择。");
            } else if a.fill() > 0 {
                ui.label("暂时不能补入，请检查飞牛连接和同步状态，恢复后重新核对。");
            }
            if ui
                .add(
                    egui::TextEdit::singleline(&mut self.search)
                        .hint_text("搜索歌名或歌手")
                        .char_limit(144)
                        .desired_width((ui.available_width() - 16.).max(1.)),
                )
                .changed()
            {
                self.page = 0;
            }
            ui.horizontal_wrapped(|ui| {
                for (value, name) in [
                    (Filter::All, "全部"),
                    (Filter::Eligible, "可补入"),
                    (Filter::Failed, "上次失败"),
                    (Filter::Blocked, "待核对"),
                    (Filter::Selected, "已选"),
                ] {
                    if ui.selectable_value(&mut self.filter, value, name).changed() {
                        self.page = 0;
                    }
                }
            });
            let rows = self.rows(a);
            let pages = rows.len().div_ceil(PAGE).max(1);
            self.page = self.page.min(pages - 1);
            if rows.is_empty() {
                ui.label("没有符合条件的歌曲。");
            }
            for item in rows.iter().skip(self.page * PAGE).take(PAGE) {
                ui.separator();
                if allowed && item.reason.eligible() {
                    let mut checked = self.selected.contains(&item.key);
                    let enabled = checked || self.len() < LIMIT;
                    if ui
                        .add_enabled(enabled, egui::Checkbox::new(&mut checked, item.title()))
                        .changed()
                    {
                        if checked {
                            self.selected.insert(item.key.clone());
                        } else {
                            self.selected.remove(&item.key);
                        }
                    }
                } else {
                    ui.label(item.title());
                }
                ui.label(RichText::new(item.why()).weak());
            }
            if pages > 1 {
                ui.horizontal_wrapped(|ui| {
                    ui.label(format!(
                        "{} 首 · 第 {} / {} 页",
                        rows.len(),
                        self.page + 1,
                        pages
                    ));
                    if self.page > 0 && link(ui, "上一页").clicked() {
                        self.page -= 1;
                    }
                    if self.page + 1 < pages && link(ui, "下一页").clicked() {
                        self.page += 1;
                    }
                });
            }
            if self.len() > 0 {
                ui.horizontal_wrapped(|ui| {
                    review = primary(ui, &format!("核对所选 {} 首", self.len())).clicked();
                    if link(ui, "清空选择").clicked() {
                        self.selected.clear();
                    }
                });
            }
        });
        review
    }
}
