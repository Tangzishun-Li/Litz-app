use super::model::*;
use chrono::{Datelike, NaiveDate};
use std::collections::{BTreeMap, HashMap, HashSet};

// Same label order and keyword set as the Android InterestHistory classifier.
const THEMES: &[(&str,&str)] = &[
    ("钢琴", "钢琴|键盘独奏|piano"),
    ("摄影", "摄影|镜头|调色|相机|胶片|lightroom|photograph|camera"),
    ("手作", "手工|手作|编织|针织|木工|折纸|手帐|模型制作|craft"),
    ("音乐", "音乐|歌曲|乐队|乐器|翻唱|吉他|编曲|音频|演唱会|music|audio|guitar|lyrics"),
    ("阅读", "小说|书单|读书|书籍|漫画|书架|阅读|电子书|epub|ebook|bookreader"),
    ("家庭影音", "家庭影院|影音库|家庭影音|jellyfin|plex|emby|navidrome"),
    ("自托管", "自托管|部署|容器|服务器|飞牛|docker|server|homelab|self-host|nas"),
    ("人工智能", "人工智能|机器学习|深度学习|大模型|智能体|llm|chatgpt|gpt|transformer|machine-learning|diffusion"),
    ("设计", "设计|排版|字体|动效|插画|建筑|配色|绘画|素描|figma|design|typography|illustration"),
    ("开发工具", "编程|代码|开发|程序员|数据库|编辑器|terminal|android|kotlin|rust|python|developer|framework"),
    ("游戏", "游戏|攻略|我的世界|原神|塞尔达|电竞|通关|steam|minecraft|gaming"),
    ("美食", "美食|食谱|烘焙|厨房|菜谱|甜品|探店|咖啡|做饭|cooking|recipe"),
    ("旅行", "旅行|旅游|游记|徒步|露营|景点|旅拍|travel|hiking"),
    ("运动", "运动|健身|跑步|减脂|骑行|游泳|瑜伽|篮球|足球|羽毛球|fitness"),
    ("自然", "动物|自然|园艺|宠物|猫咪|狗狗|花卉|植物|天文|nature"),
    ("科学", "物理|数学|科学|化学|生物学|实验室|科普|science"),
    ("语言学习", "英语|日语|韩语|法语|雅思|托福|单词|语法|english|ielts"),
    ("学习", "课程|笔记|学习|复习|课堂|论文|公开课|考试|考研|research|study"),
    ("影视", "电影|影视|剧集|电视剧|纪录片|动画|动漫|剪辑|番剧|video|cinema|anime"),
    ("数码", "硬件|手机|笔记本电脑|装机|显卡|数码|测评|耳机|路由器"),
    ("生活", "家居|生活|穿搭|装修|租房|收纳|护肤|家装|日常"),
];

fn classify(text: &str) -> Option<&'static str> {
    let lower = text.to_lowercase();
    let words: HashSet<_> = lower.split(|c: char| !c.is_ascii_alphabetic()).collect();
    THEMES.iter().find_map(|&(theme, terms)| {
        terms
            .split('|')
            .any(|term| match term {
                "craft" | "nas" | "rust" | "gpt" | "plex" | "steam" | "llm" => words.contains(term),
                _ => lower.contains(term),
            })
            .then_some(theme)
    })
}

pub(super) fn theme(item: &Item) -> String {
    let title = if item.placeholder() && item.custom.is_empty() {
        ""
    } else {
        item.name()
    };
    if let Some(label) = classify(&format!("{} {}", title, item.words.join(" "))).or_else(|| {
        classify(&format!(
            "{} {}",
            item.caption,
            item.folders.iter().cloned().collect::<Vec<_>>().join(" ")
        ))
    }) {
        return label.into();
    }
    item.words
        .first()
        .or_else(|| {
            item.folders
                .iter()
                .find(|f| !matches!(f.as_str(), "默认收藏夹" | "GitHub Stars"))
        })
        .or_else(|| (!item.language.is_empty()).then_some(&item.language))
        .map(|word| limit(word, 36))
        .unwrap_or_else(|| "待归类".into())
}

#[derive(Default)]
pub(super) struct History {
    pub themes: HashMap<String, String>,
    pub months: BTreeMap<(i32, u32), usize>,
    pub memories: Vec<String>,
    pub anniversary: bool,
    pub dated: usize,
    pub missing: usize,
    pub profiles: Vec<Profile>,
    pub limited: bool,
}

pub(super) struct Profile {
    pub name: String,
    pub label: &'static str,
    pub days: usize,
    pub years: usize,
    pub counts: [usize; 3],
    pub confidence: usize,
    pub score: f64,
}

