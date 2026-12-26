//! One trust root: the public project's GitHub Releases API. Never use a URL from the index.
use reqwest::blocking::Client;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    fs::File,
    io::{Read, Seek},
    path::Path,
    sync::OnceLock,
    time::{Duration, Instant},
};

const REPO: &str = "Tangzishun-Li/Litz-app";
const INDEX: &str = "Litz-release.json";
const LIMIT: u64 = 32 << 10;
const INVALID: &str = "发布清单与 GitHub 附件不一致或格式不受支持，已停止更新。";
const CONFLICT: &str = "同一平台和桌面版本的安装包摘要或长度不一致，已停止更新。";
const OFFLINE: &str = "无法读取 GitHub 发行记录，请检查网络或稍后重试。";
const NO_INDEX: &str = "还没有适用的发布清单。可以继续使用当前版本。";
const NO_TARGET: &str = "没有适用于此平台和架构的桌面包。";
const NO_STABLE: &str = "桌面端尚未发布正式包。可手动选择预览通道后重新检查。";
const CORRUPT: &str = "文件长度、摘要或架构不符，请勿打开。请重新下载完整的 ZIP。";
const UNREADABLE: &str = "无法读取所选 ZIP，请检查文件和读取权限。";
type Result<T> = std::result::Result<T, &'static str>;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Target {
    Windows,
    Mac,
}

impl Target {
    fn platform(self) -> &'static str {
        match self {
            Self::Windows => "windows",
            Self::Mac => "macos",
        }
    }

    pub(super) fn label(self) -> &'static str {
        match self {
            Self::Windows => "Windows x64",
            Self::Mac => "macOS 14+ · Apple 芯片 arm64",
        }
    }

    fn detect(os: &str, arch: &str, major: Option<u32>) -> Result<Self> {
        match (os, arch, major) {
            ("windows", "x86_64", _) => Ok(Self::Windows),
            ("macos", "aarch64", Some(14..)) => Ok(Self::Mac),
            ("macos", "aarch64", None) => Err("无法确认系统版本，需要 macOS 14 或更高版本。"),
            ("macos", "aarch64", _) => Err("系统版本过低，需要 macOS 14 或更高版本。"),
            _ => Err(NO_TARGET),
        }
    }

    pub(super) fn local() -> Result<Self> {
        static LOCAL: OnceLock<Result<Target>> = OnceLock::new();
        *LOCAL.get_or_init(|| {
            let version = sysinfo::System::os_version();
            let major = version.and_then(|s| s.split('.').next()?.parse().ok());
            Self::detect(std::env::consts::OS, std::env::consts::ARCH, major)
        })
    }
}

#[derive(Deserialize)]
struct Release {
    tag_name: String,
    draft: bool,
    prerelease: bool,
    assets: Vec<Asset>,
}

#[derive(Deserialize)]
struct Asset {
    name: String,
    state: String,
    size: u64,
    digest: Option<String>,
    browser_download_url: String,
}

// Fields are in canonical key order, shared with update_cache.index_bytes.
#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Manifest {
    optional_services: Vec<String>,
    packages: Vec<Package>,
    repository: String,
    required_services: Vec<String>,
    schema: u32,
    tag: String,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Package {
    arch: String,
    channel: String,
    min_os: u32,
    name: String,
    platform: String,
    sha256: String,
    size: u64,
    version: String,
    version_code: u32,
}

#[derive(Clone, Debug)]
pub(super) struct Offer {
    pub version: String,
    pub url: String,
    pub name: String,
    pub size: u64,
    pub sha256: String,
    target: Target,
}

type Base = [u32; 3];

fn number(s: &str) -> Option<u32> {
    if s.len() > 5 || s.len() > 1 && s.starts_with('0') {
        return None;
    }
    if !s.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    s.parse().ok()
}

fn base(s: &str) -> Option<Base> {
    let mut parts = s.split('.');
    let v = [
        number(parts.next()?)?,
        number(parts.next()?)?,
        number(parts.next()?)?,
    ];
    parts.next().is_none().then_some(v)
}

fn preview(s: &str) -> Option<(Base, u32)> {
    let (train, build) = s.split_once("-preview.")?;
    Some((base(train)?, number(build).filter(|n| *n > 0)?))
}

impl Release {
    fn train(&self) -> Option<Base> {
        if self.draft {
            return None;
        }
        let name = self.tag_name.strip_prefix('v')?;
        if self.prerelease {
            let (train, suffix) = name.split_once('-')?;
            match suffix {
                "music" | "reader" | "interests" | "rss" | "preview.1" => base(train),
                _ => None,
            }
        } else {
            base(name)
        }
    }

    fn asset(&self, name: &str, limit: u64) -> Result<&Asset> {
        let mut matches = self.assets.iter().filter(|a| a.name == name);
        let item = matches.next().ok_or(INVALID)?;
        let url = format!(
            "https://github.com/{REPO}/releases/download/{}/{name}",
            self.tag_name
        );
        let digest = item.digest.as_deref().ok_or(INVALID)?;
        if matches.next().is_some()
            || item.state != "uploaded"
            || item.browser_download_url != url
            || !(1..=limit).contains(&item.size)
            || !digest.starts_with("sha256:")
            || digest.len() != 71
            || !digest[7..]
                .bytes()
                .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
        {
            return Err(INVALID);
        }
        Ok(item)
    }

