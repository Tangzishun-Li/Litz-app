use super::*;

fn labels(s: &str) -> impl Iterator<Item = &str> {
    s.split([',', '，'])
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

#[derive(Clone, Copy, Default, PartialEq)]
enum Operation {
    #[default]
    Append,
    Remove,
    Replace,
    Auto,
    Enable,
    Disable,
}
impl Operation {
    fn label(self) -> &'static str {
        match self {
            Self::Append => "追加分组",
            Self::Remove => "移出指定组",
            Self::Replace => "替换分组",
            Self::Auto => "套用自动分组",
            Self::Enable => "启用",
            Self::Disable => "停用",
        }
    }
    fn needs_groups(self) -> bool {
        matches!(self, Self::Append | Self::Remove | Self::Replace)
    }
}

struct Edit {
    index: usize,
    before: Source,
    group: String,
    enabled: bool,
}
impl Edit {
    fn changed(&self) -> bool {
        self.group != self.before.group || self.enabled != self.before.enabled
    }
    fn label(&self) -> String {
        let label = |x: &str| {
            if x.trim().is_empty() {
                "未分组".to_owned()
            } else {
                trim_title(x, 24)
            }
        };
        if self.before.enabled != self.enabled {
            return if self.enabled {
                "停用 → 启用"
            } else {
                "启用 → 停用"
            }
            .into();
        }
        format!("{} → {}", label(&self.before.group), label(&self.group))
    }
}

// The review also guards undo. Never apply a stale snapshot over a refreshed subscription.
struct Review {
    changes: Vec<Edit>,
    op: Operation,
    rules: Option<Vec<(String, String)>>,
}
fn current_rules(s: &Shelf) -> Vec<(String, String)> {
    s.groups
        .iter()
        .map(|g| (g.name.clone(), g.expression.clone()))
        .collect()
}
impl Review {
    fn make(
        s: &Shelf,
        ids: &BTreeSet<String>,
        op: Operation,
        text: &str,
    ) -> Result<Self, &'static str> {
        if ids.is_empty() {
            return Err("先勾选要整理的书源");
        }
        let values: Vec<_> = labels(text).collect();
        if matches!(op, Operation::Append | Operation::Remove) && values.is_empty() {
            return Err("请输入分组名");
        }
        let rules = if op == Operation::Auto {
            if s.groups.is_empty() {
                return Err("请先退出批量，在自动分组中添加规则");
            }
            if s.groups.iter().any(|g| g.compile().is_err()) {
                return Err("有规则失效，请先核对自动分组");
            }
            Some(current_rules(s))
        } else {
            None
        };
        let mut changes = Vec::new();
        let mut selected = Vec::new();
        for (i, source) in s
            .rules
            .iter()
            .enumerate()
            .filter(|(_, x)| ids.contains(&x.base))
        {
            let mut group = source.group.clone();
            let mut enabled = source.enabled;
            match op {
                Operation::Enable => enabled = true,
                Operation::Disable => enabled = false,
                Operation::Auto => selected.push(source.clone()),
                op => {
                    let mut merged = Vec::new();
                    for label in labels(&source.group) {
                        if op == Operation::Replace
                            || (op == Operation::Remove && values.contains(&label))
                        {
                            continue;
                        }
                        if !merged.contains(&label) {
                            merged.push(label);
                        }
                    }
                    if op != Operation::Remove {
                        for &v in &values {
                            if !merged.contains(&v) {
                                merged.push(v);
                            }
                        }
                    }
                    if merged != labels(&source.group).collect::<Vec<_>>() {
                        group = merged.join("，");
                    }
                }
            }
            changes.push(Edit {
                index: i,
                before: source.clone(),
                group,
                enabled,
            });
        }
        if changes.len() != ids.len() {
            return Err("书源清单已变化，请重新选择");
        }
        if op == Operation::Auto {
            catalog::apply_groups(&mut selected, &s.groups, "");
            for (edit, result) in changes.iter_mut().zip(selected) {
                edit.group = result.group;
            }
        }
        if changes
            .iter()
            .any(|e| e.group != e.before.group && e.group.chars().count() > 500)
        {
            return Err("有书源的分组合计超过 500 字，请精简后重试");
        }
        if !changes.iter().any(Edit::changed) {
            return Err("所选书源已经符合设置，无需修改");
        }
        Ok(Self { changes, op, rules })
    }

    fn commit(&mut self, s: &mut Shelf, dirty: &mut Changes) -> Result<usize, &'static str> {
        if self
            .changes
            .iter()
            .any(|edit| s.rules.get(edit.index) != Some(&edit.before))
            || self.rules.as_ref().is_some_and(|r| &current_rules(s) != r)
        {
            return Err("书源或规则已更新，未更改任何项目。请重新核对");
        }
        self.rules = None;
        self.changes.retain(Edit::changed);
        for e in &mut self.changes {
            let live = &mut s.rules[e.index];
            std::mem::swap(&mut live.group, &mut e.group);
            std::mem::swap(&mut live.enabled, &mut e.enabled);
            e.before = live.clone();
        }
        dirty.dirty = true;
        Ok(self.changes.len())
    }
}

