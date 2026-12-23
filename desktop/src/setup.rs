//! User-selected encrypted provisioning file. Device-specific grants only.
//! Opening the file never contacts a server. All four connections commit together.
use crate::{
    pages::{devices, feeds, music, sync},
    shared::{now_ms, Store},
};
use ring::{aead, pbkdf2};
use serde::Deserialize;
use std::{io::Read, num::NonZeroU32, path::Path};
use zeroize::{Zeroize, Zeroizing};

const BAD: &str = "无法打开，请核对导入码和连接文件";
const MAGIC: &[u8; 8] = b"LITZSET1";
const LIMIT: u64 = 32768;

#[derive(Deserialize)]
#[cfg_attr(test, derive(serde::Serialize))]
#[serde(deny_unknown_fields)]
pub(crate) struct Bundle {
    platform: String,
    expires: i64,
    monitor: Monitor,
    music: Music,
    rss: Rss,
    session: Session,
}
#[derive(Deserialize)]
#[cfg_attr(test, derive(serde::Serialize))]
#[serde(deny_unknown_fields)]
struct Monitor {
    origin: String,
    token: String,
}
#[derive(Deserialize)]
#[cfg_attr(test, derive(serde::Serialize))]
#[serde(deny_unknown_fields)]
struct Music {
    address: String,
    user: String,
    password: String,
    gate: String,
}
#[derive(Deserialize)]
#[cfg_attr(test, derive(serde::Serialize))]
#[serde(deny_unknown_fields)]
struct Rss {
    endpoint: String,
    user: String,
    auth: String,
}
#[derive(Deserialize, serde::Serialize)]
#[serde(deny_unknown_fields)]
struct Session {
    root: String,
    token: String,
    secret: String,
    owner: bool,
    device: String,
    vault: String,
}
impl Drop for Bundle {
    fn drop(&mut self) {
        self.monitor.token.zeroize();
        self.music.password.zeroize();
        self.music.gate.zeroize();
        self.rss.auth.zeroize();
        self.session.token.zeroize();
        self.session.secret.zeroize();
    }
}
fn key(code: &str, salt: &[u8]) -> Result<aead::LessSafeKey, String> {
    let code = Zeroizing::new(
        code.chars()
            .filter(|c| !matches!(c, ' ' | '-'))
            .collect::<String>()
            .to_ascii_uppercase(),
    );
    if code.len() != 24
        || !code
            .bytes()
            .all(|b| b.is_ascii_uppercase() || matches!(b, b'2'..=b'7'))
    {
        return Err(BAD.into());
    }
    let mut bytes = Zeroizing::new([0u8; 32]);
    pbkdf2::derive(
        pbkdf2::PBKDF2_HMAC_SHA256,
        NonZeroU32::new(210_000).unwrap(),
        salt,
        code.as_bytes(),
        bytes.as_mut(),
    );
    Ok(aead::LessSafeKey::new(
        aead::UnboundKey::new(&aead::AES_256_GCM, bytes.as_ref()).map_err(|_| BAD)?,
    ))
}
impl Bundle {
    pub(crate) fn open(path: &Path, code: &str) -> Result<Self, String> {
        let meta = path.symlink_metadata().map_err(|_| BAD)?;
        if !meta.is_file() || meta.len() > LIMIT {
            return Err(BAD.into());
        }
        let mut buf = Zeroizing::new(Vec::new());
        std::fs::File::open(path)
            .map_err(|_| BAD)?
            .take(LIMIT + 1)
            .read_to_end(&mut buf)
            .map_err(|_| BAD)?;
        Self::decode(&mut buf, code)
    }
    fn decode(bytes: &mut [u8], code: &str) -> Result<Self, String> {
        if bytes.len() < 53 || bytes.len() as u64 > LIMIT || !bytes.starts_with(MAGIC) {
            return Err(BAD.into());
        }
        let (header, cipher) = bytes.split_at_mut(36);
        let nonce = aead::Nonce::try_assume_unique_for_key(&header[24..]).map_err(|_| BAD)?;
        let raw = key(code, &header[8..24])?
            .open_in_place(nonce, aead::Aad::from(&*header), cipher)
            .map_err(|_| BAD)?;
        let out: Self = serde_json::from_slice(raw).map_err(|_| BAD)?;
        out.check()?;
        Ok(out)
    }
    fn check(&self) -> Result<(), String> {
        if self.platform != std::env::consts::OS {
            return Err("请选择发给当前系统的连接文件".into());
        }
        if self.expires <= now_ms() / 1000 {
            return Err("导入期限已过，请重新生成连接文件".into());
        }
        if self.session.owner {
            return Err("不能导入其他设备的管理授权".into());
        }
        for (_, site) in self.sites() {
            let parsed = url::Url::parse(site).map_err(|_| BAD)?;
            if !site.starts_with("https://")
                || parsed.host_str().is_none()
                || parsed.password().is_some()
                || !parsed.username().is_empty()
                || parsed.query().is_some()
                || parsed.fragment().is_some()
                || site.contains(['@', '\\'])
                || site.chars().any(char::is_control)
            {
                return Err(BAD.into());
            }
        }
        Ok(())
    }
    pub(crate) fn sites(&self) -> [(&'static str, &str); 4] {
        [
            ("设备监控", &self.monitor.origin),
            ("RSS 阅读", &self.rss.endpoint),
            ("飞牛音乐", &self.music.address),
            ("跨设备同步", &self.session.root),
        ]
    }
    pub(crate) fn install(&self, store: &mut Store, running: bool) -> Result<(), String> {
        self.check()?;
        if ["music", "devices", "feeds", "sync"]
            .iter()
            .any(|p| !store.enabled(p))
        {
            return Err("请先启用设备、音乐、RSS 和同步模块".into());
        }
        store.install(|st| {
            devices::provision(st, &self.monitor.origin, &self.monitor.token)?;
            music::provision(
                st,
                &self.music.address,
                &self.music.user,
                &self.music.password,
                &self.music.gate,
            )?;
            feeds::provision(st, &self.rss.endpoint, &self.rss.user, &self.rss.auth)?;
            let raw = Zeroizing::new(serde_json::to_string(&self.session).map_err(|_| BAD)?);
            sync::provision(st, &raw, running)
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD as B64, Engine};
    const CODE: &str = "ABCD-EFGH-IJKL-MNOP-QRST-UVWX";
    fn bundle() -> Bundle {
        Bundle {
            platform: std::env::consts::OS.into(),
            expires: now_ms() / 1000 + 3600,
            monitor: Monitor {
                origin: "https://example.org".into(),
                token: "a".repeat(43),
            },
            music: Music {
                address: "https://example.org/media".into(),
                user: "listener".into(),
                password: "sample".into(),
                gate: "x".repeat(48),
            },
            rss: Rss {
                endpoint: "https://example.org/api/greader.php".into(),
                user: "test".into(),
                auth: "session".into(),
            },
            session: Session {
                root: "https://example.org/litz-sync/v1/".into(),
                token: B64.encode([0; 32]),
                device: "a".repeat(16),
                vault: "1".repeat(32),
                secret: B64.encode([1; 64]),
                owner: false,
            },
        }
    }
    #[test]
    fn sealed_and_bounded() {
        let mut header = MAGIC.to_vec();
        header.extend([1; 16]);
        header.extend([2; 12]);
        let mut body = serde_json::to_vec(&bundle()).unwrap();
        key(CODE, &[1; 16])
            .unwrap()
            .seal_in_place_append_tag(
                aead::Nonce::assume_unique_for_key([2; 12]),
                aead::Aad::from(&header),
                &mut body,
            )
            .unwrap();
        header.extend(body);
        assert!(Bundle::decode(&mut header.clone(), CODE).is_ok());
        assert!(Bundle::decode(&mut header.clone(), &"Z".repeat(24)).is_err());
        header[51] ^= 1;
        assert!(Bundle::decode(&mut header, CODE).is_err());
        assert!(Bundle::decode(&mut [0; 3], CODE).is_err());
        assert!(Bundle::decode(&mut vec![0; LIMIT as usize + 1], CODE).is_err());
    }
    #[test]
    fn commit_once_preserving_other_modules_and_excluding_secrets_from_sync() {
        let mut st = Store::memory();
        st.put("interests.sync.scope.v1", &"e".repeat(64)).unwrap();
        st.put("books.keep", &77).unwrap();
        let data = bundle();
        data.install(&mut st, true).unwrap();
        assert_eq!(st.get::<u8>("books.keep"), Some(77));
        let s = st.get::<serde_json::Value>("sync.settings.v1").unwrap();
        assert_eq!(s["grants"].as_object().unwrap().len(), 9);
        assert!(st.pending().is_empty());
        assert!(data.install(&mut st, true).is_err());
    }
    #[test]
    fn wrong_target_bad_scope_and_existing_connection_fail_closed() {
        let mut st = Store::memory();
        let mut owner = bundle();
        owner.session.owner = true;
        assert!(owner.check().is_err());
        assert!(st.trial(|draft| bundle().install(draft, true)).is_ok());
        assert!(st.secret("devices.read.v1").is_none());
        let mut data = bundle();
        data.session.vault = "invalid".into();
        assert!(data.install(&mut st, true).is_err());
        assert!(st.secret("devices.read.v1").is_none() && st.secret("music.nas.v1").is_none());
        assert!(st.get::<serde_json::Value>("feeds.accounts.v1").is_none());
        let mut data = bundle();
        data.expires = 1;
        assert!(data.check().is_err());
        data = bundle();
        data.platform = "other".into();
        assert!(data.check().is_err());
        data = bundle();
        data.music.address = "http://example.org".into();
        assert!(data.check().is_err());
        st.put("shell.disabled.v1", &["devices"]).unwrap();
        assert!(bundle().install(&mut st, true).is_err());
        st.remove("shell.disabled.v1");
        st.set_secret("music.nas.v1", Some("old")).unwrap();
        assert!(bundle().install(&mut st, true).is_err());
        assert_eq!(st.secret("music.nas.v1").as_deref(), Some("old"));
        assert!(st.secret("devices.read.v1").is_none());
    }
}
