//! Desktop GitHub activity. Subscription choices stay in the current collection.
//! Only public release metadata belongs in the atlas. Personal threads are session-only.
mod github;
#[cfg(test)]
mod tests;
mod view;

use super::*;
use github::{Mail, Problem, Project, Pulls};
use serde::{Deserialize, Serialize};
use std::{future::Future, time::Instant};
use tokio::sync::oneshot;
use zeroize::Zeroizing;

#[derive(Clone, PartialEq, Eq)]
struct Repo {
    key: String,
    name: String,
    external: Option<u64>,
}

fn targets(space: &Space) -> Vec<Repo> {
    space
        .rows
        .values()
        .filter(|item| {
            item.origin == Origin::Github
                && item.watch
                && !item.missing
                && import::repo_valid(&item.title)
        })
        .take(12)
        .map(|item| Repo {
            key: item.key.clone(),
            name: item.title.clone(),
            external: item.external,
        })
        .collect()
}

#[derive(Default, Clone, Serialize, Deserialize)]
struct Account {
    login: String,
    id: u64,
}

#[derive(Default, Clone)]
struct Auth {
    account: Account,
    token: Zeroizing<String>,
    remember: bool,
}

impl Auth {
    fn identify(&mut self, profile: &serde_json::Value) -> github::Result<()> {
        let login = profile["login"]
            .as_str()
            .filter(|s| import::user_valid(s))
            .ok_or(Problem::Auth)?;
        let id = profile["id"]
            .as_u64()
            .filter(|n| *n > 0)
            .ok_or(Problem::Auth)?;
        if self.account.id != 0 && self.account.id != id {
            return Err(Problem::Auth);
        }
        self.account = Account {
            login: login.into(),
            id,
        };
        Ok(())
    }
}

// Use one outstanding, cancellable operation per source. A slow repo must not
// block personal notifications, navigation or local editing.
struct Pending<T> {
    result: oneshot::Receiver<github::Result<T>>,
    _cancel: oneshot::Sender<()>,
}

impl<T: Send + 'static> Pending<T> {
    fn run(work: impl Future<Output = github::Result<T>> + Send + 'static) -> Self {
        let (tx, result) = oneshot::channel();
        let (cancel, mut stop) = oneshot::channel();
        std::thread::spawn(move || {
            let Ok(rt) = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
            else {
                return;
            };
            rt.block_on(async {
                tokio::select! {
                    biased;
                    _ = &mut stop => (),
                    reply = work => { let _ = tx.send(reply); }
                }
            });
        });
        Self {
            result,
            _cancel: cancel,
        }
    }

    fn take(pending: &mut Option<Self>) -> Option<github::Result<T>> {
        let result = match pending.as_mut()?.result.try_recv() {
            Ok(value) => value,
            Err(oneshot::error::TryRecvError::Empty) => return None,
            Err(oneshot::error::TryRecvError::Closed) => Err(Problem::Offline),
        };
        *pending = None;
        Some(result)
    }
}

#[derive(Default, PartialEq, Eq, Clone, Copy)]
enum Section {
    #[default]
    Projects,
    Updates,
    Unread,
    Mentions,
    Teams,
    Releases,
    Reviews,
    Pulls,
    Issues,
    Other,
}

impl Section {
    fn personal(self) -> bool {
        !matches!(self, Self::Projects | Self::Updates)
    }

    fn accepts(self, n: &github::Notice) -> bool {
        match self {
            Self::Unread => true,
            Self::Mentions => n.mentioned(),
            Self::Teams => n.reason == "team_mention",
            Self::Releases => n.kind == github::Kind::Release,
            Self::Reviews => n.review(),
            Self::Pulls => n.kind == github::Kind::Pull,
            Self::Issues => n.kind == github::Kind::Issue,
            Self::Other => n.kind == github::Kind::Other,
            _ => false,
        }
    }
}

#[derive(Default, PartialEq, Eq, Clone, Copy)]
enum Pane {
    #[default]
    Feed,
    Manage,
    Account,
}