    fn validate(&self, raw: &[u8], target: Target) -> Result<Option<Offer>> {
        let train = self.train().ok_or(INVALID)?;
        let index = self.asset(INDEX, LIMIT)?;
        let hash = format!("sha256:{:x}", Sha256::digest(raw));
        if raw.len() as u64 != index.size || index.digest.as_ref() != Some(&hash) {
            return Err(INVALID);
        }
        let doc: Manifest = serde_json::from_slice(raw).map_err(|_| INVALID)?;
        if doc.schema != 1
            || doc.repository != REPO
            || doc.tag != self.tag_name
            || !(1..=3).contains(&doc.packages.len())
            || serde_json::to_vec(&doc).map_err(|_| INVALID)? != raw
        {
            return Err(INVALID);
        }
        if !doc.required_services.is_empty()
            || doc.optional_services != ["desktop-grants-v2", "sync-grants-v2"]
        {
            return Err("服务要求无法确认，已停止更新。原有授权不变。");
        }
        let mut seen = std::collections::HashSet::new();
        let mut result = None;
        for p in &doc.packages {
            if !seen.insert(p.platform.as_str()) {
                return Err(INVALID);
            }
            let v = &p.version;
            let android = p.platform == "android";
            let (arch, floor, name) = match p.platform.as_str() {
                "android" => ("universal", 26, format!("Litz-{v}.apk")),
                "windows" => ("x64", 0, format!("Litz-Desktop-{v}-Windows-x64.zip")),
                "macos" => ("arm64", 14, format!("Litz-Desktop-{v}-macOS-arm64.zip")),
                _ => return Err(INVALID),
            };
            if p.arch != arch || p.min_os != floor {
                return Err("清单的架构或系统要求与发布平台不匹配。");
            }
            let channel = if android && !self.prerelease {
                "stable"
            } else {
                "preview"
            };
            let valid_version = if android {
                self.tag_name == format!("v{v}") && (1..=2_100_000_000).contains(&p.version_code)
            } else {
                preview(v).is_some_and(|(b, _)| b == train) && p.version_code == 0
            };
            if !valid_version || p.name != name || p.channel != channel {
                return Err(INVALID);
            }
            let limit = if android { 300 << 20 } else { 512 << 20 };
            let asset = self.asset(&name, limit)?;
            let digest = format!("sha256:{}", p.sha256);
            if asset.size != p.size || asset.digest.as_ref() != Some(&digest) {
                return Err(INVALID);
            }
            if p.platform == target.platform() {
                result = Some(Offer {
                    version: v.clone(),
                    name,
                    size: p.size,
                    sha256: p.sha256.clone(),
                    url: asset.browser_download_url.clone(),
                    target,
                });
            }
        }
        if !seen.contains("android") {
            return Err(INVALID);
        }
        Ok(result)
    }
}

fn choose(
    releases: &[Release],
    target: Target,
    current: &str,
    previews: bool,
    mut read: impl FnMut(&Asset) -> Result<Vec<u8>>,
) -> Result<Offer> {
    let installed = preview(current)
        .or_else(|| base(current).map(|b| (b, u32::MAX)))
        .ok_or("无法识别当前版本，已停止更新。")?;
    let mut rows = Vec::new();
    let mut tags = std::collections::HashSet::new();
    for row in releases {
        if !previews && row.prerelease {
            continue;
        }
        if let Some(train) = row.train() {
            if !tags.insert(&row.tag_name) {
                return Err(INVALID);
            }
            if row.assets.iter().any(|a| a.name == INDEX) {
                rows.push((train, row));
            }
        }
    }
    if rows.is_empty() {
        return Err(NO_INDEX);
    }
    // A stable Android release may carry a desktop preview. Compare the actual desktop
    // version across all releases on the newest applicable train, including prereleases.
    rows.sort_by_key(|(train, row)| (std::cmp::Reverse(*train), row.prerelease));
    let mut best: Option<((Base, u32), Offer)> = None;
    let mut packages = std::collections::HashMap::new();
    for (train, row) in rows {
        if best.as_ref().is_some_and(|((b, _), _)| train < *b) {
            break;
        }
        if train < installed.0 {
            return Err("仅发现较早版本，已阻止降级。");
        }
        let raw = read(row.asset(INDEX, LIMIT)?)?;
        let Some(offer) = row.validate(&raw, target)? else {
            continue;
        };
        if !previews {
            return Err(NO_STABLE);
        }
        let version = preview(&offer.version).ok_or(INVALID)?;
        // Distinct Android tags may carry the same desktop build. Never break a
        // content tie by tag priority or input order, even below the best build.
        let key = (target.platform(), version);
        if let Some((size, hash)) = packages.insert(key, (offer.size, offer.sha256.clone())) {
            if size != offer.size || hash != offer.sha256 {
                return Err(CONFLICT);
            }
            continue;
        }
        if best.as_ref().is_none_or(|(v, _)| version > *v) {
            best = Some((version, offer));
        }
    }
    let (version, offer) = best.ok_or(NO_TARGET)?;
    match version.cmp(&installed) {
        std::cmp::Ordering::Greater => Ok(offer),
        std::cmp::Ordering::Equal => Err("已经是当前桌面版本。"),
        std::cmp::Ordering::Less => Err("仅发现较早版本，已阻止降级。"),
    }
}

