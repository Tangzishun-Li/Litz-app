use super::model::*;
use serde_json::Value;
use std::io::Read;

pub(super) fn user_valid(user: &str) -> bool {
    (1..=39).contains(&user.len())
        && !user.starts_with('-')
        && !user.ends_with('-')
        && !user.contains("--")
        && user.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
}

pub(super) fn repo_valid(name: &str) -> bool {
    let Some((user, repo)) = name.split_once('/') else {
        return false;
    };
    user_valid(user)
        && !matches!(repo, "." | "..")
        && (1..=100).contains(&repo.len())
        && repo
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
}

fn positive(s: &str) -> bool {
    !s.starts_with('0') && (1..=19).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_digit())
}

fn slug(s: &str) -> bool {
    (1..=128).contains(&s.len())
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b))
}

fn address(s: &str) -> Option<(String, Vec<&str>, &str)> {
    if s.len() > 2056
        || s.chars()
            .any(|c| c.is_control() || c.is_whitespace() || c == '\\')
    {
        return None;
    }
    let (scheme, rest) = s.split_once("://")?;
    if !matches!(scheme.to_ascii_lowercase().as_str(), "http" | "https") {
        return None;
    }
    // Inspect the literal authority and path before normalization. Reject credentials, ports and traversal.
    let rest = rest.split('#').next()?;
    let (base, query) = rest.split_once('?').unwrap_or((rest, ""));
    let (host, path) = base.split_once('/').unwrap_or((base, ""));
    let parts: Vec<_> = path.trim_matches('/').split('/').collect();
    if parts
        .iter()
        .any(|part| matches!(*part, "." | "..") || part.contains('%'))
    {
        return None;
    }
    Some((host.to_ascii_lowercase(), parts, query))
}

fn bili(host: &str) -> bool {
    matches!(
        host,
        "www.bilibili.com" | "bilibili.com" | "m.bilibili.com" | "space.bilibili.com"
    )
}

pub(super) fn folder_id(raw: &str) -> Option<String> {
    let raw = raw.trim();
    let id = raw.strip_prefix("ml").unwrap_or(raw);
    if positive(id) {
        return Some(id.into());
    }
    let (host, path, query) = address(raw)?;
    if !bili(&host) {
        return None;
    }
    if let ["medialist", "play", mid, ..] = path.as_slice() {
        let n = mid.strip_prefix("ml").unwrap_or(mid);
        return positive(n).then(|| n.into());
    }
    query.split('&').find_map(|part| {
        let (k, v) = part.split_once('=')?;
        (matches!(k, "fid" | "media_id") && positive(v)).then(|| v.into())
    })
}

fn video(id: &str, now: i64) -> Option<Item> {
    let av = id.strip_prefix("av").filter(|s| positive(s));
    if !(av.is_some()
        || (id.starts_with("BV")
            && id.len() == 12
            && id[2..].bytes().all(|b| b.is_ascii_alphanumeric())))
    {
        return None;
    }
    let mut row = Item::link(
        Origin::Bili,
        format!("b:{id}"),
        id.into(),
        format!("https://www.bilibili.com/video/{id}"),
        now,
    );
    row.external = av.and_then(|n| n.parse().ok());
    Some(row)
}