type SourceMonth = (Origin, i32, u32);

impl History {
    pub fn of(space: &Space, today: NaiveDate) -> Self {
        let mut history = Self {
            limited: space.reports.values().any(Report::partial),
            ..Default::default()
        };
        let mut groups: BTreeMap<String, Vec<(NaiveDate, SourceMonth)>> = BTreeMap::new();
        let mut totals: HashMap<SourceMonth, usize> = HashMap::new();
        let mut prior = vec![];
        for row in space.rows.values() {
            let label = theme(row);
            history.themes.insert(row.key.clone(), label.clone());
            if space.hidden.contains(&label) {
                continue;
            }
            let Some(date) = row.saved.filter(|d| *d <= today) else {
                history.missing += 1;
                continue;
            };
            history.dated += 1;
            *history
                .months
                .entry((date.year(), date.month()))
                .or_default() += 1;
            let key = (row.origin, date.year(), date.month());
            *totals.entry(key).or_default() += 1;
            if date.year() < today.year() {
                let same = (date.month(), date.day()) == (today.month(), today.day());
                prior.push((same, date, label.clone(), row.key.clone()));
                history.anniversary |= same;
            }
            if !space.analysis_off && label != "待归类" {
                groups.entry(label).or_default().push((date, key));
            }
        }
        prior.sort_unstable_by(|a, b| b.cmp(a));
        let mut seen = HashSet::new();
        for (same, date, label, key) in prior {
            if same == history.anniversary && seen.insert((label, date.year())) {
                history.memories.push(key);
            }
            if history.memories.len() >= 12 {
                break;
            }
        }
        let coverage = history.dated as f64 / (history.dated + history.missing).max(1) as f64;
        for (name, rows) in groups {
            let mut by_age: BTreeMap<i64, usize> = BTreeMap::new();
            let mut by_month: HashMap<SourceMonth, usize> = HashMap::new();
            let mut years = HashSet::new();
            for (date, source) in rows {
                *by_age.entry((today - date).num_days()).or_default() += 1;
                *by_month.entry(source).or_default() += 1;
                years.insert(date.year());
            }
            let years = years.len();
            let days = by_age.len();
            let newest = *by_age.keys().next().unwrap_or(&0);
            let recent = by_age.range(..30).count();
            let label = match () {
                _ if !history.limited
                    && recent >= 3
                    && by_age.range(30..180).next().is_none()
                    && by_age.range(180..).next().is_some() =>
                {
                    "最近又在关注"
                }
                _ if !history.limited
                    && recent >= 3
                    && recent * 2 > by_age.range(30..90).count() =>
                {
                    "近期升温"
                }
                _ if newest >= 365 && years >= 2 && days >= 3 => "往年常收",
                _ if newest >= 365 => "那年收藏",
                _ if years >= 2 && days >= 3 => "持续多年",
                _ if newest >= 90 => "往日关注",
                _ if recent >= 2 => "近期常收",
                _ => "初见",
            };
            let weighted = by_age
                .iter()
                .map(|(&age, &n)| {
                    (1.0 + 0.25 * (n.min(4) as f64).ln()) * (-(age as f64) / 120.0).exp()
                })
                .sum::<f64>();
            let months = by_month.len() as f64;
            let shares = by_month
                .iter()
                .map(|(key, &n)| n as f64 / totals[key] as f64)
                .sum::<f64>()
                / months;
            let continuity = (years - 1).min(5) as f64 * 0.75 + (1.0 + months).ln() * 0.45;
            let score = weighted + (continuity + shares * 0.5) * (-(newest as f64) / 365.0).exp();
            let evidence = 0.15
                + 0.38 * (1.0 - (-(days as f64) / 5.0).exp())
                + 0.24 * (1.0 - (-months / 3.0).exp())
                + 0.15 * coverage
                + 0.08 * (years - 1).min(1) as f64;
            let confidence = (evidence * if history.limited { 65.0 } else { 100.0 })
                .round()
                .clamp(1.0, 99.0) as usize;
            let counts =
                [30, 90, 365].map(|age| by_age.range(..age).map(|(_, n)| n).sum::<usize>());
            history.profiles.push(Profile {
                name,
                label,
                days,
                years,
                counts,
                confidence,
                score,
            });
        }
        history.profiles.sort_by(|a, b| {
            (b.counts[2] > 0)
                .cmp(&(a.counts[2] > 0))
                .then_with(|| b.score.total_cmp(&a.score))
        });
        history
    }
}