#[derive(Default)]
pub(in crate::pages::books) struct Organizer {
    pub(super) open: bool,
    groups: BTreeSet<String>,
    status: u8,
    picked: BTreeSet<String>,
    last: Option<String>,
    only: bool,
    op: Operation,
    text: String,
    review: Option<Review>,
    previous: Option<Review>,
    message: String,
}

impl Organizer {
    pub(in crate::pages::books) fn back(&mut self) -> bool {
        if self.review.take().is_some() {
            return true;
        }
        if !self.open {
            return false;
        }
        self.open = false;
        self.only = false;
        self.picked.clear();
        self.last = None;
        self.message.clear();
        self.text.clear();
        self.op = Default::default();
        true
    }
    pub(super) fn switch(&mut self, ui: &mut Ui) -> bool {
        if ui
            .selectable_label(
                self.open,
                if self.open {
                    "退出批量"
                } else {
                    "批量整理"
                },
            )
            .clicked()
        {
            self.review = None;
            if !self.back() {
                self.open = true;
            }
            return true;
        }
        false
    }
    pub(super) fn filters(
        &mut self,
        ui: &mut Ui,
        rules: &[Source],
        group_search: &mut String,
    ) -> bool {
        let all: BTreeSet<&str> = rules.iter().flat_map(|s| labels(&s.group)).collect();
        let mut changed = false;
        let caption = match self.groups.len() {
            0 => "全部分组".into(),
            1 => {
                let g = self.groups.first().unwrap();
                if g.is_empty() {
                    "未分组".into()
                } else {
                    trim_title(g, 10)
                }
            }
            n => format!("{n} 个分组"),
        };
        egui::ComboBox::from_id_salt("source-group")
            .close_behavior(egui::popup::PopupCloseBehavior::CloseOnClickOutside)
            .selected_text(caption)
            .width(135.)
            .height(285.)
            .show_ui(ui, |ui| {
                ui.add(
                    egui::TextEdit::singleline(group_search)
                        .hint_text("查找分组")
                        .desired_width(180.),
                );
                if ui
                    .selectable_label(self.groups.is_empty(), "全部分组")
                    .clicked()
                {
                    self.groups.clear();
                    group_search.clear();
                    changed = true;
                }
                let query = group_search.trim().to_lowercase();
                let names = std::iter::once("")
                    .chain(all)
                    .chain(self.groups.iter().map(String::as_str))
                    .filter(|s| s.is_empty() || s.to_lowercase().contains(&query))
                    .map(str::to_owned)
                    .collect::<BTreeSet<_>>();
                for key in names {
                    let mut selected = self.groups.contains(&key);
                    let label = if key.is_empty() {
                        "未分组".into()
                    } else {
                        trim_title(&key, 15)
                    };
                    if ui
                        .checkbox(&mut selected, label)
                        .on_hover_text(&key)
                        .changed()
                    {
                        if selected {
                            self.groups.insert(key);
                        } else {
                            self.groups.remove(&key);
                        }
                        changed = true;
                    }
                }
            });
        let old = self.status;
        egui::ComboBox::from_id_salt("source-state")
            .selected_text(["全部状态", "已启用", "已停用"][self.status as usize])
            .width(92.)
            .show_ui(ui, |ui| {
                for (i, s) in ["全部状态", "已启用", "已停用"].iter().enumerate() {
                    ui.selectable_value(&mut self.status, i as u8, *s);
                }
            });
        changed || old != self.status
    }
    pub(super) fn filter(&mut self, rules: &[Source], query: &str) -> Vec<usize> {
        if !self.picked.is_empty() {
            let keys: BTreeSet<_> = rules.iter().map(|s| s.base.as_str()).collect();
            self.picked.retain(|k| keys.contains(k.as_str()));
        }
        let query = query.trim().to_lowercase();
        rules
            .iter()
            .enumerate()
            .filter_map(|(i, s)| {
                if self.only {
                    return self.picked.contains(&s.base).then_some(i);
                }
                let group = self.groups.is_empty()
                    || labels(&s.group).any(|g| self.groups.contains(g))
                    || (self.groups.contains("") && labels(&s.group).next().is_none());
                let state = self.status == 0 || s.enabled == (self.status == 1);
                (state
                    && group
                    && [&s.name, &s.group, &s.base]
                        .iter()
                        .any(|t| t.to_lowercase().contains(&query)))
                .then_some(i)
            })
            .collect()
    }
    fn pick(&mut self, rules: &[Source], list: &[usize], row: usize, shift: bool) {
        let key = rules[list[row]].base.clone();
        if let Some(start) = self
            .last
            .as_ref()
            .filter(|_| shift)
            .and_then(|k| list.iter().position(|i| rules[*i].base == *k))
        {
            self.picked.extend(
                list[start.min(row)..=start.max(row)]
                    .iter()
                    .map(|i| rules[*i].base.clone()),
            );
        } else if !self.picked.remove(&key) {
            self.picked.insert(key.clone());
        }
        self.last = Some(key);
    }