pub(super) fn link(s: &str, now: i64) -> Option<Item> {
    let (host, parts, _query) = address(s)?;
    match host.as_str() {
        "github.com" | "www.github.com" => {
            let [owner, project, ..] = parts.as_slice() else {
                return None;
            };
            let name = format!(
                "{}/{}",
                owner,
                project.strip_suffix(".git").unwrap_or(project)
            );
            if !repo_valid(&name) {
                return None;
            }
            let mut row = Item::link(
                Origin::Github,
                format!("g:{}", name.to_ascii_lowercase()),
                name.clone(),
                format!("https://github.com/{name}"),
                now,
            );
            row.by = (*owner).into();
            Some(row)
        }
        site if bili(site) => match parts.as_slice() {
            ["video", id, ..] => video(id, now),
            _ => None,
        },
        "xiaohongshu.com" | "www.xiaohongshu.com" | "xhslink.cn" => {
            let id = match parts.as_slice() {
                ["explore", id, ..]
                | ["discovery", "item", id, ..]
                | ["user", "profile", _, id, ..]
                    if slug(id) =>
                {
                    *id
                }
                _ => return None,
            };
            // Keep the canonical public note, never a shared tracking token.
            Some(Item::link(
                Origin::Red,
                format!("x:{id}"),
                format!("小红书笔记 · {}", &id[id.len().saturating_sub(6)..]),
                format!("https://www.xiaohongshu.com/explore/{id}"),
                now,
            ))
        }
        "xhslink.com" | "www.xhslink.com" | "b23.tv"
            if parts.len() <= 3 && parts.iter().all(|s| slug(s)) =>
        {
            let (kind, label) = if host == "b23.tv" {
                (Origin::Bili, "B 站分享")
            } else {
                (Origin::Red, "小红书笔记")
            };
            let last = parts.last()?;
            let path = parts.join("/");
            Some(Item::link(
                kind,
                format!("s:{}/{path}", host.trim_start_matches("www.")),
                format!("{label} · {}", &last[last.len().saturating_sub(6)..]),
                format!("https://{host}/{path}"),
                now,
            ))
        }
        _ => None,
    }
}

fn scan(line: &str, now: i64) -> Result<Vec<Item>, String> {
    let lower = line.to_ascii_lowercase();
    let mut start = 0;
    let mut found = vec![];
    let mut prefix = "";
    while let Some(offset) = lower[start..].find("http") {
        start += offset;
        if !(lower[start..].starts_with("http://") || lower[start..].starts_with("https://")) {
            start += 4;
            continue;
        }
        let end = line[start..]
            .find(|c: char| c.is_whitespace() || "<>\"'，。？！、；：【】（）《》".contains(c))
            .map_or(line.len(), |e| e + start);
        if let Some(item) = link(
            line[start..end].trim_end_matches(['.', ',', '!', ')', ']']),
            now,
        ) {
            if found.is_empty() {
                prefix = &line[..start];
            }
            if found.len() >= MAX_ROWS {
                return Err("单行最多一万条链接".into());
            }
            found.push(item);
        }
        start = end;
    }
    if found.is_empty() {
        found.extend(video(line.trim(), now));
    }
    if let [row] = found.as_mut_slice() {
        let name = prefix.trim_matches(|c: char| c.is_whitespace() || "。【】- |".contains(c));
        if row.origin != Origin::Github && !name.is_empty() {
            row.title = limit(name, 160);
        }
    }
    Ok(found)
}

pub(super) fn field(data: &Value, keys: &[&str]) -> String {
    keys.iter()
        .find_map(|k| match &data[*k] {
            Value::String(s) if !s.trim().is_empty() && s != "null" => Some(s.trim().to_string()),
            Value::Number(n) => Some(n.to_string()),
            _ => None,
        })
        .unwrap_or_default()
}

pub(super) fn tags(list: &Value) -> Vec<String> {
    list.as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .filter(|t| !t.trim().is_empty())
        .take(30)
        .map(|s| limit(s, 80))
        .collect()
}

