//! A single local-day pass shared by the desk card and the ledger overview.
use super::{local::exact_money as money, *};
use chrono::{Duration, Local};
use std::collections::{BTreeMap, BTreeSet};

pub(super) struct Activity {
    pub counts: [usize; 30],
    pub spend: [Amount; 30],
    pub earned: Amount,
    pub frequent: Vec<String>,
    pub streak: usize,
    pub total: usize,
}

impl Activity {
    pub fn new(book: &LocalBook, today: NaiveDate) -> Self {
        let mut counts = [0; 30];
        let mut spend = [0; 30];
        let mut earned = 0;
        let mut categories = BTreeMap::<String, usize>::new();
        let mut seen = BTreeSet::new();
        for row in &book.rows {
            let d = Zone::Local.show(row.at).date();
            let age = (today - d).num_days();
            if age < 0 {
                continue;
            }
            seen.insert(d);
            if age < 30 {
                let i = 29 - age as usize;
                counts[i] += 1;
                if !row.no_stats {
                    match row.kind {
                        Kind::Income if age == 0 => earned += row.base(&book.currency),
                        Kind::Expense => spend[i] += row.base(&book.currency),
                        _ => {}
                    }
                }
            }
            if age < 90 && row.kind == Kind::Expense && !row.no_stats && !row.category.is_empty() {
                *categories.entry(row.category.clone()).or_default() += 1;
            }
        }
        let mut list: Vec<_> = categories
            .into_iter()
            .filter(|(name, _)| book.category(Kind::Expense, name).is_some())
            .collect();
        list.sort_by_key(|(_, num)| std::cmp::Reverse(*num));
        let mut last = today;
        if !seen.contains(&last) {
            last -= Duration::days(1);
        }
        let mut streak = 0;
        while seen.contains(&last) {
            streak += 1;
            last -= Duration::days(1);
        }
        Self {
            counts,
            spend,
            earned,
            frequent: list.into_iter().take(5).map(|(name, _)| name).collect(),
            streak,
            total: seen.len(),
        }
    }
    pub fn logged(&self) -> usize {
        self.counts[2..].iter().filter(|n| **n > 0).count()
    }
    pub fn change(&self) -> Amount {
        self.spend[23..].iter().sum::<Amount>() - self.spend[16..23].iter().sum::<Amount>()
    }
}

pub(super) fn widget(book: &LocalBook, mode: u8) -> Option<(String, String)> {
    let today = Local::now().date_naive();
    let cash = |v| money(v, &book.currency);
    let stats = Activity::new(book, today);
    Some(match mode {
        4 => (
            format!("今日支出  {}", cash(stats.spend[29])),
            format!("收入 {} · {} 笔", cash(stats.earned), stats.counts[29]),
        ),
        5 => (
            format!("连续记账 {} 天", stats.streak),
            format!(
                "近 28 天记录 {} 天 · 累计 {} 天",
                stats.logged(),
                stats.total
            ),
        ),
        6 => {
            let diff = stats.change();
            (
                format!("近 30 天支出 {}", cash(stats.spend.iter().sum())),
                if diff == 0 {
                    "近 7 天与前一周持平".to_owned()
                } else {
                    format!(
                        "近 7 天比前一周{} {}",
                        if diff > 0 { "多" } else { "少" },
                        cash(diff.abs())
                    )
                },
            )
        }
        7 => (
            "常用支出".to_owned(),
            if stats.frequent.is_empty() {
                "还没有常用分类".into()
            } else {
                stats
                    .frequent
                    .into_iter()
                    .take(3)
                    .collect::<Vec<_>>()
                    .join(" · ")
            },
        ),
        8 => {
            let row = book
                .rows
                .iter()
                .filter(|r| {
                    !r.no_stats
                        && r.kind != Kind::Transfer
                        && Zone::Local.show(r.at).date() <= today
                })
                .max_by_key(|r| r.at)?;
            (
                format!(
                    "最近{}  {}",
                    row.kind.label(),
                    cash(row.base(&book.currency))
                ),
                Zone::Local
                    .show(row.at)
                    .format("%Y-%m-%d  %H:%M")
                    .to_string(),
            )
        }
        9 => {
            let plans: Vec<_> = book
                .plans
                .iter()
                .filter(|p| p.enabled)
                .filter_map(|p| p.next())
                .collect();
            (
                format!("下次入账 {}", plans.iter().min()?),
                format!("已启用 {} 项周期计划", plans.len()),
            )
        }
        _ => return None,
    })
}