    pub(super) fn can_undo(&self) -> bool {
        self.previous.is_some()
    }
    pub(super) fn undo(&mut self, s: &mut Shelf, dirty: &mut Changes) -> String {
        let Some(mut review) = self.previous.take() else {
            return String::new();
        };
        match review.commit(s, dirty) {
            Ok(n) => format!("已撤销对 {n} 个书源的修改"),
            Err(e) => e.into(),
        }
    }
    pub(super) fn row(&mut self, ui: &mut Ui, rules: &[Source], list: &[usize], row: usize) {
        let s = &rules[list[row]];
        ui.push_id(&s.base, |ui| {
            let selected = self.picked.contains(&s.base);
            let mut pick = selected;
            ui.horizontal_wrapped(|ui| {
                let clicked = ui
                    .checkbox(
                        &mut pick,
                        format!("{}    {}", row + 1, trim_title(&s.name, 22)),
                    )
                    .on_hover_text(&s.base)
                    .changed();
                if clicked {
                    self.pick(rules, list, row, ui.input(|i| i.modifiers.shift));
                    self.message.clear();
                }
                if !s.enabled {
                    ui.weak("停用");
                }
                if !s.group.is_empty() {
                    ui.colored_label(accent(ui), trim_title(&s.group, 27))
                        .on_hover_text(&s.group);
                }
            });
            ui.separator();
        });
    }

    fn select_all(&mut self, scope: &[usize], sources: &[Source], invert: bool) {
        for &i in scope {
            let key = &sources[i].base;
            if !invert || !self.picked.remove(key) {
                self.picked.insert(key.to_owned());
            }
        }
        self.last = None;
        self.message.clear();
    }

