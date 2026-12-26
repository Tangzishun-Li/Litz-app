//! Local report facts. The share renderer only receives dates and aggregated numbers.
use super::*;
use chrono::{Duration, Timelike};

#[derive(Default, Clone)]
pub(in crate::pages::ledger) struct Sum {
    pub income: Amount,
    pub expense: Amount,
    pub count: usize,
    pub largest: Amount,
}

impl Sum {
    pub fn push(&mut self, row: &Row, currency: &str) {
        if row.no_stats || row.kind == Kind::Transfer {
            return;
        }
        let n = row.base(currency);
        self.count += 1;
        if row.kind == Kind::Income {
            self.income += n;
        } else {
            self.expense += n;
            self.largest = self.largest.max(n);
        }
    }

    pub fn amount(&self, kind: Option<Kind>) -> Amount {
        match kind {
            Some(Kind::Expense) => self.expense,
            Some(Kind::Income) => self.income,
            _ => self.income - self.expense,
        }
    }
}

pub(in crate::pages::ledger) fn totals(book: &LocalBook, from: NaiveDate, to: NaiveDate) -> Sum {
    let mut sum = Sum::default();
    for row in &book.rows {
        if (from..=to).contains(&Zone::Local.show(row.at).date()) {
            sum.push(row, &book.currency);
        }
    }
    sum
}

pub(in crate::pages::ledger) struct Span {
    pub from: NaiveDate,
    pub to: NaiveDate,
    pub label: String,
    pub sum: Sum,
}

pub(in crate::pages::ledger) struct Series {
    pub from: NaiveDate,
    pub to: NaiveDate,
    pub sum: Sum,
    pub spans: Vec<Span>,
    pub records: usize,
    pub active: usize,
    pub longest: usize,
    pub tail: usize,
    pub weekdays: [usize; 7],
    pub hours: [usize; 24],
}

#[derive(Default)]
pub(in crate::pages::ledger) struct Highlights {
    pub first: Option<usize>,
    pub expenses: Vec<usize>,
    pub incomes: Vec<usize>,
    pub peak_day: Option<(NaiveDate, usize)>,
}

pub(in crate::pages::ledger) fn annual_start(w: Window) -> NaiveDate {
    // Every ledger starts its fiscal months on the same day, always in 1..=28.
    w.first.with_month(1).unwrap_or(w.first)
}

fn buckets(from: NaiveDate, to: NaiveDate, mode: usize) -> Vec<Span> {
    let n = (to - from).num_days() + 1;
    let monthly = mode == 4 || mode == 3;
    let years = (to.year() - from.year() + 1).max(1) as u32;
    let mut cursor = from;
    let mut blocks = Vec::new();
    while cursor <= to {
        let (next, label) = if monthly {
            (cursor + Months::new(1), format!("{}月", cursor.month()))
        } else if n <= 45 {
            (
                cursor + Days::new(1),
                format!("{}/{}", cursor.month(), cursor.day()),
            )
        } else if n <= 730 {
            let first = cursor.with_day(1).unwrap_or(cursor);
            (first + Months::new(1), cursor.format("%y/%m").to_string())
        } else {
            let first = cursor
                .with_day(1)
                .and_then(|d| d.with_month(1))
                .unwrap_or(cursor);
            (
                first + Months::new(12 * years.div_ceil(30)),
                cursor.year().to_string(),
            )
        };
        blocks.push(Span {
            from: cursor,
            to: (next - Days::new(1)).min(to),
            label,
            sum: Sum::default(),
        });
        cursor = next;
    }
    blocks
}

impl Series {
    pub fn collect(
        book: &LocalBook,
        from: NaiveDate,
        to: NaiveDate,
        mode: usize,
    ) -> (Self, Highlights) {
        let mut series = Self {
            from,
            to,
            spans: buckets(from, to, mode),
            sum: Sum::default(),
            records: 0,
            active: 0,
            longest: 0,
            tail: 0,
            weekdays: [0; 7],
            hours: [0; 24],
        };
        let mut highlights = Highlights::default();
        let mut dates = BTreeMap::<NaiveDate, usize>::new();
        for (index, row) in book.rows.iter().enumerate() {
            let stamp = Zone::Local.show(row.at);
            let d = stamp.date();
            if !(from..=to).contains(&d) {
                continue;
            }
            *dates.entry(d).or_default() += 1;
            series.weekdays[d.weekday().num_days_from_monday() as usize] += 1;
            series.hours[stamp.hour() as usize] += 1;
            series.records += 1;
            if highlights.first.is_none_or(|i| row.at < book.rows[i].at) {
                highlights.first = Some(index);
            }
            if row.kind == Kind::Transfer || row.no_stats {
                continue;
            }
            let slot = series.spans.partition_point(|b| b.to < d);
            if let Some(b) = series.spans.get_mut(slot) {
                b.sum.push(row, &book.currency);
            }
            series.sum.push(row, &book.currency);
            if mode == 4 {
                let ranking = if row.kind == Kind::Expense {
                    &mut highlights.expenses
                } else {
                    &mut highlights.incomes
                };
                let amount = row.base(&book.currency);
                let pos = ranking.partition_point(|&i| book.rows[i].base(&book.currency) >= amount);
                if pos < 3 {
                    ranking.insert(pos, index);
                    ranking.truncate(3);
                }
            }
        }
        let mut last = None;
        for (date, n) in dates {
            series.active += 1;
            series.tail = if last == Some(date - Duration::days(1)) {
                series.tail + 1
            } else {
                1
            };
            series.longest = series.longest.max(series.tail);
            last = Some(date);
            if highlights.peak_day.is_none_or(|(_, peak)| peak < n) {
                highlights.peak_day = Some((date, n));
            }
        }
        if last != Some(to) {
            series.tail = 0;
        }
        (series, highlights)
    }
}
