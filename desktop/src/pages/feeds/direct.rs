//! FreshRSS and Google Reader compatible endpoints. All authenticated
//! requests stay on the explicitly selected endpoint, without redirects.
use super::{
    parser::{self, clean},
    runtime::{address, client, read_reply, Cache, Cancel, OFFLINE},
    state::*,
};
use reqwest::blocking::{Client, RequestBuilder};
use serde_json::Value;
use std::collections::{BTreeMap, BTreeSet};
use zeroize::Zeroizing;

const SHAPE: &str = "服务返回的订阅或文章格式不完整";
const UNCONFIRMED: &str = "服务未确认这次修改，标记留在本机。请先刷新核对";
pub(super) type Auth = Zeroizing<String>;

pub(super) struct Batch {
    pub directory: Vec<Source>,
    pub rows: Vec<Entry>,
    pub cursor: String,
}

fn valid(s: &str, limit: usize) -> bool {
    !s.is_empty() && s.len() <= limit && s.trim() == s && !s.chars().any(char::is_control)
}

pub(super) fn account(provider: Provider, root: &str, name: &str) -> Result<Account, String> {
    let user = name.trim();
    if !valid(user, 256) {
        return Err("请填写账号名".into());
    }
    if provider == Provider::Local {
        return Ok(Account::local(user));
    }
    let site = address(root.trim(), None)
        .filter(|u| u.query().is_none() && !root.contains('#'))
        .ok_or("请输入不含查询、用户名和密码的公开 HTTPS 根地址")?;
    let mut endpoint = site.as_str().trim_end_matches('/').to_string();
    if provider == Provider::Fresh && !endpoint.ends_with("/api/greader.php") {
        endpoint.push_str("/api/greader.php");
    }
    if endpoint.len() > 1920 {
        return Err("站点地址过长".into());
    }
    Ok(Account {
        provider,
        endpoint,
        user: user.into(),
    })
}

pub(super) fn sign_in(
    a: &Account,
    password: Auth,
    cancel: &Cancel,
) -> Result<(Auth, Vec<Source>), String> {
    let site = address(&a.endpoint, None).ok_or("站点地址无效")?;
    if password.is_empty() || password.len() > 16384 {
        return Err("请填写正确的 API 密码".into());
    }
    let session = client(&site, cancel)?;
    let req = session
        .post(format!("{}/accounts/ClientLogin", a.endpoint))
        .form(&[
            ("Email", a.user.as_str()),
            ("Passwd", password.as_str()),
            ("service", "reader"),
        ]);
    drop(password);
    cancel.check()?;
    let raw = Zeroizing::new(read_reply(
        req.send().map_err(|_| OFFLINE)?,
        24 << 10,
        cancel,
    )?);
    let auth = std::str::from_utf8(&raw)
        .ok()
        .and_then(|body| body.lines().find_map(|line| line.strip_prefix("Auth=")))
        .filter(|s| valid(s, 8192) && s.is_ascii())
        .ok_or("登录未成功，请检查服务的 API 开关和专用密码")?;
    let secret = Zeroizing::new(auth.to_owned());
    let sources = Session::new(a, &secret, cancel)?.directory()?;
    Ok((secret, sources))
}

pub(super) struct Session<'a> {
    account: &'a Account,
    http: Client,
    auth: &'a str,
    cancel: &'a Cancel,
}