    fn confirm(&mut self, ui: &mut Ui, s: &mut Shelf, dirty: &mut Changes, page: &mut usize) {
        let r = self.review.as_ref().unwrap();
        let rows: Vec<_> = r.changes.iter().filter(|e| e.changed()).collect();
        ui.label(
            egui::RichText::new(format!("{}　·　将修改 {} 个书源", r.op.label(), rows.len()))
                .size(19.)
                .strong(),
        );
        ui.weak("包括筛选外的已选书源。只改下列项目，保留订阅、评分与已加入书架的书。");
        if r.op == Operation::Replace {
            ui.strong("会替换原有分组。留空将移到未分组。");
        }
        ui.add_space(5.);
        let mut apply = false;
        let mut cancel = false;
        ui.horizontal_wrapped(|ui| {
            apply = action(ui, "确认应用").clicked();
            cancel = ui.button("返回选择").clicked();
        });
        ui.add_space(6.);
        crate::scroll::vertical()
            .id_salt("source-group-review")
            .auto_shrink([false, true])
            .max_height(410.)
            .show_rows(ui, 50., rows.len(), |ui, range| {
                for i in range {
                    let r = rows[i];
                    ui.vertical(|ui| {
                        ui.set_height(50.);
                        ui.set_width((ui.available_width() - 16.).max(1.));
                        ui.add(
                            egui::Label::new(egui::RichText::new(&r.before.name).strong())
                                .truncate(),
                        )
                        .on_hover_text(&r.before.base);
                        ui.add(egui::Label::new(r.label()).truncate())
                            .on_hover_text(format!("{} → {}", r.before.group, r.group));
                    });
                }
            });
        if cancel {
            self.review = None;
        }
        if apply {
            let mut review = self.review.take().unwrap();
            self.message = match review.commit(s, dirty) {
                Ok(n) => {
                    self.previous = Some(review);
                    self.only = false;
                    self.last = None;
                    self.picked.clear();
                    *page = 0;
                    format!("已更新 {n} 个书源")
                }
                Err(e) => e.into(),
            }
        }
    }

    pub(super) fn controls(
        &mut self,
        ui: &mut Ui,
        s: &mut Shelf,
        list: &[usize],
        dirty: &mut Changes,
        page: &mut usize,
    ) -> bool {
        if self.review.is_some() {
            surface(ui).show(ui, |ui| self.confirm(ui, s, dirty, page));
            return true;
        }
        let mut reset = false;
        surface(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            let outside = self.picked.len().saturating_sub(
                list.iter()
                    .filter(|&&i| self.picked.contains(&s.rules[i].base))
                    .count(),
            );
            ui.horizontal_wrapped(|ui| {
                ui.label(
                    egui::RichText::new(format!("已选 {} 个", self.picked.len()))
                        .strong()
                        .size(18.)
                        .color(accent(ui)),
                );
                if self.only {
                    ui.weak("查看所有勾选项，暂不使用筛选");
                } else {
                    ui.weak(format!(
                        "筛选结果 {} 个 · 筛选外已选 {outside} 个",
                        list.len()
                    ));
                }
                if ui.toggle_value(&mut self.only, "只看已选").changed() {
                    *page = 0;
                    reset = true;
                }
            });
            ui.horizontal_wrapped(|ui| {
                if ui.button("全选当前结果").clicked() {
                    self.select_all(list, &s.rules, false);
                }
                if ui.button("反选当前结果").clicked() {
                    self.select_all(list, &s.rules, true);
                }
                if ui.button("清空选择").clicked() {
                    self.picked.clear();
                    self.only = false;
                    self.last = None;
                    self.message.clear();
                    *page = 0;
                    reset = true;
                }
                ui.weak("按住 Shift 连选，可跨页");
            });
            ui.add_space(3.);
            ui.horizontal_wrapped(|ui| {
                egui::ComboBox::from_id_salt("source-batch-mode")
                    .selected_text(self.op.label())
                    .width(130.)
                    .show_ui(ui, |ui| {
                        use Operation::*;
                        for o in [Append, Remove, Replace, Auto, Enable, Disable] {
                            if ui.selectable_value(&mut self.op, o, o.label()).changed() {
                                self.message.clear();
                            }
                        }
                    });
                if self.op.needs_groups() {
                    if ui
                        .add(
                            egui::TextEdit::singleline(&mut self.text)
                                .char_limit(500)
                                .hint_text(if self.op == Operation::Replace {
                                    "留空会移到未分组"
                                } else {
                                    "多个分组用逗号分隔"
                                })
                                .desired_width(224.)
                                .margin(egui::Margin::symmetric(8, 7)),
                        )
                        .changed()
                    {
                        self.message.clear();
                    }
                }
                if action(ui, "预览变更").clicked() {
                    match Review::make(s, &self.picked, self.op, &self.text) {
                        Err(msg) => self.message = msg.into(),
                        Ok(r) => {
                            self.review = Some(r);
                            self.message.clear();
                            reset = true;
                        }
                    }
                }
                if self.can_undo() && ui.button("撤销上次修改").clicked() {
                    self.message = self.undo(s, dirty);
                    reset = true;
                }
            });
            if !self.message.is_empty() {
                ui.label(&self.message);
            }
        });
        ui.add_space(8.);
        reset
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    pub(super) fn sample() -> Shelf {
        Shelf {
            rules: (0..84)
                .map(|i| Source {
                    base: format!("https://s{i}.example.invalid/"),
                    name: format!(
                        "{} · 书库 {:02}",
                        ["明日文选", "岛屿与海", "晨间故事", "林间随笔"][i % 4],
                        i + 1
                    ),
                    group: ["文学，短篇", "随笔", "文学,长篇", ""][i % 4].into(),
                    enabled: i % 4 != 2,
                    score: 1,
                    ..Default::default()
                })
                .collect(),
            ..Default::default()
        }
    }