#[derive(Default)]
pub(super) struct Board {
    repos: Vec<Repo>,
    pulls: BTreeMap<String, Pulls>,
    public: Option<Pending<Vec<Project>>>,
    public_time: Option<i64>,
    public_error: String,
    auth: Option<Auth>,
    draft: Auth,
    mail: Option<Mail>,
    private: Option<Pending<(Auth, Mail)>>,
    private_time: Option<i64>,
    private_error: String,
    auth_paused: bool,
    poll_after: Option<Instant>,
    next_auto: Option<Instant>,
    next_notice: Option<Instant>,
    auto: bool,
    collapsed: bool,
    section: Section,
    pane: Pane,
    page: usize,
    filter: String,
}

fn account_key(space: &str) -> String {
    format!("interests.github.connection.v1.{}", transfer::scope(space))
}

fn auto_key(space: &str) -> String {
    format!("interests.github.foreground.v1.{}", transfer::scope(space))
}

impl Board {
    pub(super) fn load(store: &Store, atlas: &Atlas) -> Self {
        let key = account_key(&atlas.current);
        let auth = store
            .get::<Account>(&key)
            .filter(|a| a.id > 0 && import::user_valid(&a.login))
            .and_then(|account| {
                Some(Auth {
                    account,
                    token: Zeroizing::new(store.secret(&key)?),
                    remember: true,
                })
            });
        let repos = targets(atlas.active());
        Self {
            section: if repos.is_empty() && auth.is_some() {
                Section::Unread
            } else {
                Section::Projects
            },
            auth,
            auto: store.get(&auto_key(&atlas.current)).unwrap_or(false),
            repos,
            ..Default::default()
        }
    }

    pub(super) fn remove_space(store: &mut Store, user: &str) -> Result<(), String> {
        let key = account_key(user);
        store.set_secret(&key, None)?;
        store.remove(&key);
        store.remove(&auto_key(user));
        Ok(())
    }

    pub(super) fn retarget(&mut self, space: &Space) {
        let current = targets(space);
        if self.repos != current {
            self.public = None;
            self.pulls.retain(|key, _| {
                current
                    .iter()
                    .any(|r| &r.key == key && self.repos.contains(r))
            });
            self.repos = current;
            if self.pane == Pane::Feed && !self.section.personal() {
                self.filter.clear();
                self.page = 0;
            }
            self.public_error.clear();
            if self.pulls.is_empty() {
                self.public_time = None;
            }
        }
    }

    fn disconnect(&mut self, store: &mut Store, user: &str) -> Result<(), String> {
        let key = account_key(user);
        store.install(|store| {
            store.set_secret(&key, None)?;
            store.remove(&key);
            Ok(())
        })?;
        self.private = None;
        self.auth = None;
        self.auth_paused = false;
        self.draft = Auth::default();
        self.mail = None;
        self.private_time = None;
        self.private_error.clear();
        self.poll_after = None;
        self.next_notice = None;
        self.open(Pane::Feed, Section::Projects);
        Ok(())
    }

    fn open(&mut self, pane: Pane, section: Section) {
        if pane != Pane::Account {
            if self.pane == Pane::Account && self.auth.is_none() {
                self.private = None;
            }
            self.draft = Auth::default();
        }
        self.collapsed = false;
        self.pane = pane;
        self.section = section;
        self.page = 0;
        self.filter.clear();
    }

    pub(super) fn back(&mut self) -> bool {
        if self.busy() {
            self.stop();
            return true;
        }
        if self.pane != Pane::Feed || self.section != Section::Projects {
            self.open(Pane::Feed, Section::Projects);
            true
        } else {
            false
        }
    }

    pub(super) fn leave(&mut self) {
        self.stop();
        if self.pane == Pane::Account {
            self.back();
        }
    }

    fn busy(&self) -> bool {
        self.public.is_some() || self.private.is_some()
    }

    fn stop(&mut self) {
        self.public = None;
        self.private = None;
    }

    fn can_poll(&self) -> bool {
        self.poll_after.is_none_or(|t| t <= Instant::now())
    }

    fn read_mail(&mut self, auth: Auth) {
        if self.private.is_none() && self.can_poll() {
            self.private_error.clear();
            self.next_notice = Some(Instant::now() + Duration::from_secs(300));
            self.private = Some(Pending::run(github::notifications(auth)));
        }
    }

    fn refresh_projects(&mut self) {
        self.next_auto = Some(Instant::now() + Duration::from_secs(3600));
        if self.public.is_none() && !self.repos.is_empty() {
            self.public_error.clear();
            self.public = Some(Pending::run(github::projects(self.repos.clone())));
        }
    }

