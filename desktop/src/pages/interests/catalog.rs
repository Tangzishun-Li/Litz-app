use super::import::{field, folder_id, link, record, repo_valid, tags, user_valid};
use super::model::*;
use reqwest::{redirect::Policy, Client, Url};
use serde_json::Value;
use std::{collections::BTreeMap, time::Duration};

pub(super) struct Page {
    pub data: Value,
    pub next: Option<bool>,
}

pub(super) type Fetch<'a> = dyn FnMut(&str, bool) -> Result<Page, String> + 'a;

pub(super) fn client() -> Result<Client, String> {
    Client::builder()
        .redirect(Policy::none())
        .https_only(true)
        .user_agent("Litz-Interests")
        .connect_timeout(Duration::from_secs(8))
        .timeout(Duration::from_secs(20))
        .build()
        .map_err(|_| "无法启动公开接口".into())
}

pub(super) async fn fetch(http: &Client, url: &str, stars: bool) -> Result<Page, String> {
    let url = Url::parse(url).map_err(|_| "公开地址无效")?;
    if !matches!(url.host_str(), Some("api.github.com" | "api.bilibili.com"))
        || url.scheme() != "https"
        || url.port().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return Err("仅限 GitHub 与 B 站公开接口".into());
    }
    let response = http
        .get(url)
        .header(
            "Accept",
            if stars {
                "application/vnd.github.star+json"
            } else {
                "application/json"
            },
        )
        .send()
        .await
        .map_err(|_| "未能连接公开接口，请检查网络")?;
    match response.status().as_u16() {
        200 => {}
        403 | 412 | 429 => return Err("公开访问受限，请稍后再试或导入自己的清单".into()),
        404 => return Err("公开内容不可见或暂无正式版本".into()),
        code => return Err(format!("公开接口暂不可用（HTTP {code}）")),
    }
    let next = response
        .headers()
        .get("Link")
        .and_then(|h| h.to_str().ok())
        .map(|s| s.contains("rel=\"next\""));
    Ok(Page {
        data: read_json(response).await?,
        next,
    })
}

pub(super) async fn read_json(mut response: reqwest::Response) -> Result<Value, String> {
    let mut data = vec![];
    const LIMIT: usize = 4 * 1024 * 1024;
    while let Some(chunk) = response.chunk().await.map_err(|_| "读取公开接口中断")? {
        if data.len() + chunk.len() > LIMIT {
            return Err("响应过大，已停止读取".into());
        }
        data.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&data).map_err(|_| "接口未返回 JSON".into())
}

fn repo(json: &Value, now: i64) -> Option<Item> {
    let title = field(json, &["full_name"]);
    if !repo_valid(&title) || json["private"].as_bool() == Some(true) {
        return None;
    }
    let mut row = link(&format!("https://github.com/{title}"), now)?;
    row.external = Some(json["id"].as_u64().filter(|n| *n > 0)?);
    row.stars = json["stargazers_count"].as_u64();
    row.language = limit(&field(json, &["language"]), 60);
    row.caption = limit(&field(json, &["description"]), 420);
    row.words = tags(&json["topics"]);
    row.license = limit(&field(&json["license"], &["spdx_id", "name"]), 60);
    row.updated = date(&field(json, &["pushed_at", "updated_at"]));
    row.published = date(&field(json, &["created_at"]));
    row.missing = json["disabled"].as_bool() == Some(true);
    Some(row)
}

fn collect_page(
    batch: &mut Batch,
    index: &mut Index,
    key: &str,
    get: &mut Fetch<'_>,
) -> Result<bool, String> {
    let github = batch.user.is_some();
    let n = batch.report.pages + 1;
    let url = if github {
        format!("https://api.github.com/users/{key}/starred?per_page=100&page={n}")
    } else {
        format!("https://api.bilibili.com/x/v3/fav/resource/list?media_id={key}&ps=20&pn={n}")
    };
    let page = get(&url, github)?;
    let (values, more, folder) = if github {
        let list = page.data.as_array().ok_or("未收到项目列表")?;
        (
            list.as_slice(),
            page.next.unwrap_or(list.len() == 100),
            "GitHub Stars".to_string(),
        )
    } else {
        if page.data["code"].as_i64() != Some(0) {
            return Err("收藏夹未向访客开放，或暂时限流".into());
        }
        let data = &page.data["data"];
        let expected = data["info"]["media_count"].as_u64();
        let more = data["has_more"].as_bool().ok_or("未收到翻页状态")?;
        let list = match data["medias"].as_array() {
            Some(list) => list.as_slice(),
            None if expected == Some(0) && !more => &[],
            None => return Err("未收到公开收藏列表".into()),
        };
        if !more && expected.is_some_and(|e| e > (batch.report.total + list.len()) as u64) {
            batch.report.gap = "部分内容不可见".into();
        }
        let name = field(&data["info"], &["title"]);
        (
            list,
            more,
            if name.is_empty() {
                batch.label.clone()
            } else {
                limit(&name, 64)
            },
        )
    };
    if values.len() > if github { 100 } else { 20 } {
        return Err("返回条数异常".into());
    }
    let before = batch.rows.len();
    batch.report.total += values.len();
    for v in values {
        let row = if github {
            repo(v.get("repo").unwrap_or(v), batch.report.when).map(|mut item| {
                item.saved = date(&field(v, &["starred_at"]));
                item.folders.insert(folder.clone());
                item
            })
        } else if v["type"].as_i64().unwrap_or(2) == 2 {
            record(v, batch.report.when, &folder, true)
        } else {
            None
        };
        if let Some(item) = row {
            if github
                && (index.find(&batch.rows, &item).is_some() || batch.rows.contains_key(&item.key))
            {
                batch.report.gap = "翻页重叠，可能遗漏部分项目".into();
            }
            index.merge(&mut batch.rows, item);
        } else {
            batch.report.skipped += 1;
        }
    }
    batch.report.pages += 1;
    if before == batch.rows.len() && (more || !values.is_empty()) {
        batch.report.gap = "本页没有新增可识别条目，已停止翻页".into();
        return Ok(false);
    }
    Ok(more)
}