fn cdn(url: &reqwest::Url) -> bool {
    url.scheme() == "https"
        && url.username().is_empty()
        && url.password().is_none()
        && url.port().is_none()
        && url.fragment().is_none()
        && matches!(
            url.host_str(),
            Some("release-assets.githubusercontent.com" | "objects.githubusercontent.com")
        )
}

fn get(client: &Client, url: &str, limit: u64, asset: bool) -> Result<Vec<u8>> {
    let mut response = client.get(url).send().map_err(|_| OFFLINE)?;
    for _ in 0..3 {
        if !asset || !response.status().is_redirection() {
            break;
        }
        let next = response
            .headers()
            .get(reqwest::header::LOCATION)
            .and_then(|h| h.to_str().ok())
            .and_then(|s| reqwest::Url::parse(s).ok())
            .filter(cdn)
            .ok_or(INVALID)?;
        response = client.get(next).send().map_err(|_| OFFLINE)?;
    }
    if response.status() != reqwest::StatusCode::OK {
        return Err(OFFLINE);
    }
    let mut raw = Vec::new();
    response
        .take(limit + 1)
        .read_to_end(&mut raw)
        .map_err(|_| OFFLINE)?;
    if raw.len() as u64 > limit {
        return Err(INVALID);
    }
    Ok(raw)
}

pub(super) fn check(target: Target, previews: bool) -> Result<Offer> {
    let client = Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .https_only(true)
        .timeout(Duration::from_secs(12))
        .user_agent("LitzDesktop-Updates/1")
        .build()
        .map_err(|_| OFFLINE)?;
    let path = if previews { "?per_page=30" } else { "/latest" };
    let url = format!("https://api.github.com/repos/{REPO}/releases{path}");
    let started = Instant::now();
    let raw = get(&client, &url, 2 << 20, false)?;
    let rows: Vec<Release> = if previews {
        serde_json::from_slice(&raw).map_err(|_| INVALID)?
    } else {
        vec![serde_json::from_slice(&raw).map_err(|_| INVALID)?]
    };
    if rows.len() > 30 {
        return Err(INVALID);
    }
    choose(&rows, target, env!("CARGO_PKG_VERSION"), previews, |item| {
        if started.elapsed() > Duration::from_secs(24) {
            return Err(OFFLINE);
        }
        get(&client, &item.browser_download_url, item.size, true)
    })
}

impl Offer {
    // The browser owns the download and OS quarantine. Check the user's file read-only,
    // never unpack it or ask the shell to execute it.
    pub(super) fn verify(&self, path: &Path) -> Result<()> {
        let meta = path.symlink_metadata().map_err(|_| UNREADABLE)?;
        if !meta.is_file() || meta.len() != self.size {
            return Err(CORRUPT);
        }
        let mut file = File::open(path).map_err(|_| UNREADABLE)?;
        let mut hash = Sha256::new();
        let mut buffer = [0; 65536];
        let mut n = 0;
        while n <= self.size {
            let count = file.read(&mut buffer).map_err(|_| UNREADABLE)?;
            if count == 0 {
                break;
            }
            hash.update(&buffer[..count]);
            n += count as u64;
        }
        if n != self.size || hex::encode(hash.finalize()) != self.sha256 {
            return Err(CORRUPT);
        }
        file.rewind().map_err(|_| UNREADABLE)?;
        let mut zip = zip::ZipArchive::new(file).map_err(|_| CORRUPT)?;
        let name = match self.target {
            Target::Windows => "Litz Desktop/Litz.exe",
            Target::Mac => "Litz Desktop/Litz Desktop.app/Contents/MacOS/Litz",
        };
        let mut header = Vec::new();
        zip.by_name(name)
            .map_err(|_| CORRUPT)?
            .take(4096)
            .read_to_end(&mut header)
            .map_err(|_| CORRUPT)?;
        if !self.target.accepts(&header) {
            return Err(CORRUPT);
        }
        Ok(())
    }
}

impl Target {
    fn accepts(self, header: &[u8]) -> bool {
        match self {
            Self::Mac => header.starts_with(b"\xcf\xfa\xed\xfe\x0c\x00\x00\x01"),
            Self::Windows => {
                let Some(offset) = header.get(60..64) else {
                    return false;
                };
                let start = u32::from_le_bytes(offset.try_into().unwrap()) as usize;
                header.starts_with(b"MZ")
                    && header
                        .get(start..)
                        .is_some_and(|s| s.starts_with(b"PE\0\0\x64\x86"))
            }
        }
    }
}

#[cfg(test)]
mod tests;