    fn accept_mail(
        &mut self,
        store: &mut Store,
        space: &str,
        result: github::Result<(Auth, Mail)>,
    ) {
        let (auth, mail) = match result {
            Err(problem) => {
                if problem == Problem::Auth {
                    self.mail = None;
                    self.private_time = None;
                    self.auth_paused = true;
                    if self.pane == Pane::Feed && self.section.personal() {
                        self.filter.clear();
                        self.page = 0;
                    }
                }
                self.private_error = problem.message().into();
                return;
            }
            Ok(pair) => pair,
        };
        let connecting = self.auth.is_none();
        if connecting && auth.remember {
            let key = account_key(space);
            if let Err(e) = store.install(|store| {
                store.set_secret(&key, Some(&auth.token))?;
                store.put(&key, &auth.account)
            }) {
                self.private_error = format!("未能保存连接，请重试。{e}");
                return;
            }
        }
        self.auth = Some(auth);
        self.auth_paused = false;
        self.poll_after = Some(Instant::now() + Duration::from_secs(mail.interval));
        self.next_notice = Some(Instant::now() + Duration::from_secs(mail.interval.max(300)));
        self.mail = Some(mail);
        self.private_time = Some(now_ms());
        self.private_error.clear();
        if connecting {
            let section = if self.section.personal() {
                self.section
            } else {
                Section::Unread
            };
            self.open(Pane::Feed, section);
        }
    }

    fn total(&self) -> Option<(u64, bool)> {
        if self.pulls.is_empty() {
            return None;
        }
        let mut count = 0u64;
        let mut partial = self.repos.len() != self.pulls.len();
        for pulls in self.pulls.values() {
            count = count.saturating_add(pulls.count);
            partial |= pulls.partial;
        }
        Some((count, partial))
    }
}

impl Interests {
    pub(super) fn board_tick(&mut self, ctx: &egui::Context, store: &mut Store) {
        if let Some(result) = Pending::take(&mut self.board.private) {
            self.board.accept_mail(store, &self.atlas.current, result);
        }
        if let Some(result) = Pending::take(&mut self.board.public) {
            match result {
                Ok(projects) => {
                    if let Err(e) = self.apply_projects(store, projects) {
                        self.board.public_error = e;
                    }
                }
                Err(e) => self.board.public_error = e.message().into(),
            }
        }
        if self.board.busy() {
            ctx.request_repaint_after(Duration::from_millis(150));
        }
    }

    pub(super) fn toggle_subscription(
        &mut self,
        store: &mut Store,
        key: &str,
    ) -> Result<(), String> {
        let mut next = self.atlas.clone();
        let row = next.edit().rows.get_mut(key).ok_or("找不到此仓库")?;
        if row.origin != Origin::Github
            || (!row.watch && (row.missing || !import::repo_valid(&row.title)))
        {
            return Err("暂时无法订阅该仓库".into());
        }
        row.watch = !row.watch;
        self.commit(store, next, true)
    }

    fn apply_projects(&mut self, store: &mut Store, projects: Vec<Project>) -> Result<(), String> {
        let mut pulls = BTreeMap::new();
        let mut releases = BTreeMap::new();
        let mut error = None;
        for project in projects {
            if !self.board.repos.contains(&project.repo) {
                continue;
            }
            let key = project.repo.key;
            match project.pulls {
                Ok(value) => {
                    pulls.insert(key.clone(), value);
                }
                Err(e) => error = Some(e),
            }
            match project.release {
                Ok(Some(mut release)) => {
                    let previous = self
                        .atlas
                        .active()
                        .rows
                        .get(&key)
                        .and_then(|i| i.release.as_ref());
                    release.unseen = previous.is_some_and(|r| r.unseen || r.tag != release.tag);
                    releases.insert(key, release);
                }
                Ok(None) => {}
                Err(e) => error = Some(e),
            }
        }
        if let Some(e) = error {
            self.board.public_error = format!("部分项目未更新，保留上次结果。{}", e.message());
        }
        if !pulls.is_empty() {
            self.board.pulls.extend(pulls);
            self.board.public_time = Some(now_ms());
        }
        if !releases.is_empty() {
            let summary = format!(
                "已核对 {} / {} 个正式版本",
                releases.len(),
                self.board.repos.len()
            );
            self.finish(store, Event::Checked(releases, summary))?;
        }
        Ok(())
    }
}
