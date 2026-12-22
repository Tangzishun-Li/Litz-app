//! One UI-thread store. Sensitive data is never part of a sync snapshot.
//! The root key stays in Credential Manager / Keychain. There is no plaintext
//! fallback if the vault is locked, missing, or belongs to another profile.
use ring::{
    aead,
    rand::{SecureRandom, SystemRandom},
};
use serde::{de::DeserializeOwned, Deserialize, Serialize};
use serde_json::Value;
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};
use zeroize::Zeroizing;

#[cfg(test)]
#[path = "shared/tests.rs"]
mod tests;

const HEADER: &[u8; 8] = b"LITZDB01";
const MAX_STORE: usize = 128 * 1024 * 1024;
const MAX_CHANGE: usize = 48 * 1024;
const UNLOCK: &str = "无法解锁本机资料。请解锁系统凭据库并重试，原文件已保留。";
const SAVE: &str = "无法保存本机资料，请检查可用空间和目录权限。";
const BROKEN: &str = "本机资料无法验证，已停止写入。请检查文件和原系统账户。";
const SECRET: &str = "无法使用系统凭据库。请在当前用户下解锁后重试。";

pub struct Context<'a> {
    pub store: &'a mut Store,
    pub navigate: Option<String>,
    pub notice: Option<String>,
    pub query: &'a str,
}

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct Change {
    pub module: String,
    pub id: String,
    pub modified_ms: i64,
    pub deleted: bool,
    pub value: Value,
}

fn object_key(module: &str, id: &str) -> String {
    format!("{module}\0{id}")
}

fn valid(c: &Change) -> bool {
    let plain = |s: &str, n| !s.is_empty() && s.len() <= n && !s.chars().any(char::is_control);
    matches!(c.module.as_str(), "books" | "music" | "feeds" | "interests")
        && plain(&c.id, 320)
        && c.modified_ms > 0
        && c.deleted == c.value.is_null()
        && serde_json::to_vec(&serde_json::json!({
            "id": c.id,
            "modified_ms": c.modified_ms,
            "deleted": c.deleted,
            "value": c.value
        }))
        .is_ok_and(|v| v.len() <= MAX_CHANGE - 28)
}

#[derive(Clone, Default, Serialize, Deserialize)]
struct Data {
    values: BTreeMap<String, Value>,
    secrets: BTreeMap<String, String>,
    summaries: BTreeMap<String, (String, String)>,
    latest: BTreeMap<String, Change>,
    outgoing: BTreeSet<String>,
    incoming: BTreeSet<String>,
}

impl Drop for Data {
    fn drop(&mut self) {
        use zeroize::Zeroize;
        for secret in self.secrets.values_mut() {
            secret.zeroize();
        }
    }
}

struct Disk {
    _lock: File,
    id: [u8; 16],
    key: Zeroizing<[u8; 32]>,
}

pub struct Store {
    base: PathBuf,
    data: Data,
    disk: Option<Disk>,
    scratch: Option<tempfile::TempDir>,
    dirty: bool,
}

fn seal_key(key: &[u8]) -> Result<aead::LessSafeKey, String> {
    aead::UnboundKey::new(&aead::AES_256_GCM, key)
        .map(aead::LessSafeKey::new)
        .map_err(|_| UNLOCK.into())
}

fn seal(data: &Data, id: &[u8; 16], key: &[u8; 32]) -> Result<Vec<u8>, String> {
    let mut buf = serde_json::to_vec(data).map_err(|_| SAVE)?;
    if buf.len() > MAX_STORE {
        return Err("本机索引过大，请先整理缓存。".into());
    }
    let mut iv = [0u8; 12];
    SystemRandom::new().fill(&mut iv).map_err(|_| SAVE)?;
    let mut out = [HEADER.as_slice(), id.as_slice(), iv.as_slice()].concat();
    seal_key(key)?
        .seal_in_place_append_tag(
            aead::Nonce::assume_unique_for_key(iv),
            aead::Aad::from(out.as_slice()),
            &mut buf,
        )
        .map_err(|_| SAVE)?;
    out.extend(buf);
    Ok(out)
}

