//! The public module boundary is intentionally narrower than the modules' own archives.
use crate::shared::Change;
use serde_json::Value;

pub(super) const KINDS: [(&str, &str, &str); 9] = [
    ("book", "books", "书架"),
    ("position", "books", "阅读位置"),
    ("playlist", "music", "自建歌单"),
    ("history", "music", "收听历史"),
    ("queue", "music", "续播队列"),
    ("favorites", "music", "喜欢的歌曲"),
    ("read", "feeds", "已读状态"),
    ("star", "feeds", "星标"),
    ("interest", "interests", "公开收藏"),
];

pub(super) fn hex(s: &str, n: usize) -> bool {
    s.len() == n
        && s.bytes()
            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}

pub(super) fn kind(c: &Change) -> Option<&'static str> {
    let (name, suffix) = c.id.split_once('-').unwrap_or((&c.id, ""));
    let k = KINDS
        .iter()
        .find(|&&(k, m, _)| m == c.module && name == k)?
        .0;
    match k {
        "queue" | "favorites" if c.id == k => Some(k),
        "read" | "star" | "interest" if hex(suffix, 64) => Some(k),
        "book" | "position" | "playlist" | "history" if hex(suffix, 32) => Some(k),
        _ => None,
    }
}
pub(super) fn label(kind: &str) -> &'static str {
    KINDS
        .iter()
        .find(|&&(k, _, _)| k == kind)
        .map_or("其他", |x| x.2)
}

fn fields(v: &Value, names: &[&str]) -> bool {
    v.as_object()
        .is_some_and(|o| o.keys().all(|k| names.contains(&k.as_str())))
}
fn text(v: &Value, max: usize) -> bool {
    static SENSITIVE: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(r"(?i)(?:://|content:|file:|\\|\.\./|^/|\s/\S|[a-z]:/|(?:bearer|basic)\s+|(?:cookie|authorization|key|signature|auth|token|pass(?:word)?|secret)\s*[:=])").expect("static metadata filter")
    });
    v.as_str().is_some_and(|s| {
        s.chars().count() <= max && !s.chars().any(char::is_control) && !SENSITIVE.is_match(s)
    })
}
fn unsigned(v: &Value, max: u64) -> bool {
    v.as_u64().is_some_and(|n| n <= max)
}
fn song(v: &Value) -> bool {
    let reference = v.get("ref").map(|val| val.as_str().unwrap_or(""));
    fields(
        v,
        &[
            "kind", "title", "artist", "album", "seconds", "ref", "provider",
        ],
    ) && ["title", "artist", "album"]
        .iter()
        .all(|&k| text(&v[k], 160))
        && v["title"].as_str().is_some_and(|s| !s.trim().is_empty())
        && unsigned(&v["seconds"], 604800)
        && match v["kind"].as_str() {
            Some("local") => reference.is_none() && v.get("provider").is_none(),
            Some("nas") => reference.is_none_or(|s| hex(s, 32)) && v.get("provider").is_none(),
            Some("station") => {
                reference.is_none_or(|s| hex(s, 24))
                    && v.get("provider").is_none_or(|s| {
                        matches!(
                            s.as_str(),
                            Some(
                                "" | "mix"
                                    | "netease"
                                    | "qq"
                                    | "kuwo"
                                    | "kugou"
                                    | "migu"
                                    | "bilibili"
                                    | "qishui"
                                    | "apple"
                                    | "spotify"
                            )
                        )
                    })
            }
            _ => false,
        }
}
fn public_link(v: &Value) -> bool {
    let Some(s) = v.as_str() else { return false };
    if s.len() > 280 || !s.is_ascii() {
        return false;
    }
    let slug = |x: &str| {
        !x.is_empty()
            && x.len() <= 128
            && x.bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"-_".contains(&b))
    };
    if let Some(path) = s.strip_prefix("https://github.com/") {
        path.split_once('/').is_some_and(|(user, repo)| {
            slug(user)
                && user.len() <= 39
                && !user.contains('_')
                && !user.starts_with('-')
                && !user.ends_with('-')
                && !user.contains("--")
                && !matches!(repo, "" | "." | "..")
                && repo.len() <= 100
                && repo
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"-_.".contains(&b))
        })
    } else if let Some(path) = s.strip_prefix("https://www.bilibili.com/video/") {
        (path.starts_with("BV")
            && path.len() == 12
            && path.bytes().all(|b| b.is_ascii_alphanumeric()))
            || path.strip_prefix("av").is_some_and(|id| {
                !id.is_empty()
                    && !id.starts_with('0')
                    && id.len() <= 19
                    && id.bytes().all(|b| b.is_ascii_digit())
            })
    } else {
        s.strip_prefix("https://www.xiaohongshu.com/explore/")
            .is_some_and(slug)
    }
}

