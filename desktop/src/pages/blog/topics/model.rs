use super::input;
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::HashSet;
use url::Url;
use uuid::Uuid;

const INVALID: &str = "站点返回的选题格式不兼容，请核对工作室版本。";

#[derive(Clone, Copy, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub(super) enum Source {
    Stars,
    Manual,
    Radar,
}

impl Source {
    pub(super) fn label(self) -> &'static str {
        match self {
            Self::Stars => "GitHub 收藏",
            Self::Manual => "手动添加",
            Self::Radar => "项目雷达",
        }
    }
}

#[derive(Clone, Copy, Default, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub(super) enum Stage {
    #[default]
    Interested,
    Later,
    Tried,
    Writing,
    Archived,
}

impl Stage {
    pub(super) const ALL: [Self; 5] = [
        Self::Interested,
        Self::Later,
        Self::Tried,
        Self::Writing,
        Self::Archived,
    ];

    pub(super) fn label(self) -> &'static str {
        match self {
            Self::Interested => "感兴趣",
            Self::Later => "稍后看",
            Self::Tried => "已试用",
            Self::Writing => "写作中",
            Self::Archived => "已归档",
        }
    }
}

// Only this type may produce JSON fields for a write. Read-only metadata,
// published references, site drafts and local gallery data never go on the wire.
#[derive(Clone, Default, Deserialize, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub(super) struct Fields {
    pub stage: Stage,
    pub tried: bool,
    pub selected: bool,
    #[serde(deserialize_with = "Option::<u8>::deserialize")]
    pub score: Option<u8>,
    pub tag: String,
    pub summary: String,
    pub note: String,
    pub reference_url: String,
    pub image_url: String,
}

fn safe_link(raw: &str) -> bool {
    if raw.is_empty() {
        return true;
    }
    let Some((scheme, rest)) = raw.split_once("://") else {
        return false;
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or_default();
    scheme.eq_ignore_ascii_case("https")
        && !authority.is_empty()
        && !authority.contains('@')
        && raw.chars().count() <= 500
        && !raw
            .chars()
            .any(|c| c == '\\' || c.is_control() || c.is_whitespace())
        && Url::parse(raw)
            .is_ok_and(|u| u.has_host() && u.username().is_empty() && u.password().is_none())
}

impl Fields {
    pub(super) fn normalized(&self) -> Self {
        let mut fields = self.clone();
        for value in [
            &mut fields.tag,
            &mut fields.summary,
            &mut fields.note,
            &mut fields.reference_url,
            &mut fields.image_url,
        ] {
            *value = value.trim().to_owned();
        }
        fields.apply_stage();
        fields
    }

    pub(super) fn apply_stage(&mut self) {
        match self.stage {
            Stage::Tried => self.tried = true,
            Stage::Archived => self.selected = false,
            _ => {}
        }
    }

    pub(super) fn validate(&self) -> Result<(), &'static str> {
        if self.stage == Stage::Archived && self.selected {
            return Err("归档后将移出下期。");
        }
        if self.stage == Stage::Tried && !self.tried {
            return Err("已试用阶段需同时标记试用。");
        }
        if self.score.is_some_and(|n| !(1..=10).contains(&n)) {
            return Err("评分应为 1 到 10 分，也可不评分。");
        }
        if self.tag.chars().count() > 30
            || self
                .tag
                .chars()
                .any(|c| !c.is_alphanumeric() && !".-_+".contains(c))
        {
            return Err("标签请填一个关键词，最多 30 字，可含字母、数字、汉字和 .-_+。");
        }
        if self.summary.chars().count() > 600 || self.note.chars().count() > 2_000 {
            return Err("推荐语最多 600 字，私密笔记最多 2,000 字。");
        }
        if !safe_link(&self.reference_url) || !safe_link(&self.image_url) {
            return Err("参考链接和配图请用不带账号或密码的 HTTPS 地址，每个最多 500 字。");
        }
        Ok(())
    }
}

#[derive(Clone, Deserialize)]
pub(super) struct Publication {
    pub title: String,
    pub path: String,
}

#[derive(Clone, Deserialize)]
pub(super) struct Draft {
    #[serde(rename = "id")]
    _id: String,
    pub title: String,
}

#[derive(Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(in crate::pages::blog) struct Topic {
    pub id: Uuid,
    pub version: u64,
    pub repo: String,
    url: String,
    pub(super) source: Source,
    #[serde(rename = "createdAt")]
    _created_at: DateTime<Utc>,
    pub updated_at: DateTime<Utc>,
    #[serde(flatten)]
    pub(super) fields: Fields,
    pub(super) published_in: Vec<Publication>,
    pub(super) drafts: Vec<Draft>,
}