pub(super) fn record(data: &Value, now: i64, folder: &str, from_bili: bool) -> Option<Item> {
    let id = field(data, &["bvid", "bv_id", "bv", "bv号", "BV号"]);
    let mut aid = field(data, &["aid", "avid"]);
    if aid.is_empty() && (from_bili || !id.is_empty()) {
        aid = field(data, &["id"]);
    }
    let url = field(
        data,
        &[
            "url",
            "link",
            "uri",
            "short_link",
            "链接",
            "视频链接",
            "视频地址",
            "网址",
            "笔记链接",
        ],
    );
    let mut row = video(&id, now)
        .or_else(|| link(&url, now))
        .or_else(|| video(&format!("av{aid}"), now))?;
    if from_bili && row.origin != Origin::Bili {
        return None;
    }
    let title = field(data, &["title", "name", "标题", "视频标题"]);
    if row.origin != Origin::Github && !title.is_empty() {
        row.title = limit(&title, 180);
    }
    if row.origin == Origin::Bili && positive(&aid) && !row.key.starts_with("b:av") {
        row.external = aid.parse().ok();
    }
    let by = field(&data["upper"], &["name"]);
    let by = if by.is_empty() {
        field(&data["owner"], &["name"])
    } else {
        by
    };
    let by = if by.is_empty() {
        field(
            data,
            &["author", "up", "upper", "up主", "UP主", "作者", "uname"],
        )
    } else {
        by
    };
    if !by.is_empty() {
        row.by = limit(&by, 100);
    }
    row.caption = limit(&field(data, &["intro", "desc", "description", "简介"]), 360);
    row.saved = date(&field(
        data,
        &[
            "fav_time",
            "favTime",
            "favorite_time",
            "starred_at",
            "saved_at",
            "收藏时间",
            "收藏日期",
        ],
    ));
    row.published = date(&field(
        data,
        &["pubtime", "pubdate", "published_at", "发布时间"],
    ));
    row.words = tags(&data["tags"]);
    if row.words.is_empty() {
        row.words = field(data, &["tags", "tag", "分区", "tname", "分类"])
            .split([',', '，', '|'])
            .map(|t| limit(t, 50))
            .filter(|t| !t.is_empty())
            .take(16)
            .collect();
    }
    if !folder.is_empty() {
        row.folders.insert(limit(folder, 64));
    }
    row.missing = title.contains("已失效视频")
        || title.contains("视频已失效")
        || data["invalid"].as_bool() == Some(true);
    Some(row)
}

fn csv(
    text: &str,
    delimiter: char,
    mut consume: impl FnMut(Vec<String>) -> Result<(), String>,
) -> Result<(), String> {
    let mut record = vec![];
    let mut field = String::new();
    let mut quoted = false;
    let mut chars = text.chars().chain(['\n']).peekable();
    while let Some(c) = chars.next() {
        if c == '"' {
            if quoted && chars.peek() == Some(&'"') {
                chars.next();
                field.push('"');
            } else {
                quoted = !quoted;
            }
        } else if !quoted && (c == delimiter || c == '\n' || c == '\r') {
            if record.len() >= 200 {
                return Err("每行最多 200 个字段".into());
            }
            record.push(std::mem::take(&mut field));
            if c != delimiter {
                if record.iter().any(|s| !s.trim().is_empty()) {
                    consume(std::mem::take(&mut record))?;
                }
                record.clear();
            }
        } else {
            field.push(c);
        }
    }
    if quoted {
        return Err("CSV 引号不完整".into());
    }
    Ok(())
}

fn visit(
    data: &Value,
    folder: &str,
    now: i64,
    add: &mut impl FnMut(Option<Item>) -> Result<(), String>,
    depth: usize,
) -> Result<(), String> {
    if depth > 32 {
        return Err("JSON 嵌套过深，请拆分清单".into());
    }
    match data {
        Value::Array(rows) => {
            for row in rows {
                visit(row, folder, now, add, depth + 1)?;
            }
        }
        Value::Object(_) => {
            let info = field(&data["info"], &["title"]);
            let f = if info.is_empty() {
                field(data, &["folder", "folder_name", "收藏夹", "收藏夹名称"])
            } else {
                info
            };
            let group = if f.is_empty() { folder } else { &f };
            if let Some(nested) = [
                "medias",
                "items",
                "list",
                "data",
                "favorites",
                "folders",
                "resources",
                "entries",
            ]
            .into_iter()
            .map(|k| &data[k])
            .find(|v| v.is_object() || v.is_array())
            {
                let name = field(data, &["title", "name"]);
                visit(
                    nested,
                    if group.is_empty() { &name } else { group },
                    now,
                    add,
                    depth + 1,
                )?;
            } else {
                add(record(data, now, group, false))?;
            }
        }
        Value::String(s) => add(scan(s, now)?.into_iter().next())?,
        _ => add(None)?,
    }
    Ok(())
}