impl<'a> Session<'a> {
    pub fn new(a: &'a Account, auth: &'a str, cancel: &'a Cancel) -> Result<Self, String> {
        if !a.remote() || !valid(auth, 8192) || account(a.provider, &a.endpoint, &a.user)? != *a {
            return Err("当前授权无效，请重新登录".into());
        }
        let site = address(&a.endpoint, None).ok_or("站点地址无效")?;
        Ok(Self {
            account: a,
            http: client(&site, cancel)?,
            auth,
            cancel,
        })
    }
    fn request(&self, path: &str, post: bool) -> Result<RequestBuilder, String> {
        let route = format!("{}/reader/api/0/{path}", self.account.endpoint);
        let mut auth =
            reqwest::header::HeaderValue::from_str(&format!("GoogleLogin auth={}", self.auth))
                .map_err(|_| "登录授权格式有误")?;
        auth.set_sensitive(true);
        let req = if post {
            self.http.post(route)
        } else {
            self.http.get(route)
        };
        Ok(req.header(reqwest::header::AUTHORIZATION, auth))
    }
    fn call(&self, req: RequestBuilder, cap: usize) -> Result<Vec<u8>, String> {
        self.cancel.check()?;
        let res = read_reply(req.send().map_err(|_| OFFLINE)?, cap, self.cancel)?;
        self.cancel.check()?;
        Ok(res)
    }
    fn json(&self, req: RequestBuilder) -> Result<Value, String> {
        serde_json::from_slice(&self.call(req, 8 << 20)?).map_err(|_| SHAPE.into())
    }
    fn directory(&self) -> Result<Vec<Source>, String> {
        let rows = self.json(self.request("subscription/list?output=json", false)?)?;
        directory(self.account, &rows)
    }
    pub fn load(&self, cursor: &str, starred: bool, cache: &Cache) -> Result<Batch, String> {
        let directory = self.directory()?;
        let mut req = self.request(
            "stream/contents/user/-/state/com.google/reading-list?output=json&n=80",
            false,
        )?;
        if !cursor.is_empty() {
            if !valid(cursor, 512) {
                return Err("翻页位置已失效，请刷新".into());
            }
            req = req.query(&[("c", cursor)]);
        }
        if starred {
            req = req.query(&[("it", "user/-/state/com.google/starred")]);
        }
        let data = self.json(req)?;
        let mut batch = articles(self.account, directory, &data, cache, self.cancel)?;
        if batch.cursor == cursor {
            batch.cursor.clear();
        }
        Ok(batch)
    }
    pub fn submit(&self, targets: &[Target]) -> Result<(), String> {
        if targets.is_empty() || targets.len() > 20 {
            return Err("每次可提交 1 至 20 条相同标记".into());
        }
        let first = &targets[0];
        let directory = self.directory()?;
        if targets.iter().any(|t| {
            !directory.iter().any(|s| s.id == t.source)
                || t.flag != first.flag
                || t.value != first.value
                || article_key(&self.account.id(), &t.id) != t.key
        }) {
            return Err("订阅或账号已变化，标记留在本机".into());
        }
        let mut form: Vec<_> = targets.iter().map(|t| ("i", t.id.as_str())).collect();
        let rows = self.json(
            self.request("stream/items/contents?output=json", true)?
                .form(&form),
        )?;
        verify(&rows, targets)?;
        let token = Zeroizing::new(self.call(self.request("token", false)?, 4098)?);
        let text = std::str::from_utf8(&token)
            .ok()
            .map(str::trim)
            .filter(|s| valid(s, 4096))
            .ok_or("无法获取标记授权")?;
        let state = format!("user/-/state/com.google/{}", first.flag.tag());
        form.push((if first.value { "a" } else { "r" }, &state));
        form.push(("T", text));
        let req = self.request("edit-tag", true)?.form(&form);
        let result = self.call(req, 4096).map_err(|_| UNCONFIRMED)?;
        if std::str::from_utf8(&result).map(str::trim) != Ok("OK") {
            return Err(UNCONFIRMED.into());
        }
        Ok(())
    }
}

fn text(v: &Value) -> &str {
    v.as_str().unwrap_or("")
}
fn directory(a: &Account, data: &Value) -> Result<Vec<Source>, String> {
    let endpoint = address(&a.endpoint, None).ok_or("地址无效")?;
    let list = data["subscriptions"]
        .as_array()
        .filter(|r| r.len() <= 3000)
        .ok_or(SHAPE)?;
    let mut seen = BTreeSet::new();
    let mut sources = Vec::new();
    for row in list {
        let id = text(&row["id"]);
        let raw = id
            .strip_prefix("feed/")
            .filter(|s| valid(s, 2048))
            .ok_or(SHAPE)?;
        if !seen.insert(id) {
            return Err("服务返回了重复的订阅编号".into());
        }
        let link = row["url"].as_str().unwrap_or(raw);
        let title = clean(text(&row["title"]), 240);
        let label = clean(text(&row["categories"][0]["label"]), 128);
        sources.push(Source {
            id: id.into(),
            title: if title.is_empty() {
                "未命名".into()
            } else {
                title
            },
            url: address(link, None).map(String::from).unwrap_or_default(),
            group: if label == "Uncategorized" {
                String::new()
            } else {
                label
            },
            icon: parser::icon(text(&row["iconUrl"]), text(&row["htmlUrl"]), &endpoint),
            ..Default::default()
        });
    }
    Ok(sources)
}