fn open_data(mut bytes: Vec<u8>, key: &[u8; 32]) -> Result<Data, String> {
    if bytes.len() < 52 || bytes.len() > MAX_STORE + 52 || !bytes.starts_with(HEADER) {
        return Err(BROKEN.into());
    }
    let (prefix, encrypted) = bytes.split_at_mut(36);
    let nonce: [u8; 12] = prefix[24..36].try_into().map_err(|_| BROKEN)?;
    let plaintext = seal_key(key)?
        .open_in_place(
            aead::Nonce::assume_unique_for_key(nonce),
            aead::Aad::from(&*prefix),
            encrypted,
        )
        .map_err(|_| BROKEN)?;
    serde_json::from_slice(plaintext).map_err(|_| BROKEN.into())
}

fn local_key(id: &[u8; 16], create: bool) -> Result<Zeroizing<[u8; 32]>, String> {
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        let _ = (id, create);
        Err(SECRET.into())
    }
    #[cfg(any(target_os = "windows", target_os = "macos"))]
    {
        let entry = keyring::Entry::new("site.litzs.desktop.preview", &hex::encode(id))
            .map_err(|_| SECRET)?;
        let mut key = Zeroizing::new([0u8; 32]);
        if create {
            SystemRandom::new().fill(key.as_mut()).map_err(|_| SECRET)?;
            entry
                .set_password(&Zeroizing::new(hex::encode(*key)))
                .map_err(|_| SECRET)?;
        }
        let stored = Zeroizing::new(entry.get_password().map_err(|_| UNLOCK)?);
        let mut readback = Zeroizing::new([0u8; 32]);
        hex::decode_to_slice(stored.as_bytes(), readback.as_mut()).map_err(|_| UNLOCK)?;
        if create && key != readback {
            return Err(UNLOCK.into());
        }
        Ok(readback)
    }
}

impl Store {
    pub fn open() -> Result<Self, String> {
        let home = directories::ProjectDirs::from("site", "litzs", "LitzDesktop")
            .ok_or(SAVE)?
            .data_local_dir()
            .to_path_buf();
        Self::load(home, local_key)
    }

