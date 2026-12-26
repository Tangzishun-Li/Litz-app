use super::*;

/// Additional predicates for local rows only. Server-side searches keep the original schema.
#[derive(Clone, Default, PartialEq, Eq)]
pub(in crate::pages::ledger) struct Criteria {
    pub native: bool,
    pub children: bool,
    pub currency: String,
    pub no_category: bool,
    pub no_account: bool,
    pub no_tag: bool,
    pub tags: BTreeSet<String>,
    pub all_tags: bool,
    pub receipt: Option<bool>,
    pub stats: Option<bool>,
    pub budget: Option<bool>,
    pub note_only: bool,
    pub words: bool,
}

impl Criteria {
    pub(in crate::pages::ledger) fn matches(
        &self,
        book: &LocalBook,
        row: &Row,
        f: &Filter,
        min: Option<Amount>,
        max: Option<Amount>,
    ) -> bool {
        let amount = if self.native {
            row.base(&book.currency)
        } else {
            row.amount
        };
        if min.is_some_and(|n| amount < n)
            || max.is_some_and(|n| amount > n)
            || (!self.currency.is_empty() && row.currency != self.currency)
            || (!f.account.is_empty() && !row.uses(&f.account))
            || (self.no_account && !row.account.is_empty())
            || (self.no_category && (!row.category.is_empty() || row.kind == Kind::Transfer))
            || (self.no_tag && !row.tags.is_empty())
            || (self
                .receipt
                .is_some_and(|want| want != book.receipts.contains_key(&row.id)))
            || (self
                .stats
                .is_some_and(|want| want != (row.kind != Kind::Transfer && !row.no_stats)))
            || (self
                .budget
                .is_some_and(|want| want != (row.kind == Kind::Expense && !row.no_budget)))
            || (f.rent && row.rent().is_none())
        {
            return false;
        }
        if !f.category.is_empty()
            && row.category != f.category
            && !(self.children
                && book
                    .category(row.kind, &row.category)
                    .is_some_and(|c| c.parent == f.category))
        {
            return false;
        }
        if !f.tag.is_empty() || !self.tags.is_empty() {
            let mut tags = self
                .tags
                .iter()
                .chain((!f.tag.is_empty()).then_some(&f.tag));
            let ok = if self.all_tags {
                tags.all(|t| row.tags.contains(t))
            } else {
                tags.any(|t| row.tags.contains(t))
            };
            if !ok {
                return false;
            }
        }
        let matches = |s: &str| {
            if self.note_only {
                row.note.to_lowercase().contains(&s.to_lowercase())
            } else {
                row.matches(s) || row.id == s
            }
        };
        if self.words {
            f.text.split_whitespace().all(matches)
        } else {
            matches(f.text.trim())
        }
    }

    pub(in crate::pages::ledger) fn labels(&self) -> Vec<String> {
        let mut list = Vec::new();
        if self.native {
            list.push("按本位币金额".into());
        }
        if self.children {
            list.push("含子分类".into());
        }
        if self.no_category {
            list.push("未分类".into());
        }
        if self.no_account {
            list.push("无账户".into());
        }
        if self.no_tag {
            list.push("无标签".into());
        }
        if self.words {
            list.push("满足全部词".into());
        }
        if self.note_only {
            list.push("只搜备注".into());
        }
        if !self.currency.is_empty() {
            list.push(format!("原币 {}", self.currency));
        }
        if let Some(yes) = self.receipt {
            list.push(if yes { "有小票" } else { "无小票" }.into());
        }
        if let Some(yes) = self.stats {
            list.push(if yes { "计入统计" } else { "未计统计" }.into());
        }
        if let Some(yes) = self.budget {
            list.push(if yes { "计入预算" } else { "未计预算" }.into());
        }
        if !self.tags.is_empty() {
            list.push(format!(
                "{} {}",
                if self.all_tags {
                    "同时包含"
                } else {
                    "任一标签"
                },
                self.tags.iter().cloned().collect::<Vec<_>>().join("、")
            ));
        }
        list
    }
}
