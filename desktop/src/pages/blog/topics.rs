//! The gallery passes one chosen repository. Only Studio owns the topic
//! list, editor and requests. Nothing here is part of the local sync store.
mod input;
mod model;
mod view;

#[cfg(test)]
pub(super) mod tests;

use super::{Blog, Job};
use model::{Edit, Recovery, Source};
pub(super) use model::{Submission, Topic};
use uuid::Uuid;

pub(crate) enum TopicEntry {
    Board,
    Star(String),
}

#[derive(Clone, Copy, Default, PartialEq, Eq, Hash)]
enum Tab {
    #[default]
    All,
    Next,
    Published,
    Archived,
    Add,
    Radar,
}

#[derive(Default)]
pub(super) struct Workbench {
    pub open: bool,
    scope: Uuid,
    rows: Option<Vec<Topic>>,
    tab: Tab,
    query: String,
    page: usize,
    manual: String,
    radar: String,
    candidates: Vec<String>,
    edit: Option<Edit>,
    recovery: Option<Recovery>,
}

enum Action {
    None,
    Back,
    Login,
    Refresh,
    Save,
}

impl Workbench {
    pub(super) fn unsaved(&self) -> bool {
        self.recovery.is_some() || self.edit.as_ref().is_some_and(Edit::dirty)
    }

    pub(super) fn recovery_site(&self) -> Option<&str> {
        self.recovery.as_ref().map(|hold| hold.site.as_str())
    }

    pub(super) fn restrict(&mut self, site: &str) {
        let recovery = self
            .recovery
            .take()
            .filter(|hold| hold.site == site)
            .or_else(|| self.edit.as_ref().and_then(|edit| edit.isolate(site)));
        *self = Self {
            open: self.open,
            recovery,
            scope: Uuid::new_v4(),
            ..Default::default()
        };
    }

    pub(super) fn check_site(&mut self, site: &str) {
        if self.recovery_site().is_some_and(|origin| origin != site) {
            *self = Self {
                open: self.open,
                scope: Uuid::new_v4(),
                ..Default::default()
            };
        }
    }

    fn restore(&mut self, site: &str) -> Result<(), String> {
        let held = self.recovery.as_ref().ok_or("没有暂存输入。")?;
        let rows = self.rows.as_ref().ok_or("请先取得选题权限并刷新。")?;
        self.edit = Some(held.restore(site, rows)?);
        self.recovery = None;
        Ok(())
    }

    pub(super) fn back(&mut self) {
        if let Some(edit) = self.edit.as_mut() {
            if edit.confirm {
                edit.confirm = false;
            } else if edit.dirty() {
                edit.discard = !edit.discard;
            } else {
                self.edit = None;
            }
        } else if let Some(hold) = self.recovery.as_mut() {
            if hold.discard {
                hold.discard = false;
            } else {
                self.open = false;
                self.rows = None;
            }
        } else if self.tab != Tab::All {
            self.tab = Tab::All;
            self.page = 0;
        } else {
            *self = Self::default();
        }
    }

    fn pick(&mut self, repo: String, source: Source) -> Result<(), String> {
        if self.unsaved() {
            return Err("请先保存或放弃当前选题修改，再选择另一个仓库。".into());
        }
        if input::repo(&repo) != Some(repo.as_str()) {
            return Err("请填写 owner/name 或 GitHub 仓库的 HTTPS 地址。".into());
        }
        let existing = self
            .rows
            .as_ref()
            .and_then(|rows| rows.iter().find(|r| r.repo.eq_ignore_ascii_case(&repo)));
        self.edit = Some(Edit::new(repo, source, existing.cloned()));
        Ok(())
    }

    pub(super) fn loaded(&mut self, rows: Vec<Topic>) {
        if let Some(edit) = &mut self.edit {
            let latest = rows
                .iter()
                .find(|r| r.repo.eq_ignore_ascii_case(&edit.repo));
            if let Some(row) = latest.filter(|_| edit.original.is_none() && !edit.dirty()) {
                *edit = Edit::new(row.repo.clone(), row.source, Some(row.clone()));
            } else {
                edit.refreshed(latest);
            }
        }
        self.rows = Some(rows);
    }

    pub(super) fn interrupted(&mut self) {
        if let Some(edit) = &mut self.edit {
            edit.must_refresh = true;
            edit.confirm = false;
        }
    }

    pub(super) fn saved(&mut self, row: Topic) {
        if let Some(rows) = &mut self.rows {
            rows.retain(|r| r.id != row.id && !r.repo.eq_ignore_ascii_case(&row.repo));
            rows.insert(0, row);
        }
        self.edit = None;
        if self.tab == Tab::Add {
            self.manual.clear();
            self.tab = Tab::All;
        }
        self.page = 0;
    }
}

impl Blog {
    pub(crate) fn open_topics(&mut self, entry: TopicEntry) -> Result<(), String> {
        if self.blocked || self.login || self.pending.is_some() {
            return Err("请先完成当前博客工作室操作，再打开选题。".into());
        }
        if !self.topics.open {
            self.topics.open = true;
            self.topics.scope = Uuid::new_v4();
        }
        if let TopicEntry::Star(repo) = entry {
            if self.topics.recovery.is_none() {
                self.topics.pick(repo, Source::Stars)?;
            }
        }
        self.message.clear();
        if self.topics.rows.is_none() {
            if let Some(session) = self.session.clone() {
                self.begin(Job::Topics(session))?;
            }
        }
        Ok(())
    }

    pub(super) fn topics_ui(&mut self, ui: &mut egui::Ui) -> Result<(), String> {
        let site = self.session.as_ref().map(|session| session.site.as_str());
        let (action, changed) = self.topics.ui(ui, site, self.preview)?;
        if changed {
            self.message.clear();
        }
        match action {
            Action::None => {}
            Action::Back => {
                self.back();
            }
            Action::Login if !self.preview && self.session.is_none() => {
                self.message.clear();
                self.login = true;
            }
            Action::Login => return Err("当前无法登录工作室。".into()),
            Action::Refresh => {
                let session = self.session.clone().ok_or("请先登录工作室")?;
                self.begin(Job::Topics(session))?;
            }
            Action::Save => {
                let session = self.session.clone().ok_or("请先登录工作室")?;
                let edit = self.topics.edit.as_ref().ok_or("请重新打开选题")?;
                if !edit.confirm || self.topics.rows.is_none() || self.topics.recovery.is_some() {
                    return Err("请先刷新列表，核对站点后再保存。".into());
                }
                self.begin(Job::SaveTopic(session, edit.submission()?))?;
            }
        }
        Ok(())
    }
}