fn articles(
    a: &Account,
    directory: Vec<Source>,
    data: &Value,
    cache: &Cache,
    cancel: &Cancel,
) -> Result<Batch, String> {
    let permitted: BTreeSet<_> = directory.iter().map(|s| s.id.as_str()).collect();
    let mut list = Vec::new();
    let mut known = BTreeSet::new();
    let account = a.id();
    for item in data["items"]
        .as_array()
        .filter(|items| items.len() <= 80)
        .ok_or(SHAPE)?
    {
        cancel.check()?;
        let source = text(&item["origin"]["streamId"]);
        let id = text(&item["id"]);
        if !permitted.contains(source) || !valid(id, 1024) || !known.insert(id) {
            continue;
        }
        let link = address(text(&item["alternate"][0]["href"]), None);
        let content = text(&item["content"]["content"]);
        let summary = text(&item["summary"]["content"]);
        let mut body = parser::body(content, link.as_ref(), false);
        let mut preview = None;
        if !summary.is_empty() && summary != content {
            let excerpt = parser::body(summary, link.as_ref(), false);
            preview = excerpt.pictures.first().map(|(_, p, _)| p.clone());
            if excerpt.chars() > body.chars()
                || excerpt.chars() == body.chars() && excerpt.pictures.len() > body.pictures.len()
            {
                body = excerpt;
            }
        }
        let thumbnail = body
            .pictures
            .first()
            .map(|(_, p, _)| p.clone())
            .or(preview)
            .or_else(|| {
                item["enclosure"]
                    .as_array()?
                    .iter()
                    .filter(|e| text(&e["type"]).starts_with("image/"))
                    .find_map(|e| {
                        super::runtime::media(text(&e["href"]), link.as_ref()).map(String::from)
                    })
            })
            .unwrap_or_default();
        let tagged = |tag: &str| {
            item["categories"].as_array().is_some_and(|tags| {
                tags.iter()
                    .any(|s| text(s).ends_with(&format!("/state/com.google/{tag}")))
            })
        };
        let title = clean(text(&item["title"]), 240);
        list.push(Entry {
            id: id.into(),
            key: article_key(&account, id),
            source: source.into(),
            title: if title.is_empty() {
                "无标题".into()
            } else {
                title
            },
            author: clean(text(&item["author"]), 120),
            link: link.map(String::from).unwrap_or_default(),
            date: item["published"]
                .as_i64()
                .unwrap_or_default()
                .clamp(0, 253402300799)
                * 1000,
            summary: body.summary(),
            thumbnail,
            body: body.cache(cache, cancel)?,
            read: tagged("read"),
            starred: tagged("starred"),
            ..Default::default()
        });
    }
    let cursor = text(&data["continuation"]);
    Ok(Batch {
        directory,
        rows: list,
        cursor: if valid(cursor, 512) {
            cursor.to_owned()
        } else {
            String::new()
        },
    })
}

#[derive(Clone)]
pub(super) struct Target {
    pub id: String,
    pub key: String,
    pub source: String,
    pub flag: Flag,
    pub value: bool,
}
pub(super) fn changes(lib: &Library) -> Vec<Target> {
    let mut result = Vec::new();
    for entry in &lib.entries {
        for flag in [Flag::Read, Flag::Star] {
            if entry.origin(flag) != Origin::Edited {
                continue;
            }
            let value = entry.value(flag);
            if let Some(t) = result.first() {
                let t: &Target = t;
                if t.flag != flag || t.value != value {
                    continue;
                }
            }
            result.push(Target {
                flag,
                value,
                id: entry.id.clone(),
                key: entry.key.clone(),
                source: entry.source.clone(),
            });
            if result.len() >= 20 {
                return result;
            }
        }
    }
    result
}

fn verify(data: &Value, targets: &[Target]) -> Result<(), String> {
    let bad = "原文章或来源已变更，未写入服务器";
    let mut ids: BTreeMap<_, _> = targets
        .iter()
        .map(|t| (t.id.as_str(), t.source.as_str()))
        .collect();
    let items = data["items"].as_array().ok_or(bad)?;
    if items.len() != targets.len() || ids.len() != targets.len() {
        return Err(bad.into());
    }
    for row in items {
        let expected = ids.remove(text(&row["id"])).ok_or(bad)?;
        if text(&row["origin"]["streamId"]) != expected {
            return Err(bad.into());
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn endpoints_and_entries_are_scoped_and_verify_the_source_before_writing() {
        let a = account(Provider::Fresh, "https://example.org/rss/", " demo ").unwrap();
        assert_eq!(a.endpoint, "https://example.org/rss/api/greader.php");
        assert!(account(
            Provider::Fresh,
            "https://example.org/login?password=1",
            "demo"
        )
        .is_err());
        let json = json!({"subscriptions":[{"id":"feed/4","title":"合成源","categories":[{"label":"分类"}]}]});
        let feeds = directory(&a, &json).unwrap();
        let input = json!({"items":[
            {"id":"x","origin":{"streamId":"feed/4"},"title":"第 1 篇","content":{"content":"文章正文"},
            "summary":{"content":"短"},"categories":["user/1/state/com.google/starred"]},
            {"id":"y","origin":{"streamId":"feed/9"}}
        ],"continuation":"42"});
        let mut store = crate::shared::Store::memory();
        let batch = articles(
            &a,
            feeds,
            &input,
            &open_cache(&mut store, &a.id()).unwrap(),
            &Cancel::default(),
        )
        .unwrap();
        assert_eq!(batch.rows.len(), 1);
        assert_eq!(batch.cursor, "42");
        assert!(batch.rows[0].starred);
        assert_eq!(batch.rows[0].summary, "文章正文");
        let mut lib = Library::default();
        lib.merge(batch.rows);
        lib.entries[0].set(Flag::Read, true, Origin::Edited);
        let targets = changes(&lib);
        assert!(verify(
            &json!({"items":[{"id":"x","origin":{"streamId":"feed/4"}}]}),
            &targets
        )
        .is_ok());
        assert!(verify(
            &json!({"items":[{"id":"x","origin":{"streamId":"feed/8"}}]}),
            &targets
        )
        .is_err());
        assert!(verify(&input, &targets).is_err());
    }
}