pub(super) fn valid(c: &Change) -> bool {
    let Some(k) = kind(c) else { return false };
    if !(1..=253402300799999).contains(&c.modified_ms) {
        return false;
    }
    let v = &c.value;
    if c.deleted {
        return v.is_null();
    }
    if v["version"] != 1 {
        return false;
    }
    let songs = || v["songs"].as_array().is_some_and(|a| a.iter().all(song));
    match k {
        "book" => {
            fields(v, &["version", "title", "author", "kind", "favorite"])
                && text(&v["title"], 256)
                && text(&v["author"], 256)
                && text(&v["kind"], 16)
                && v["favorite"].is_boolean()
        }
        "position" => {
            fields(
                v,
                &[
                    "version", "page", "section", "offset", "percent", "finished",
                ],
            ) && unsigned(&v["page"], 5_000_000)
                && text(&v["section"], 1024)
                && v["section"].as_str().is_some_and(|s| {
                    !s.contains(['#', '?', ':'])
                        && !s.split('/').any(|part| matches!(part, "." | ".."))
                })
                && unsigned(&v["offset"], 50_000_000)
                && matches!(v["percent"].as_i64(), Some(-1..=100))
                && v["finished"].is_boolean()
        }
        "read" => fields(v, &["version", "read"]) && v["read"].is_boolean(),
        "star" => fields(v, &["version", "starred"]) && v["starred"].is_boolean(),
        "interest" => {
            fields(v, &["version", "title", "url", "scope", "by", "saved"])
                && hex(v["scope"].as_str().unwrap_or(""), 64)
                && text(&v["title"], 256)
                && public_link(&v["url"])
                && v.get("by").is_none_or(|b| text(b, 160))
                && v.get("saved").is_none_or(|s| {
                    s.as_str().is_some_and(|s| {
                        s.len() == 10
                            && chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d")
                                .is_ok_and(|d| (2000..=2100).contains(&chrono::Datelike::year(&d)))
                    })
                })
        }
        "playlist" => fields(v, &["version", "title", "songs"]) && text(&v["title"], 80) && songs(),
        "favorites" => fields(v, &["version", "songs"]) && songs(),
        "queue" => {
            let n = v["songs"].as_array().map_or(0, Vec::len);
            fields(
                v,
                &["version", "songs", "index", "mode", "position", "shuffle"],
            ) && songs()
                && v["index"].as_u64().is_some_and(|i| i < n as u64)
                && unsigned(&v["position"], 604800000)
                && matches!(
                    v["mode"].as_str(),
                    Some("ORDERED" | "ALL" | "ONE" | "RANDOM")
                )
                && v.get("shuffle").is_none_or(|s| {
                    v["mode"] == "RANDOM"
                        && s.as_array().is_some_and(|a| {
                            let mut seen = vec![false; n];
                            a.len() == n
                                && a.iter().all(|i| {
                                    i.as_u64().is_some_and(|i| {
                                        i < n as u64
                                            && !std::mem::replace(&mut seen[i as usize], true)
                                    })
                                })
                        })
                })
        }
        "history" => {
            fields(v, &["version", "playedAt", "song"])
                && song(&v["song"])
                && matches!(v["playedAt"].as_i64(), Some(1..=253402300799999))
        }
        _ => false,
    }
}