pub(super) fn collect(
    raw: &str,
    github: bool,
    now: i64,
    get: &mut Fetch<'_>,
) -> Result<Batch, String> {
    let mut batch = Batch::default();
    let key = if github {
        let user = raw.trim().to_ascii_lowercase();
        if !user_valid(&user) {
            return Err("请填 GitHub 公开用户名，无需令牌".into());
        }
        batch.user = Some(user.clone());
        batch.label = format!("GitHub · {user}");
        user
    } else {
        let id = folder_id(raw).ok_or("请输入公开收藏夹编号或含 fid 的链接")?;
        batch.label = format!("B 站 · {id}");
        id
    };
    let mut index = Index::default();
    batch.report.when = now;
    loop {
        if batch.report.pages >= if github { 50 } else { 150 } {
            batch.report.gap = "已到单次读取上限，可用自己的导出清单补充".into();
            break;
        }
        match collect_page(&mut batch, &mut index, &key, get) {
            Ok(false) => break,
            Ok(true) => {}
            Err(e) if batch.report.pages == 0 => return Err(e),
            Err(e) => {
                batch.report.gap = format!("第 {} 页 · {e}", batch.report.pages + 1);
                break;
            }
        }
    }
    Ok(batch)
}

pub(super) fn discover(
    query: &str,
    recent: bool,
    now: i64,
    get: &mut Fetch<'_>,
) -> Result<Vec<Item>, String> {
    let term = query.trim();
    if !(1..=100).contains(&term.chars().count()) {
        return Err("请输入 1 到 100 个字符的关键词".into());
    }
    let mut url =
        Url::parse("https://api.github.com/search/repositories").map_err(|_| "搜索地址异常")?;
    url.query_pairs_mut()
        .append_pair("q", &format!("{term} archived:false"))
        .append_pair("sort", if recent { "updated" } else { "stars" })
        .append_pair("order", "desc")
        .append_pair("per_page", "30");
    let page = get(url.as_str(), false)?;
    if page.data["incomplete_results"].as_bool() == Some(true) {
        return Err("搜索不完整，请缩小范围".into());
    }
    let list = page.data["items"].as_array().ok_or("搜索结果格式异常")?;
    Ok(list.iter().take(30).filter_map(|v| repo(v, now)).collect())
}

pub(super) fn releases(rows: &[Item], get: &mut Fetch<'_>) -> (BTreeMap<String, Release>, String) {
    let mut found = BTreeMap::new();
    let mut reason = String::new();
    for item in rows
        .iter()
        .filter(|i| i.watch && !i.missing && i.origin == Origin::Github && repo_valid(&i.title))
        .take(12)
    {
        let result = get(
            &format!(
                "https://api.github.com/repos/{}/releases/latest",
                item.title
            ),
            false,
        );
        let page = match result {
            Ok(page) => page,
            Err(e) => {
                reason = e;
                if reason.starts_with("公开访问受限") || reason.starts_with("未能连接") {
                    break;
                }
                continue;
            }
        };
        if let Some(rel) = release(&page.data, item.release.as_ref()) {
            found.insert(item.key.clone(), rel);
        } else {
            reason = "暂无正式版本".into();
        }
    }
    let mut message = format!("已核对 {} / {} 个项目", found.len(), rows.len());
    if found.len() != rows.len() {
        message.push_str(&format!("，其余保留旧结果。{reason}"));
    }
    (found, message)
}

pub(super) fn release(json: &Value, previous: Option<&Release>) -> Option<Release> {
    let tag = limit(&field(json, &["tag_name"]), 120);
    if tag.is_empty()
        || json["prerelease"].as_bool() == Some(true)
        || json["draft"].as_bool() == Some(true)
    {
        return None;
    }
    Some(Release {
        unseen: previous.is_some_and(|old| old.unseen || old.tag != tag),
        tag,
        label: limit(&field(json, &["name"]), 180),
        day: date(&field(json, &["published_at"])),
    })
}