    #[test]
    fn select_across_pages_groups_and_filters() {
        let s = sample();
        let mut d = Organizer::default();
        let list = d.filter(&s.rules, "");
        d.pick(&s.rules, &list, 1, false);
        d.pick(&s.rules, &list, 41, true);
        assert_eq!(d.picked.len(), 41);
        d.groups.extend(["文学".into(), "短篇".into(), "".into()]);
        assert_eq!(d.filter(&s.rules, "").len(), 63);
        d.status = 2;
        let current = d.filter(&s.rules, "故事");
        assert_eq!(current.len(), 21);
        d.select_all(&current, &s.rules, true);
        assert_eq!(d.picked.len(), 42);
        d.only = true;
        assert_eq!(d.filter(&s.rules, "不匹配").len(), 42);
        assert!(d.picked.contains(&s.rules[1].base));
    }
    #[test]
    fn changes_need_review_preserve_votes_and_have_guarded_undo() {
        let mut s = sample();
        let ids = s.rules.iter().take(2).map(|x| x.base.clone()).collect();
        let mut dirty = Changes::default();
        let mut r = Review::make(&s, &ids, Operation::Append, "文学, 夜读，夜读").unwrap();
        assert_eq!(s.rules[0].group, "文学，短篇");
        assert_eq!(r.commit(&mut s, &mut dirty), Ok(2));
        assert_eq!(s.rules[0].group, "文学，短篇，夜读");
        assert_eq!(s.rules[1].score, 1);
        assert_eq!(r.commit(&mut s, &mut dirty), Ok(2));
        assert_eq!(s.rules[1].group, "随笔");
        let mut r = Review::make(&s, &ids, Operation::Remove, "文学").unwrap();
        assert_eq!(r.commit(&mut s, &mut dirty), Ok(1));
        assert_eq!(s.rules[0].group, "短篇");
        let mut r = Review::make(&s, &ids, Operation::Replace, "").unwrap();
        s.rules[1].search = "revision".into();
        assert!(r.commit(&mut s, &mut dirty).is_err());
        assert_eq!(s.rules[0].group, "短篇");
        assert!(Review::make(&s, &ids, Operation::Append, &"汉".repeat(502)).is_err());
        let mut r = Review::make(&s, &ids, Operation::Disable, "").unwrap();
        assert_eq!(r.commit(&mut s, &mut dirty), Ok(2));
        assert!(!s.rules[0].enabled);
        s.rules[0].score = 0;
        assert!(r.commit(&mut s, &mut dirty).is_err());
        assert!(!s.rules[1].enabled);
    }
    #[test]
    fn auto_rule_changes_between_review_and_apply_are_rejected() {
        let mut s = sample();
        s.groups.push(GroupRule {
            name: "海边".into(),
            expression: "岛屿".into(),
        });
        let ids = s.rules.iter().take(4).map(|x| x.base.clone()).collect();
        let mut r = Review::make(&s, &ids, Operation::Auto, "").unwrap();
        s.groups[0].expression = "晚风".into();
        assert!(r.commit(&mut s, &mut Default::default()).is_err());
        assert_eq!(s.rules[1].group, "随笔");
    }
}
