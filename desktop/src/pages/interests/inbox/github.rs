//! Read-only GitHub requests. Public repository calls never carry the inbox credential.
use super::{catalog, import, model::*, Auth, Repo};
use reqwest::{header, Client, Request, Url};
use serde_json::Value;
use std::collections::BTreeSet;

const API: &str = "https://api.github.com";
const PAGE_SIZE: usize = 50;
const PAGE_LIMIT: usize = 10;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Problem {
    Offline,
    Auth,
    Limited,
    Missing,
    Data,
}

impl Problem {
    pub(super) fn message(self) -> &'static str {
        match self {
            Self::Offline => "无法连接 GitHub，请检查网络后重试",
            Self::Auth => "请核对账号和 notifications 权限，断开后可重新连接",
            Self::Limited => "GitHub 暂时限制了请求，请稍后重试",
            Self::Missing => "项目不可见或暂无正式版本",
            Self::Data => "未能完整读取 GitHub 数据，请稍后重试",
        }
    }
}

pub(super) type Result<T> = std::result::Result<T, Problem>;

enum Endpoint<'a> {
    Pulls(&'a str),
    Latest(&'a str),
    User(&'a str),
    Unread(&'a str, usize),
}

impl Endpoint<'_> {
    fn build(&self, client: &Client) -> Result<Request> {
        let request = match *self {
            Self::Pulls(repo) | Self::Latest(repo) => {
                if !import::repo_valid(repo) {
                    return Err(Problem::Data);
                }
                let path = match self {
                    Self::Pulls(_) => "pulls?state=open&sort=updated&direction=desc&per_page=1",
                    _ => "releases/latest",
                };
                client.get(format!("{API}/repos/{repo}/{path}"))
            }
            Self::User(token) => client.get(format!("{API}/user")).bearer_auth(token),
            Self::Unread(token, page) => client
                .get(format!(
                    "{API}/notifications?all=false&per_page={PAGE_SIZE}&page={page}"
                ))
                .bearer_auth(token),
        };
        request
            .header(header::ACCEPT, "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2026-03-10")
            .build()
            .map_err(|_| Problem::Auth)
    }

    async fn read(&self, client: &Client) -> Result<Page> {
        let response = client
            .execute(self.build(client)?)
            .await
            .map_err(|_| Problem::Offline)?;
        match response.status().as_u16() {
            200 => {}
            401 => return Err(Problem::Auth),
            403 if matches!(self, Self::Unread(..) | Self::User(_))
                && !response.headers().contains_key(header::RETRY_AFTER)
                && response
                    .headers()
                    .get("X-RateLimit-Remaining")
                    .is_none_or(|n| n != "0") =>
            {
                return Err(Problem::Auth)
            }
            403 | 429 => return Err(Problem::Limited),
            404 if matches!(self, Self::Latest(_) | Self::Pulls(_)) => {
                return Err(Problem::Missing)
            }
            _ => return Err(Problem::Data),
        }
        let headers = response.headers();
        let links = headers.get(header::LINK).and_then(|v| v.to_str().ok());
        let next = links.map(|s| s.contains("rel=\"next\""));
        let last = links.and_then(last_page);
        let interval = headers
            .get("X-Poll-Interval")
            .and_then(|v| v.to_str().ok())
            .and_then(|n| n.parse::<u64>().ok())
            .unwrap_or(60)
            .clamp(60, 86400);
        let data = catalog::read_json(response)
            .await
            .map_err(|_| Problem::Data)?;
        Ok(Page {
            data,
            next,
            last,
            interval,
        })
    }
}

struct Page {
    data: Value,
    next: Option<bool>,
    last: Option<u64>,
    interval: u64,
}

// Only read the numeric page. Never follow a response-supplied URL with credentials.
fn last_page(link: &str) -> Option<u64> {
    let last = link.split(',').find(|part| part.contains("rel=\"last\""))?;
    let url = Url::parse(last.trim().strip_prefix('<')?.split_once('>')?.0).ok()?;
    let page = url
        .query_pairs()
        .find(|(key, _)| key == "page")?
        .1
        .parse()
        .ok()?;
    (page > 0).then_some(page)
}

pub(super) struct Pull {
    pub number: u64,
    pub title: String,
    pub updated: i64,
}

pub(super) struct Pulls {
    pub count: u64,
    pub partial: bool,
    pub latest: Option<Pull>,
}

fn stamp(v: &Value) -> i64 {
    v["updated_at"]
        .as_str()
        .and_then(|s| chrono::DateTime::parse_from_rfc3339(s).ok())
        .map_or(0, |d| d.timestamp_millis())
}

fn title(subject: &Value) -> String {
    let s = subject["title"].as_str().unwrap_or_default();
    let plain: String = s.chars().filter(|c| !c.is_control()).take(240).collect();
    if plain.trim().is_empty() {
        "查看 GitHub 动态".into()
    } else {
        plain
    }
}

fn pulls(page: Page) -> Result<Pulls> {
    let rows = page.data.as_array().ok_or(Problem::Data)?;
    let latest = match rows.as_slice() {
        [] => None,
        [one] => Some(Pull {
            number: one["number"]
                .as_u64()
                .filter(|n| *n > 0)
                .ok_or(Problem::Data)?,
            title: title(one),
            updated: stamp(one),
        }),
        _ => return Err(Problem::Data),
    };
    // One open PR per page makes the last page the total, independent of issues.
    // Some large repositories only send "next". In that case label a lower bound.
    if rows.is_empty() && (page.next == Some(true) || page.last.is_some()) {
        return Err(Problem::Data);
    }
    let partial = page.next == Some(true) && page.last.is_none();
    let count = page
        .last
        .unwrap_or(if partial { 2 } else { rows.len() as u64 });
    Ok(Pulls {
        count,
        partial,
        latest,
    })
}

pub(super) struct Project {
    pub repo: Repo,
    pub pulls: Result<Pulls>,
    pub release: Result<Option<Release>>,
}

pub(super) async fn projects(repos: Vec<Repo>) -> Result<Vec<Project>> {
    let client = catalog::client().map_err(|_| Problem::Offline)?;
    let mut results = Vec::new();
    for repo in repos {
        let pulls = Endpoint::Pulls(&repo.name)
            .read(&client)
            .await
            .and_then(pulls);
        let release = match pulls {
            Err(e @ (Problem::Limited | Problem::Offline)) => Err(e),
            _ => match Endpoint::Latest(&repo.name).read(&client).await {
                Ok(page) => catalog::release(&page.data, None)
                    .map(Some)
                    .ok_or(Problem::Data),
                Err(Problem::Missing) => Ok(None),
                Err(e) => Err(e),
            },
        };
        let stop = matches!(release, Err(Problem::Limited | Problem::Offline));
        results.push(Project {
            repo,
            pulls,
            release,
        });
        if stop {
            break;
        }
    }
    Ok(results)
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(super) enum Kind {
    Pull,
    Issue,
    Release,
    Other,
}

pub(super) struct Notice {
    pub id: String,
    pub repo: String,
    pub title: String,
    pub kind: Kind,
    pub reason: String,
    pub updated: i64,
    pub link: String,
}

impl Notice {
    pub fn mentioned(&self) -> bool {
        self.reason == "mention"
    }

    pub fn review(&self) -> bool {
        self.reason == "review_requested"
    }

    pub fn label(&self) -> &'static str {
        match self.reason.as_str() {
            "mention" => "提到我",
            "team_mention" => "提到团队",
            "review_requested" => "请求审查",
            "assign" => "指派给我",
            "state_change" => "状态变更",
            "ci_activity" => "工作流",
            "author" => "我发起的",
            "comment" => "我参与的",
            "security_alert" => "安全提醒",
            "approval_requested" => "请求批准",
            "invitation" => "邀请",
            _ => "订阅动态",
        }
    }

    fn parse(v: &Value) -> Result<Self> {
        let id = v["id"]
            .as_str()
            .filter(|s| !s.is_empty() && s.len() <= 100)
            .ok_or(Problem::Data)?;
        let repo = v["repository"]["full_name"]
            .as_str()
            .filter(|s| import::repo_valid(s));
        let subject = &v["subject"];
        let (kind, path) = match subject["type"].as_str().unwrap_or_default() {
            "PullRequest" => (Kind::Pull, Some(("pulls", "pull"))),
            "Issue" => (Kind::Issue, Some(("issues", "issues"))),
            "Discussion" => (Kind::Other, Some(("discussions", "discussions"))),
            "Release" => (Kind::Release, None),
            _ => (Kind::Other, None),
        };
        let link = repo
            .and_then(|name| {
                if subject["type"] == "Release" {
                    return Some(format!("https://github.com/{name}/releases"));
                }
                let (api, web) = path?;
                let url = subject["url"].as_str()?;
                let suffix = url.strip_prefix(&format!("{API}/repos/{name}/{api}/"))?;
                let number = suffix.parse::<u64>().ok().filter(|n| *n > 0)?;
                Some(format!("https://github.com/{name}/{web}/{number}"))
            })
            .unwrap_or_else(|| "https://github.com/notifications".to_string());
        Ok(Self {
            id: id.to_owned(),
            repo: repo.unwrap_or("GitHub").into(),
            title: title(subject),
            reason: limit(v["reason"].as_str().unwrap_or_default(), 64),
            updated: stamp(v),
            kind,
            link,
        })
    }
}

#[derive(Default)]
pub(super) struct Mail {
    pub rows: Vec<Notice>,
    pub partial: bool,
    pub interval: u64,
}

impl Mail {
    fn append(&mut self, page: Page, seen: &mut BTreeSet<String>) -> Result<bool> {
        self.interval = self.interval.max(page.interval);
        let list = page
            .data
            .as_array()
            .filter(|s| s.len() <= PAGE_SIZE)
            .ok_or(Problem::Data)?;
        for v in list {
            if v["unread"] != true {
                continue;
            }
            let row = Notice::parse(v)?;
            if seen.insert(row.id.clone()) {
                self.rows.push(row);
            }
        }
        Ok(page.next.unwrap_or(list.len() == PAGE_SIZE) && !list.is_empty())
    }
}

pub(super) async fn notifications(mut auth: Auth) -> Result<(Auth, Mail)> {
    let client = catalog::client().map_err(|_| Problem::Offline)?;
    let profile = Endpoint::User(&auth.token).read(&client).await?;
    auth.identify(&profile.data)?;
    let mut seen = BTreeSet::new();
    let mut mail = Mail::default();
    for page in 1..=PAGE_LIMIT {
        let data = Endpoint::Unread(&auth.token, page).read(&client).await?;
        mail.partial = mail.append(data, &mut seen)?;
        if !mail.partial {
            break;
        }
    }
    mail.rows.sort_by_key(|n| std::cmp::Reverse(n.updated));
    Ok((auth, mail))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn page(data: Value, next: bool) -> Page {
        Page {
            data,
            next: Some(next),
            last: None,
            interval: 90,
        }
    }

    #[test]
    fn only_personal_reads_have_authorization_and_all_routes_are_fixed() {
        let client = catalog::client().unwrap();
        let sample = "synthetic-only";
        for endpoint in [
            Endpoint::User(sample),
            Endpoint::Unread(sample, 2),
            Endpoint::Latest("sample/reader"),
            Endpoint::Pulls("sample/reader"),
        ] {
            let request = endpoint.build(&client).unwrap();
            assert_eq!(request.url().host_str(), Some("api.github.com"));
            assert_eq!(request.method(), reqwest::Method::GET);
            assert!(!request.url().as_str().contains(sample));
            assert_eq!(
                request.headers().contains_key(header::AUTHORIZATION),
                matches!(endpoint, Endpoint::User(_) | Endpoint::Unread(_, _))
            );
            if matches!(endpoint, Endpoint::Pulls(_)) {
                assert_eq!(request.url().path(), "/repos/sample/reader/pulls");
                assert!(request
                    .url()
                    .as_str()
                    .ends_with("state=open&sort=updated&direction=desc&per_page=1"));
            }
        }
        assert!(Endpoint::Latest("sample/../other").build(&client).is_err());
    }

    #[test]
    fn count_only_open_pulls_and_distinguish_unknown_totals() {
        let mut first = page(json!([{"number":17, "title":"First pull"}]), true);
        first.last = last_page(
            r#"<https://api.github.com/repositories/1/pulls?page=2>; rel="next", <https://api.github.com/repositories/1/pulls?per_page=1&page=31>; rel="last""#,
        );
        let result = pulls(first).unwrap();
        assert_eq!(result.count, 31);
        assert!(!result.partial);
        assert_eq!(result.latest.unwrap().number, 17);
        assert_eq!(pulls(page(json!([]), false)).unwrap().count, 0);
        assert_eq!(pulls(page(json!([{"number":2}]), false)).unwrap().count, 1);
        assert!(pulls(page(json!([{"number":2}]), true)).unwrap().partial);
        assert!(pulls(page(json!({"open_issues_count":250}), false)).is_err());
    }

    #[test]
    fn unread_threads_deduplicate_and_never_open_untrusted_subjects() {
        let mut mail = Mail::default();
        let mut seen = BTreeSet::new();
        let mention = json!({"id":"1","reason":"mention","unread":true,"repository":{"full_name":"demo/example"},
            "subject":{"title":"Reply","type":"PullRequest","url":"https://api.github.com/repos/demo/example/pulls/7"}});
        let next = page(json!([mention,{"id":"3","unread":false}]), true);
        assert!(mail.append(next, &mut seen).unwrap());
        let other = json!({"id":"2","reason":"team_mention","unread":true,"repository":{"full_name":"demo/example"},
            "subject":{"title":"Issue","type":"Issue","url":"https://example.invalid/untrusted"}});
        assert!(!mail
            .append(page(json!([mention, other]), false), &mut seen)
            .unwrap());
        assert_eq!(mail.interval, 90);
        assert_eq!(mail.rows.len(), 2);
        assert!(mail.rows[0].mentioned());
        assert!(!mail.rows[1].mentioned());
        assert_eq!(mail.rows[1].reason, "team_mention");
        assert_eq!(mail.rows[0].link, "https://github.com/demo/example/pull/7");
        assert_eq!(mail.rows[1].link, "https://github.com/notifications");
        assert!(mail.append(page(json!({}), false), &mut seen).is_err());
    }
}