pub(super) fn parse(text: &str, now: i64) -> Result<Batch, String> {
    if text.len() > MAX_BYTES {
        return Err("每份清单最多 8 MiB".into());
    }
    let text = text.trim_start_matches('\u{feff}').trim();
    let mut batch = Batch {
        label: "本地导入".into(),
        ..Default::default()
    };
    batch.report.when = now;
    let mut index = Index::default();
    let mut add = |row: Option<Item>| {
        batch.report.total += 1;
        if batch.report.total > MAX_ROWS {
            return Err("每份清单最多一万条".into());
        }
        if let Some(item) = row {
            index.merge(&mut batch.rows, item);
        } else {
            batch.report.skipped += 1;
        }
        Ok(())
    };
    let first = text.lines().next().unwrap_or_default();
    let delimiter = if first.contains('\t') { '\t' } else { ',' };
    if text.starts_with('{')
        || text
            .strip_prefix('[')
            .is_some_and(|s| s.trim_start().starts_with(['{', '"', '[', ']']))
    {
        // Bound structural expansion before creating an in-memory value tree.
        let mut quoted = false;
        let mut escaped = false;
        let mut depth = 0usize;
        let mut fields = 0usize;
        for b in text.bytes() {
            if quoted {
                if escaped {
                    escaped = false;
                } else if b == b'\\' {
                    escaped = true;
                } else if b == b'"' {
                    quoted = false;
                }
            } else {
                match b {
                    b'"' => quoted = true,
                    b'{' | b'[' => depth += 1,
                    b'}' | b']' => depth = depth.saturating_sub(1),
                    b',' => fields += 1,
                    _ => {}
                }
                if depth > 32 || fields > 350_000 {
                    return Err("JSON 层次或字段过多，请拆分清单".into());
                }
            }
        }
        let json: Value =
            serde_json::from_str(text).map_err(|_| "JSON 格式错误，请检查原始清单")?;
        visit(&json, "", now, &mut add, 0)?;
    } else if first.contains(delimiter)
        && first.split(delimiter).take(200).any(|s| {
            matches!(
                s.trim_matches([' ', '"']).to_lowercase().as_str(),
                "bvid"
                    | "url"
                    | "aid"
                    | "链接"
                    | "视频链接"
                    | "视频地址"
                    | "bv号"
                    | "网址"
                    | "笔记链接"
                    | "link"
            )
        })
    {
        let mut header: Vec<String> = vec![];
        csv(text, delimiter, |parts| {
            if header.is_empty() {
                if parts.iter().any(|field| field.len() > 512) {
                    return Err("表头太长，请检查分隔符或使用短标题".into());
                }
                header = parts
                    .into_iter()
                    .map(|part| part.trim().to_lowercase())
                    .collect();
                return Ok(());
            }
            let data = Value::Object(
                header
                    .iter()
                    .cloned()
                    .zip(parts.into_iter().map(Value::String))
                    .collect(),
            );
            add(record(
                &data,
                now,
                &field(&data, &["folder", "folder_name", "收藏夹", "收藏夹名称"]),
                false,
            ))
        })?;
    } else {
        for line in text.lines().filter(|s| !s.trim().is_empty()) {
            let found = scan(line, now)?;
            if found.is_empty() {
                add(None)?;
            }
            for row in found {
                add(Some(row))?;
            }
        }
    }
    if batch.rows.is_empty() {
        return Err("没有支持的收藏，请检查链接或表头".into());
    }
    Ok(batch)
}

pub(super) fn read_file(path: &std::path::Path, now: i64) -> Result<Batch, String> {
    if !path.is_file() {
        return Err("请选择普通文件".into());
    }
    let mut text = String::new();
    std::fs::File::open(path)
        .map_err(|_| "无法打开所选清单")?
        .take((MAX_BYTES + 1) as u64)
        .read_to_string(&mut text)
        .map_err(|_| "请提供 UTF-8 编码的清单")?;
    parse(&text, now)
}