impl Topic {
    fn validate(&self) -> Result<(), &'static str> {
        if self.version == 0
            || input::repo(&self.repo) != Some(&self.repo)
            || self.url != format!("https://github.com/{}", self.repo)
            || self.fields.validate().is_err()
        {
            return Err(INVALID);
        }
        Ok(())
    }

    pub(in crate::pages::blog) fn list(data: Value) -> Result<Vec<Self>, &'static str> {
        #[derive(Deserialize)]
        struct Catalog {
            schema: u32,
            items: Vec<Topic>,
        }
        let catalog: Catalog = serde_json::from_value(data).map_err(|_| INVALID)?;
        if catalog.schema != 1 {
            return Err(INVALID);
        }
        let mut ids = HashSet::new();
        let mut repos = HashSet::new();
        for row in &catalog.items {
            row.validate()?;
            if !ids.insert(row.id) || !repos.insert(row.repo.to_ascii_lowercase()) {
                return Err(INVALID);
            }
        }
        Ok(catalog.items)
    }
}

pub(in crate::pages::blog) struct Submission {
    repo: String,
    base: Option<(Uuid, u64)>,
    source: Source,
    expected: Fields,
    pub(in crate::pages::blog) body: Value,
}

impl Submission {
    pub(in crate::pages::blog) fn target(&self) -> Option<Uuid> {
        self.base.map(|(id, _)| id)
    }

    pub(in crate::pages::blog) fn accepted(&self, data: Value) -> Result<Topic, &'static str> {
        let row: Topic = serde_json::from_value(data).map_err(|_| INVALID)?;
        row.validate()?;
        if !self.repo.eq_ignore_ascii_case(&row.repo)
            || row.source != self.source
            || row.fields != self.expected
            || self
                .base
                .is_some_and(|(id, v)| row.id != id || row.version <= v)
        {
            return Err("站点回执与本次选题修改不符。已保留编辑，请先刷新核对。");
        }
        Ok(row)
    }
}

pub(super) struct Edit {
    pub key: Uuid,
    pub repo: String,
    pub source: Source,
    pub original: Option<Topic>,
    pub fields: Fields,
    pub compare: Option<Topic>,
    pub must_refresh: bool,
    pub discard: bool,
    pub confirm: bool,
}

impl Edit {
    pub(super) fn new(repo: String, source: Source, existing: Option<Topic>) -> Self {
        Self {
            key: Uuid::new_v4(),
            source: existing.as_ref().map_or(source, |v| v.source),
            repo,
            fields: existing
                .as_ref()
                .map(|v| v.fields.clone())
                .unwrap_or_default(),
            original: existing,
            compare: None,
            must_refresh: false,
            discard: false,
            confirm: false,
        }
    }

    pub(super) fn dirty(&self) -> bool {
        self.original.as_ref().map_or_else(
            || self.fields != Fields::default(),
            |row| row.fields != self.fields,
        )
    }

    fn changes(&self, fields: &Fields) -> Value {
        let mut patch = json!(fields);
        let base = self
            .original
            .as_ref()
            .map(|row| json!(row.fields))
            .unwrap_or_else(|| json!(Fields::default()));
        if let Some(obj) = patch.as_object_mut() {
            obj.retain(|key, value| *value != base[key]);
        }
        patch
    }

    pub(super) fn submission(&self) -> Result<Submission, &'static str> {
        if self.must_refresh || self.compare.is_some() {
            return Err("请先刷新选题并对照站点版本。");
        }
        if input::repo(&self.repo) != Some(&self.repo) {
            return Err("仓库名不正确。");
        }
        let expected = self.fields.normalized();
        expected.validate()?;
        let mut body = self.changes(&expected);
        let base = if let Some(row) = &self.original {
            if row.fields == expected || !self.repo.eq_ignore_ascii_case(&row.repo) {
                return Err("请核对仓库和修改内容。");
            }
            body["version"] = json!(row.version);
            Some((row.id, row.version))
        } else {
            body["repo"] = json!(self.repo);
            body["source"] = json!(self.source);
            None
        };
        Ok(Submission {
            repo: self.repo.clone(),
            base,
            source: self.source,
            expected,
            body,
        })
    }

    pub(super) fn refreshed(&mut self, latest: Option<&Topic>) {
        self.confirm = false;
        self.compare = None;
        self.must_refresh = false;
        match (&self.original, latest) {
            (None, None) => {}
            (Some(old), Some(new)) if old.id == new.id && old.version == new.version => {}
            (Some(old), Some(new)) if old.id == new.id && old.version < new.version => {
                self.compare = Some(new.clone());
            }
            (None, Some(new)) => self.compare = Some(new.clone()),
            // Missing, replaced or rolled-back records require explicit resolution.
            _ => self.must_refresh = true,
        }
    }

    /// Explicit user choice only. A refresh alone never advances the edit's
    /// version. Apply only locally changed fields and still require a new save.
    pub(super) fn resolve(&mut self, keep_edits: bool) -> Result<(), &'static str> {
        let row = self.compare.as_ref().ok_or(INVALID)?;
        let mut fields = json!(row.fields);
        if keep_edits {
            if let Value::Object(changes) = self.changes(&self.fields) {
                for (key, value) in changes {
                    fields[key] = value;
                }
            }
        }
        let mut next = Self::new(row.repo.clone(), row.source, Some(row.clone()));
        next.fields = serde_json::from_value(fields).map_err(|_| INVALID)?;
        next.fields.apply_stage();
        *self = next;
        Ok(())
    }
}
