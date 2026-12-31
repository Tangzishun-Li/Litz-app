//! Account-local subscription tree shared by the sidebar and the compact menu.
use super::rows::{Branch, Nav};
use super::*;
use std::collections::BTreeMap;

struct Node<'a> {
    branch: Branch,
    label: &'a str,
    group: &'a str,
    source: &'a str,
    unread: usize,
}

fn nodes<'a>(data: &'a Library, collapsed: &BTreeSet<String>, query: &str) -> Vec<Node<'a>> {
    let query = query.trim().to_lowercase();
    let mut unread = HashMap::<&str, usize>::new();
    for entry in data.entries.iter().filter(|e| !e.read) {
        *unread.entry(&entry.source).or_default() += 1;
    }
    let count = |s: &Source| unread.get(s.id.as_str()).copied().unwrap_or(0);
    let mut groups = BTreeMap::<&str, Vec<&Source>>::new();
    let mut totals = HashMap::<&str, usize>::new();
    for s in &data.sources {
        // Selecting a group always opens the full group, even during tree search.
        *totals.entry(&s.group).or_default() += count(s);
        if query.is_empty() || source_matches(s, &query) || s.group.to_lowercase().contains(&query)
        {
            groups.entry(&s.group).or_default().push(s);
        }
    }
    let mut groups: Vec<_> = groups.into_iter().collect();
    // Float the actual briefing subscription and its group, without changing
    // names, IDs, OPML order or the user's grouping in the directory.
    groups.sort_by_key(|(_, members)| !members.iter().any(|s| display_name(s) == DISCOVERY));
    let mut result = Vec::new();
    for (group, mut members) in groups {
        let nested = !group.is_empty();
        if nested {
            let folded = query.is_empty() && collapsed.contains(group);
            result.push(Node {
                branch: Branch::Group {
                    collapsed: query.is_empty().then_some(folded),
                },
                label: group,
                group,
                source: "",
                unread: totals[group],
            });
            if folded {
                continue;
            }
        }
        members.sort_by_key(|s| display_name(s) != DISCOVERY);
        for s in members {
            result.push(Node {
                branch: Branch::Source { nested },
                label: display_name(s),
                group: "",
                source: &s.id,
                unread: count(s),
            });
        }
    }
    result
}

impl Feeds {
    // Return true only for a completed choice. Searching or expanding a group
    // should leave a compact menu open and keep the current article visible.
    pub(super) fn source_nav(&mut self, ui: &mut Ui) -> bool {
        let mut manage = false;
        ui.horizontal(|ui| {
            ui.set_min_height(30.);
            ui.label(RichText::new("订阅源").size(15.).strong());
            ui.label(
                RichText::new(self.data.sources.len().to_string())
                    .size(13.)
                    .color(rows::muted(ui)),
            )
            .on_hover_text("当前账号的订阅源总数");
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                manage = ui.link("管理").clicked();
            });
        });
        if manage {
            self.leave_article();
            self.panel = Panel::Subscriptions;
            return true;
        }
        let width = ui.available_width();
        ui.push_id(("rss-nav-search", &self.accounts.current), |ui| {
            crate::desktop_ui::search(ui, &mut self.nav_query, "筛选来源", width);
        });
        if let Some(Nav::Select) = rows::tree(
            ui,
            Branch::All,
            "全部来源",
            self.data.unread(),
            self.group.is_empty() && self.from.is_empty(),
        ) {
            self.select_scope("", "");
            return true;
        }
        let entries = nodes(&self.data, &self.collapsed_groups, &self.nav_query);
        if entries.is_empty() {
            ui.weak("没有匹配的来源");
            return false;
        }
        ui.spacing_mut().item_spacing.y = 2.;
        let mut chosen = None;
        crate::scroll::vertical()
            .id_salt(("rss-source-nav", &self.accounts.current, &self.nav_query))
            .auto_shrink([false, false])
            .show_rows(ui, rows::TREE_HEIGHT, entries.len(), |ui, range| {
                for i in range {
                    let node = &entries[i];
                    let selected = self.group == node.group && self.from == node.source;
                    let intent = ui
                        .push_id((node.group, node.source), |ui| {
                            rows::tree(ui, node.branch, node.label, node.unread, selected)
                        })
                        .inner;
                    match intent {
                        Some(Nav::Select) => {
                            chosen = Some((node.group.to_owned(), node.source.to_owned()));
                        }
                        Some(Nav::Toggle) => {
                            if !self.collapsed_groups.remove(node.group) {
                                self.collapsed_groups.insert(node.group.to_owned());
                            }
                        }
                        None => {}
                    }
                }
            });
        if let Some((group, source)) = chosen {
            if self.group == group && self.from == source {
                self.select_scope("", "");
            } else {
                self.select_scope(&group, &source);
            }
            true
        } else {
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aliases_and_group_search_leave_the_directory_unchanged() {
        let mut feeds = Feeds::default();
        let scope = &feeds.accounts.current;
        let plain = Source::local(scope, "https://example.org/news", "新闻", "Daily");
        let brief = Source::local(scope, "https://example.org/brief", LEGACY_DISCOVERY, "Tech");
        feeds.data.entries.push(Entry {
            source: brief.id.clone(),
            title: "午间版".into(),
            ..Default::default()
        });
        let other = Source::local(scope, "https://example.org/notes", "笔记", "Tech");
        feeds.data.entries.push(Entry {
            source: other.id.clone(),
            title: "新笔记".into(),
            ..Default::default()
        });
        feeds.data.sources = vec![plain, brief, other];
        let folded = BTreeSet::from(["Tech".to_string()]);
        let rows = nodes(&feeds.data, &folded, "");
        assert_eq!(rows[0].label, "Tech");
        assert_eq!(rows[0].unread, 2);
        assert!(!rows.iter().any(|r| r.label == DISCOVERY));
        for query in [DISCOVERY, LEGACY_DISCOVERY] {
            let found = nodes(&feeds.data, &folded, query);
            assert_eq!(found.len(), 2);
            assert_eq!(found[0].unread, 2);
            assert_eq!(found[1].unread, 1);
            assert_eq!(found[1].label, DISCOVERY);
            assert_eq!(found[1].source, feeds.data.sources[1].id);
            assert_eq!(matching(&feeds, query), [0]);
        }
        assert_eq!(feeds.data.sources[1].title, LEGACY_DISCOVERY);
        assert_eq!(feeds.data.sources[1].group, "Tech");
        assert_eq!(feeds.data.sources[0].title, "新闻");
    }
}