    fn load(
        home: PathBuf,
        keys: impl FnOnce(&[u8; 16], bool) -> Result<Zeroizing<[u8; 32]>, String>,
    ) -> Result<Self, String> {
        fs::create_dir_all(&home).map_err(|_| SAVE)?;
        if fs::symlink_metadata(&home)
            .map_err(|_| SAVE)?
            .file_type()
            .is_symlink()
        {
            return Err(SAVE.into());
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&home, fs::Permissions::from_mode(0o700)).map_err(|_| SAVE)?;
        }
        let file = home.join("profile.lz");
        let guard = home.join("session.lock");
        for path in [&file, &guard] {
            match fs::symlink_metadata(path) {
                Ok(m) if !m.is_file() => return Err(BROKEN.into()),
                Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(SAVE.into()),
                _ => (),
            }
        }
        let lock = OpenOptions::new()
            .write(true)
            .read(true)
            .create(true)
            .truncate(false)
            .open(&guard)
            .map_err(|_| SAVE)?;
        fs2::FileExt::try_lock_exclusive(&lock)
            .map_err(|_| "本机资料正在使用中，请切换到已经打开的 Litz 窗口。")?;
        let mut id = [0u8; 16];
        let create = !file.try_exists().map_err(|_| SAVE)?;
        let mut bytes = Vec::new();
        if create {
            SystemRandom::new().fill(&mut id).map_err(|_| SAVE)?;
        } else {
            let f = File::open(&file).map_err(|_| BROKEN)?;
            let size = f.metadata().map_err(|_| BROKEN)?.len();
            if !(52..=(MAX_STORE as u64 + 52)).contains(&size) {
                return Err(BROKEN.into());
            }
            f.take(size).read_to_end(&mut bytes).map_err(|_| BROKEN)?;
            if bytes.len() != size as usize || !bytes.starts_with(HEADER) {
                return Err(BROKEN.into());
            }
            id.copy_from_slice(&bytes[8..24]);
        }
        let key = keys(&id, create)?;
        let data = if create {
            Data::default()
        } else {
            open_data(bytes, &key)?
        };
        let mut store = Self {
            base: home,
            data,
            disk: Some(Disk {
                _lock: lock,
                id,
                key,
            }),
            scratch: None,
            dirty: create,
        };
        if create {
            store.flush()?;
        }
        Ok(store)
    }

    /// Synthetic previews and tests must never open a real user profile.
    pub fn memory() -> Self {
        let tmp = tempfile::Builder::new()
            .prefix("litz-preview-")
            .tempdir()
            .expect("temporary directory");
        Self {
            base: tmp.path().to_path_buf(),
            data: Data::default(),
            disk: None,
            scratch: Some(tmp),
            dirty: false,
        }
    }

    pub fn is_preview(&self) -> bool {
        self.scratch.is_some()
    }
    pub fn dir(&self) -> &Path {
        &self.base
    }
    pub fn get<T: DeserializeOwned>(&self, key: &str) -> Option<T> {
        self.data
            .values
            .get(key)
            .and_then(|v| T::deserialize(v).ok())
    }
    pub fn put<T: Serialize>(&mut self, key: &str, value: &T) -> Result<(), String> {
        if key.is_empty() || key.len() > 1024 {
            return Err(SAVE.into());
        }
        let v = serde_json::to_value(value).map_err(|_| SAVE)?;
        if self.data.values.get(key) != Some(&v) {
            self.data.values.insert(key.to_owned(), v);
            self.dirty = true;
        }
        Ok(())
    }
    pub fn remove(&mut self, key: &str) {
        self.dirty |= self.data.values.remove(key).is_some();
    }
    pub fn secret(&self, key: &str) -> Option<String> {
        self.data.secrets.get(key).cloned()
    }
    pub fn set_secret(&mut self, key: &str, value: Option<&str>) -> Result<(), String> {
        if key.is_empty() || key.len() > 1024 || value.is_some_and(|v| v.len() > 1_048_576) {
            return Err("凭据格式或长度不适用。".into());
        }
        if self.data.secrets.get(key).map(String::as_str) == value {
            return Ok(());
        }
        match value {
            Some(v) => {
                self.data.secrets.insert(key.to_string(), v.to_string());
            }
            None => {
                self.data.secrets.remove(key);
            }
        }
        self.dirty = true;
        Ok(())
    }
    pub fn summary(&mut self, module: &str, title: &str, subtitle: &str) {
        let new = (title.to_owned(), subtitle.to_owned());
        if self.data.summaries.get(module) != Some(&new) {
            self.data.summaries.insert(module.to_owned(), new);
            self.dirty = true;
        }
    }
    pub fn get_summary(&self, module: &str) -> Option<(String, String)> {
        self.data.summaries.get(module).cloned()
    }
    pub fn enabled(&self, module: &str) -> bool {
        !self
            .get::<Vec<String>>("shell.disabled.v1")
            .unwrap_or_else(|| vec!["ledger".into()])
            .iter()
            .any(|s| s == module)
    }
    pub fn dirty(&self) -> bool {
        self.dirty
    }
    pub fn trial(&self, stage: impl FnOnce(&mut Self) -> Result<(), String>) -> Result<(), String> {
        let mut scratch = Self {
            base: self.base.clone(),
            data: self.data.clone(),
            disk: None,
            scratch: None,
            dirty: false,
        };
        stage(&mut scratch)
    }
    /// Install related connection records together. Callers only stage
    /// in-memory changes; no network requests or intermediate flushes.
    pub fn install(
        &mut self,
        stage: impl FnOnce(&mut Self) -> Result<(), String>,
    ) -> Result<(), String> {
        let previous = self.data.clone();
        let dirty = self.dirty;
        if let Err(err) = stage(self).and_then(|_| self.flush()) {
            self.data = previous;
            self.dirty = dirty;
            return Err(err);
        }
        Ok(())
    }
    pub fn flush(&mut self) -> Result<(), String> {
        if !self.dirty {
            return Ok(());
        }
        if let Some(ref d) = self.disk {
            let bytes = seal(&self.data, &d.id, &d.key)?;
            let mut tmp = tempfile::NamedTempFile::new_in(&self.base).map_err(|_| SAVE)?;
            tmp.write_all(&bytes).map_err(|_| SAVE)?;
            tmp.as_file().sync_all().map_err(|_| SAVE)?;
            tmp.persist(self.base.join("profile.lz"))
                .map_err(|_| SAVE)?;
            #[cfg(unix)]
            File::open(&self.base)
                .and_then(|dir| dir.sync_all())
                .map_err(|_| SAVE)?;
        }
        self.dirty = false;
        Ok(())
    }
    pub fn publish(&mut self, module: &str, id: &str, value: Option<Value>) -> Result<(), String> {
        let k = object_key(module, id);
        let mut c = Change {
            module: module.to_owned(),
            id: id.to_owned(),
            modified_ms: now_ms(),
            deleted: value.is_none(),
            value: value.unwrap_or(Value::Null),
        };
        if !valid(&c) {
            return Err("同步项目的标识、内容或大小不符合要求。".into());
        }
        if let Some(prev) = self.data.latest.get(&k) {
            if prev.value == c.value && prev.deleted == c.deleted {
                return Ok(());
            }
            c.modified_ms = c.modified_ms.max(prev.modified_ms.saturating_add(1));
            if c.modified_ms <= prev.modified_ms || !valid(&c) {
                return Err("同步记录的时间或大小超出限制，已保留本机修改。".into());
            }
        }
        self.data.latest.insert(k.clone(), c);
        self.data.incoming.remove(&k);
        self.data.outgoing.insert(k);
        self.dirty = true;
        Ok(())
    }
    pub fn pending(&self) -> Vec<Change> {
        self.data
            .outgoing
            .iter()
            .filter_map(|k| self.data.latest.get(k).cloned())
            .collect()
    }
    pub fn snapshot(&self, module: &str) -> Vec<Change> {
        self.data
            .latest
            .values()
            .filter(|c| c.module == module)
            .cloned()
            .collect()
    }
    // Forget projections after a module loses access. Publishing None would
    // instead request a deletion on every other device. A fresh pairing also
    // enumerates acknowledged snapshots, so clearing the outbox alone is unsafe.
    pub(crate) fn forget_snapshots(&mut self, module: &str, matches: impl Fn(&Change) -> bool) {
        let data = &mut self.data;
        let previous = data.latest.len();
        data.latest.retain(|key, change| {
            if change.module != module || !matches(change) {
                return true;
            }
            data.outgoing.remove(key);
            data.incoming.remove(key);
            false
        });
        self.dirty |= data.latest.len() != previous;
    }
    pub fn ack(&mut self, change: &Change) {
        let k = object_key(&change.module, &change.id);
        if self.data.latest.get(&k) == Some(change) {
            self.dirty |= self.data.outgoing.remove(&k);
        }
    }
    pub fn receive(&mut self, change: Change) -> bool {
        if !valid(&change) {
            return false;
        }
        let k = object_key(&change.module, &change.id);
        if let Some(local) = self.data.latest.get(&k) {
            if local == &change {
                return true;
            }
            if self.data.outgoing.contains(&k) || change.modified_ms <= local.modified_ms {
                return false;
            }
        }
        self.accept_remote(change)
    }
    pub fn accept_remote(&mut self, change: Change) -> bool {
        if !valid(&change) {
            return false;
        }
        let k = object_key(&change.module, &change.id);
        self.data.latest.insert(k.clone(), change);
        self.data.outgoing.remove(&k);
        self.data.incoming.insert(k);
        self.dirty = true;
        true
    }
    pub fn take_incoming(&mut self, module: &str) -> Vec<Change> {
        if !self.enabled(module) {
            return vec![];
        }
        let keys: Vec<_> = self
            .data
            .incoming
            .iter()
            .filter(|k| self.data.latest.get(*k).is_some_and(|c| c.module == module))
            .cloned()
            .collect();
        self.dirty |= !keys.is_empty();
        keys.into_iter()
            .filter_map(|k| {
                self.data.incoming.remove(&k);
                self.data.latest.get(&k).cloned()
            })
            .collect()
    }
}
