//! Small shared facilities for the book and feed readers. Each page owns its
//! own jobs and cache. Workers return values, never pointers to persistent state.
use super::content;
use egui::{Color32, ColorImage, TextureHandle, TextureOptions, Vec2};
use reqwest::blocking::{Client, Response};
use std::collections::VecDeque;
use std::io::{Cursor, Read, Write};
use std::net::{IpAddr, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    mpsc, Arc,
};
use std::time::Duration;
use url::Url;

pub(crate) const ACCENT: Color32 = Color32::from_rgb(16, 121, 105);
pub(crate) fn accent(ui: &egui::Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(116, 223, 194)
    } else {
        ACCENT
    }
}

pub(crate) fn surface(ui: &egui::Ui) -> egui::Frame {
    let fill = if ui.visuals().dark_mode {
        Color32::from_rgb(35, 47, 61)
    } else {
        Color32::WHITE
    };
    egui::Frame::default()
        .fill(fill)
        .inner_margin(14)
        .corner_radius(15)
}

pub(crate) fn action(ui: &mut egui::Ui, name: &str) -> egui::Response {
    ui.add(
        egui::Button::new(egui::RichText::new(name).color(Color32::WHITE).strong())
            .min_size(Vec2::new(66., 32.))
            .corner_radius(12)
            .fill(ACCENT),
    )
}

pub(crate) fn tabs(ui: &egui::Ui) -> egui::Frame {
    let fill = if ui.visuals().dark_mode {
        Color32::from_rgb(47, 63, 80)
    } else {
        Color32::from_rgb(229, 236, 241)
    };
    egui::Frame::default()
        .fill(fill)
        .inner_margin(4)
        .corner_radius(12)
}

/// A password widget masks glyphs but egui's per-widget history is independent
/// of the backing String. Clear it on every frame including paste and logout.
pub(crate) fn confidential(ui: &mut egui::Ui, field: egui::TextEdit<'_>) -> egui::Response {
    let mut output = field.show(ui);
    output.state.clear_undoer();
    output.state.store(ui.ctx(), output.response.id);
    output.response
}

pub(crate) fn time_label(ms: i64) -> String {
    chrono::DateTime::from_timestamp_millis(ms)
        .filter(|_| ms > 0)
        .map(|t| {
            t.with_timezone(&chrono::Local)
                .format("%m-%d %H:%M")
                .to_string()
        })
        .unwrap_or_else(|| "尚未同步".to_owned())
}

pub(crate) fn hex_id(s: &str, n: usize) -> bool {
    s.len() == n
        && s.bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

/// Replacing a job invalidates the previous sender. Check before every network
/// exchange and cache mutation. A blocking socket can still need its timeout.
#[derive(Clone, Default)]
pub(crate) struct Cancel(Arc<AtomicBool>);
impl Cancel {
    pub(super) fn cancel(&self) {
        self.0.store(true, Ordering::Release);
    }

    pub fn check(&self) -> Result<(), String> {
        if self.0.load(Ordering::Acquire) {
            Err("操作已取消".into())
        } else {
            Ok(())
        }
    }
}

pub(crate) struct Job<T> {
    cancel: Cancel,
    rx: mpsc::Receiver<Result<T, String>>,
}

impl<T> Drop for Job<T> {
    fn drop(&mut self) {
        self.cancel.cancel();
    }
}

impl<T: Send + 'static> Job<T> {
    pub fn launch(
        ctx: &egui::Context,
        f: impl FnOnce(Cancel) -> Result<T, String> + Send + 'static,
    ) -> Self {
        let (tx, rx) = mpsc::channel();
        let cancel = Cancel::default();
        let token = cancel.clone();
        let repaint = ctx.clone();
        let _ = std::thread::Builder::new()
            .name("litz-reader".into())
            .spawn(move || {
                let result = token.check().and_then(|_| f(token.clone()));
                if token.check().is_ok() {
                    let _ = tx.send(result);
                    repaint.request_repaint();
                }
            });
        Self { cancel, rx }
    }
    pub fn poll(&self) -> Option<Result<T, String>> {
        match self.rx.try_recv() {
            Ok(v) => Some(v),
            Err(mpsc::TryRecvError::Empty) => None,
            Err(mpsc::TryRecvError::Disconnected) => Some(Err("操作未完成，可重试".into())),
        }
    }
}

pub(crate) fn persist(path: &Path, bytes: &[u8], cancel: &Cancel) -> Result<(), String> {
    if !path.is_absolute() {
        return Err("资料目录不可用".into());
    }
    let dir = path.parent().ok_or("资料目录不可用")?;
    std::fs::create_dir_all(dir).map_err(|_| "无法创建资料目录")?;
    if dir
        .symlink_metadata()
        .map_or(true, |m| !m.file_type().is_dir())
    {
        return Err("资料路径无效".into());
    }
    cancel.check()?;
    let tmp = dir.join(format!(".{}-new", uuid::Uuid::new_v4()));
    let mut opts = std::fs::OpenOptions::new();
    opts.create_new(true).write(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut file = opts
        .open(&tmp)
        .map_err(|_| "无法保存资料，请检查目录权限")?;
    let write = file.write_all(bytes).and_then(|_| file.sync_data());
    drop(file);
    if write.is_err() || cancel.check().is_err() || std::fs::rename(&tmp, path).is_err() {
        let _ = std::fs::remove_file(tmp);
        return Err("未能保存资料，请检查磁盘空间及目录权限".into());
    }
    Ok(())
}

fn public(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(a) => {
            let [p, q, r, _] = a.octets();
            !matches!(
                (p, q, r),
                (0 | 10 | 127 | 224..=255, _, _)
                    | (100, 64..=127, _)
                    | (169, 254, _)
                    | (172, 16..=31, _)
                    | (192, 0, 0 | 2)
                    | (192, 88, 99)
                    | (192, 168, _)
                    | (198, 18..=19, _)
                    | (198, 51, 100)
                    | (203, 0, 113)
            )
        }
        IpAddr::V6(a) => {
            let x = a.segments();
            (0x2000..=0x3fff).contains(&x[0])
                && !matches!(
                    (x[0], x[1]),
                    (0x2001, 0..=0x1ff | 0xdb8) | (0x2002, _) | (0x3fff, _)
                )
        }
    }
}

pub(crate) fn address(input: &str, base: Option<&Url>) -> Option<Url> {
    if input.is_empty()
        || input.len() > 2048
        || input.contains('\\')
        || input.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return None;
    }
    let mut url = if let Some(root) = base {
        root.join(input).ok()?
    } else {
        Url::parse(input).ok()?
    };
    if url.scheme() != "https"
        || url.port() == Some(0)
        || !url.username().is_empty()
        || url.password().is_some()
        || url.as_str().len() > 2048
    {
        return None;
    }
    match url.host()? {
        url::Host::Ipv4(a) if !public(IpAddr::V4(a)) => return None,
        url::Host::Ipv6(a) if !public(IpAddr::V6(a)) => return None,
        url::Host::Domain(h)
            if !h.contains('.')
                || h.ends_with('.')
                || h.ends_with(".local")
                || h.ends_with(".localhost")
                || h.ends_with(".lan")
                || h.ends_with(".internal")
                || h.ends_with(".home.arpa")
                || h.ends_with(".onion") =>
        {
            return None
        }
        _ => {}
    }
    url.set_fragment(None);
    Some(url)
}

pub(crate) fn media(input: &str, base: Option<&Url>) -> Option<Url> {
    passive(address(input, base)?, true)
}

pub(crate) fn article(input: &str) -> Option<Url> {
    passive(address(input, None)?, false)
}

// Match the phone reader's boundaries for automatic, unauthenticated image
// and article requests. Explicitly configured sites use address() instead.
fn passive(mut url: Url, image: bool) -> Option<Url> {
    use regex::Regex;
    use std::sync::LazyLock;
    static TRACK: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(
        r"(?i)(?:^|[./_-])(?:1x1|pixel|beacon|track(?:ing|er)?|analytics|spacer|webbug|clear\.gif|open\.gif)(?:[./_-]|$)").unwrap()
    });
    static SECRET: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(
        r"(?i)(?:^|[/?&;._-])(?:(?:api[_-]?)?key|auth|access[_-]?token|token|session|cookie|password|passwd|sig|signature|credential|secret|unsubscribe|optout|login|logout|redirect)(?:[=/:;._-]|$)").unwrap()
    });
    static FRESH: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(
            r"^(?:[a-fA-F0-9]{6,64}|h=(?:[0-9a-fA-F]{6,64}|[A-Za-z0-9_-]{11})(?:&t=[0-9]{1,12})?)$",
        )
        .unwrap()
    });
    static RESIZE: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(
        r"(?i)\.(?:png|jpe?g|webp|avif|gif)@[0-9]{1,4}[wh](?:_[0-9]{1,4}[a-z]){0,6}\.(?:png|jpe?g|webp|avif)$").unwrap()
    });
    let host = url.domain()?;
    let suffix = host.rsplit('.').next()?;
    if url.port().is_some()
        || host.starts_with("0x")
        || !suffix.starts_with(|c: char| c.is_ascii_alphabetic())
        || matches!(
            suffix,
            "lan" | "local" | "localhost" | "internal" | "onion" | "home" | "arpa"
        )
        || host.split('.').any(|label| {
            label.is_empty()
                || label.len() > 63
                || label.starts_with('-')
                || label.ends_with('-')
                || !label
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || c == b'-')
        })
        || TRACK.is_match(host)
    {
        return None;
    }
    let mut buf = Vec::with_capacity(url.path().len());
    let mut chars = url.path().bytes();
    while let Some(c) = chars.next() {
        if c == b'%' {
            let hi = (chars.next()? as char).to_digit(16)?;
            let lo = (chars.next()? as char).to_digit(16)?;
            buf.push((hi * 16 + lo) as u8);
        } else {
            buf.push(c);
        }
    }
    let path = std::str::from_utf8(&buf).ok()?;
    if path.contains(['%', '\\'])
        || path.chars().any(char::is_control)
        || TRACK.is_match(path)
        || SECRET.is_match(path)
        || path.contains('@')
            && (!image || path.matches('@').count() != 1 || !RESIZE.is_match(path))
    {
        return None;
    }
    if path.split('/').any(|p| p.eq_ignore_ascii_case("f.php")) {
        return (image && url.path().ends_with("/f.php") && FRESH.is_match(url.query()?))
            .then_some(url);
    }
    let mut safe = Vec::new();
    for (i, (key, value)) in url.query_pairs().enumerate() {
        if i >= 12 {
            return None;
        }
        let k = key.to_ascii_lowercase();
        if k.starts_with("utm_")
            || matches!(
                k.as_str(),
                "fbclid" | "gclid" | "ref" | "referrer" | "mc_cid" | "mc_eid"
            )
        {
            continue;
        }
        let allowed = if image {
            matches!(
                k.as_str(),
                "w" | "h"
                    | "width"
                    | "height"
                    | "q"
                    | "quality"
                    | "fit"
                    | "crop"
                    | "auto"
                    | "format"
                    | "fm"
                    | "dpr"
                    | "resize"
                    | "size"
                    | "ver"
                    | "v"
                    | "id"
                    | "x-oss-process"
                    | "imageview2"
                    | "type"
                    | "name"
                    | "wx_fmt"
                    | "wx_lazy"
                    | "webp"
            )
        } else {
            matches!(
                k.as_str(),
                "id" | "p"
                    | "page"
                    | "article"
                    | "article_id"
                    | "articleid"
                    | "post"
                    | "postid"
                    | "v"
                    | "lang"
                    | "item"
                    | "story"
                    | "mid"
                    | "aid"
                    | "tid"
                    | "sid"
                    | "idx"
                    | "no"
            )
        };
        if !allowed
            || value.is_empty()
            || value.len() > 112
            || value.contains("://")
            || SECRET.is_match(&value)
            || !value
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b".,~_:+/-".contains(&b))
            || (image
                && matches!(k.as_str(), "w" | "h" | "height" | "width" | "size")
                && value.parse::<u16>().is_ok_and(|v| v <= 2))
        {
            return None;
        }
        safe.push((key.into_owned(), value.into_owned()));
    }
    url.set_query(None);
    if !safe.is_empty() {
        url.query_pairs_mut().extend_pairs(safe);
    }
    Some(url)
}

pub(crate) const OFFLINE: &str = "无法连接，请检查网络或订阅服务";
pub(crate) fn client(url: &Url, cancel: &Cancel) -> Result<Client, String> {
    let fixed = address(url.as_str(), None).ok_or("仅支持公开的 HTTPS 地址")?;
    let mut builder = Client::builder()
        .https_only(true)
        .no_proxy()
        .connect_timeout(Duration::from_secs(6))
        .timeout(Duration::from_secs(12))
        .redirect(reqwest::redirect::Policy::none())
        .user_agent("LitzDesktopReader/1");
    if let Some(host) = fixed.domain() {
        cancel.check()?;
        let addresses = (
            format!("{host}."),
            fixed.port_or_known_default().unwrap_or(443),
        )
            .to_socket_addrs()
            .map_err(|_| OFFLINE)?
            .collect::<Vec<_>>();
        if addresses.is_empty() || addresses.iter().any(|a| !public(a.ip())) {
            return Err("地址无法访问或指向本地网络".into());
        }
        // Pin the checked addresses to prevent a DNS change between checking and connecting.
        builder = builder.resolve_to_addrs(host, &addresses);
    }
    cancel.check()?;
    builder.build().map_err(|_| OFFLINE.into())
}

pub(crate) fn read_reply(r: Response, cap: usize, cancel: &Cancel) -> Result<Vec<u8>, String> {
    if !r.status().is_success() {
        return Err(match r.status().as_u16() {
            401 | 403 => "此内容需要有效的访问权限，请核对账号或权限".into(),
            429 => "请求过于频繁，请稍后再试".into(),
            code => format!("服务暂不可用（HTTP {code}）"),
        });
    }
    if r.content_length().is_some_and(|n| n > cap as u64) {
        return Err("响应过大".into());
    }
    let mut data = Vec::new();
    let mut chunk = [0; 16384];
    let mut stream = r.take(cap as u64 + 1);
    loop {
        cancel.check()?;
        let count = stream.read(&mut chunk).map_err(|_| OFFLINE)?;
        if count == 0 {
            break;
        }
        data.extend_from_slice(&chunk[..count]);
        if data.len() > cap {
            return Err("响应过大".into());
        }
    }
    Ok(data)
}

pub(crate) fn get(url: &Url, cap: usize, cancel: &Cancel) -> Result<(Url, Vec<u8>), String> {
    fetch(url, cap, cancel, None)
}
pub(crate) fn get_article(
    url: &Url,
    cap: usize,
    cancel: &Cancel,
) -> Result<(Url, Vec<u8>), String> {
    fetch(url, cap, cancel, Some(false))
}
fn fetch(
    url: &Url,
    cap: usize,
    cancel: &Cancel,
    passive_image: Option<bool>,
) -> Result<(Url, Vec<u8>), String> {
    let mut next = url.clone();
    for _ in 0..4 {
        if let Some(image) = passive_image {
            next = passive(next, image).ok_or("暂不支持该图片或文章地址")?;
        }
        let http = client(&next, cancel)?;
        cancel.check()?;
        let r = http.get(next.clone()).send().map_err(|_| OFFLINE)?;
        if matches!(r.status().as_u16(), 301 | 302 | 303 | 307 | 308) {
            next = r
                .headers()
                .get("location")
                .and_then(|v| v.to_str().ok())
                .and_then(|v| address(v, Some(&next)))
                .filter(|u| u.origin() == url.origin())
                .ok_or("跨站跳转被阻止，请确认最终页面地址")?;
            continue;
        }
        return Ok((next, read_reply(r, cap, cancel)?));
    }
    Err("页面跳转次数过多".into())
}

pub(crate) fn decode_bitmap(bytes: &[u8], size: u32) -> Result<ColorImage, String> {
    let mut image = image::ImageReader::new(Cursor::new(bytes))
        .with_guessed_format()
        .map_err(|_| "无法识别图片")?;
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(7000);
    limits.max_image_height = Some(10000);
    limits.max_alloc = Some(96 * 1024 * 1024);
    image.limits(limits);
    let decoded = image.decode().map_err(|_| "图片过大或无法识别")?;
    let scaled = if decoded.width().max(decoded.height()) > size {
        decoded.thumbnail(size, size)
    } else {
        decoded
    };
    let pixels = scaled.to_rgba8();
    Ok(ColorImage::from_rgba_unmultiplied(
        [pixels.width() as _, pixels.height() as _],
        pixels.as_raw(),
    ))
}

/// The feed reader keeps large private objects off the main UI state tree.
/// Each account has a separate key saved by the host in its credential store.
#[derive(Clone)]
pub(crate) struct Cache {
    dir: PathBuf,
    secret: Arc<zeroize::Zeroizing<[u8; 32]>>,
}

const RECEIVE_PREFIX: &str = ".litz-receive-";
const RECEIVE_MARKER: &str = ".receiving-v1";

// Keep the advisory lock until the prepared book is either installed or
// discarded. The lock handle drops before TempDir on both desktop platforms.
pub(super) struct ReceivingDir {
    _lease: std::fs::File,
    dir: tempfile::TempDir,
}

impl Cache {
    pub fn open(store: &mut crate::shared::Store, dir: PathBuf, key: &str) -> Result<Self, String> {
        use ring::rand::{SecureRandom, SystemRandom};
        let mut bytes = [0u8; 32];
        match store.secret(key) {
            Some(secret) => {
                hex::decode_to_slice(secret, &mut bytes).map_err(|_| "无法读取原缓存密钥")?
            }
            None => {
                SystemRandom::new()
                    .fill(&mut bytes)
                    .map_err(|_| "无法保存本地缓存")?;
                store.set_secret(key, Some(&hex::encode(bytes)))?;
            }
        }
        Ok(Self::new(dir, bytes))
    }
    pub fn new(dir: PathBuf, key: [u8; 32]) -> Self {
        Self {
            dir,
            secret: Arc::new(zeroize::Zeroizing::new(key)),
        }
    }
    pub fn child(&self, component: &str) -> Self {
        Self {
            dir: self.dir.join(component),
            secret: self.secret.clone(),
        }
    }
    // A phone transfer prepares a normal encrypted cache in an isolated
    // directory on this volume. Dropping its handle removes unfinished files.
    pub(super) fn staging(&self) -> Result<(ReceivingDir, Self), String> {
        let error = "无法准备书房临时目录";
        std::fs::create_dir_all(&self.dir).map_err(|_| error)?;
        if !self
            .dir
            .symlink_metadata()
            .map_err(|_| error)?
            .file_type()
            .is_dir()
        {
            return Err(error.into());
        }
        let dir = tempfile::Builder::new()
            .prefix(RECEIVE_PREFIX)
            .rand_bytes(12)
            .tempdir_in(&self.dir)
            .map_err(|_| error)?;
        let mut lease =
            std::fs::File::create_new(dir.path().join(RECEIVE_MARKER)).map_err(|_| error)?;
        fs2::FileExt::try_lock_exclusive(&lease).map_err(|_| error)?;
        std::io::Write::write_all(&mut lease, b"v1").map_err(|_| error)?;
        let cache = Self {
            dir: dir.path().to_owned(),
            secret: self.secret.clone(),
        };
        Ok((ReceivingDir { _lease: lease, dir }, cache))
    }

    // Never guess ownership of an old generic temporary directory. Reap only
    // marked, unlocked transfer directories, without following links.
    pub(super) fn reap_received(&self) {
        if !self
            .dir
            .symlink_metadata()
            .is_ok_and(|m| m.file_type().is_dir())
        {
            return;
        }
        let Ok(entries) = std::fs::read_dir(&self.dir) else {
            return;
        };
        for entry in entries.flatten() {
            let name = entry.file_name();
            if !name
                .to_str()
                .and_then(|s| s.strip_prefix(RECEIVE_PREFIX))
                .is_some_and(|s| s.len() == 12 && s.bytes().all(|b| b.is_ascii_alphanumeric()))
                || !entry.file_type().is_ok_and(|t| t.is_dir())
            {
                continue;
            }
            let marker = entry.path().join(RECEIVE_MARKER);
            if !marker
                .symlink_metadata()
                .is_ok_and(|m| m.file_type().is_file() && m.len() == 2)
            {
                continue;
            }
            let Ok(mut lease) = std::fs::OpenOptions::new()
                .read(true)
                .write(true)
                .open(&marker)
            else {
                continue;
            };
            let mut version = [0u8; 2];
            if fs2::FileExt::try_lock_exclusive(&lease).is_err()
                || std::io::Read::read_exact(&mut lease, &mut version).is_err()
                || &version != b"v1"
            {
                continue;
            }
            // A directory is created once and never reopened by a new transfer.
            // Remove only the encrypted objects and atomic writes we created.
            let path = entry.path();
            let covers = path.join("covers");
            for folder in [&covers, &path] {
                if !folder
                    .symlink_metadata()
                    .is_ok_and(|m| m.file_type().is_dir())
                {
                    continue;
                }
                let Ok(files) = std::fs::read_dir(folder) else {
                    continue;
                };
                for file in files.flatten() {
                    let name = file.file_name();
                    let Some(name) = name.to_str() else { continue };
                    let pending = name
                        .strip_prefix('.')
                        .and_then(|s| s.strip_suffix("-new"))
                        .is_some_and(|id| uuid::Uuid::parse_str(id).is_ok());
                    if (pending || hex_id(name, 64)) && file.file_type().is_ok_and(|t| t.is_file())
                    {
                        let _ = std::fs::remove_file(file.path());
                    }
                }
            }
            let _ = std::fs::remove_dir(covers);
            drop(lease);
            let _ = std::fs::remove_file(marker);
            let _ = std::fs::remove_dir(path);
        }
    }

    pub(super) fn install(&self, stage: &ReceivingDir, hash: &str) -> Result<(), String> {
        let dir = &stage.dir;
        if !hex_id(hash, 64) || dir.path().parent() != Some(self.dir.as_path()) {
            return Err("原件目录无效".into());
        }
        std::fs::rename(dir.path().join(hash), self.dir.join(hash))
            .map_err(|_| "原件入库失败，已保留原书")?;
        let cover = dir.path().join("covers").join(hash);
        if cover.is_file() {
            let destination = self.dir.join("covers");
            if std::fs::create_dir_all(&destination).is_ok()
                && destination
                    .symlink_metadata()
                    .is_ok_and(|m| m.file_type().is_dir())
            {
                let _ = std::fs::rename(cover, destination.join(hash));
            }
        }
        Ok(())
    }
    fn key(&self) -> Result<ring::aead::LessSafeKey, String> {
        use ring::aead::{LessSafeKey, UnboundKey, CHACHA20_POLY1305};
        UnboundKey::new(&CHACHA20_POLY1305, &self.secret[..])
            .map(LessSafeKey::new)
            .map_err(|_| "无法使用本地缓存密钥".to_string())
    }
    pub fn read(&self, id: &str, limit: usize) -> Result<Vec<u8>, String> {
        use ring::aead::{Aad, Nonce};
        if !hex_id(id, 64) {
            return Err("缓存名无效".into());
        }
        let mut data = content::read_binary(&self.dir.join(id), limit + 28)?;
        if data.len() < 28 {
            return Err("缓存不完整".into());
        }
        let (nonce, body) = data.split_at_mut(12);
        let nonce = Nonce::try_assume_unique_for_key(nonce).map_err(|_| "缓存格式无效")?;
        self.key()?
            .open_in_place(nonce, Aad::from(id.as_bytes()), body)
            .map(|plain| plain.to_vec())
            .map_err(|_| "缓存已损坏或账号已变化".into())
    }
    pub fn save(&self, id: &str, data: &[u8], cancel: &Cancel) -> Result<(), String> {
        use ring::{
            aead::{Aad, Nonce},
            rand::{SecureRandom, SystemRandom},
        };
        if !hex_id(id, 64) {
            return Err("缓存名无效".into());
        }
        let mut salt = [0; 12];
        SystemRandom::new()
            .fill(&mut salt)
            .map_err(|_| "暂时无法保存缓存")?;
        let mut sealed = data.to_vec();
        self.key()?
            .seal_in_place_append_tag(
                Nonce::assume_unique_for_key(salt),
                Aad::from(id.as_bytes()),
                &mut sealed,
            )
            .map_err(|_| "无法保护缓存")?;
        let mut file = Vec::with_capacity(12 + sealed.len());
        file.extend_from_slice(&salt);
        file.extend_from_slice(&sealed);
        persist(&self.dir.join(id), &file, cancel)
    }
    /// Used only after an explicit confirmation of the selected chapter range.
    pub(super) fn discard_chapter(&self, id: &str, cancel: &Cancel) -> Result<(), String> {
        if self.dir.file_name() != Some(std::ffi::OsStr::new("chapters"))
            || !hex_id(id, 64)
            || !self.dir.is_absolute()
        {
            return Err("范围无效".into());
        }
        let path = self.dir.join(id);
        if !self
            .dir
            .symlink_metadata()
            .is_ok_and(|m| m.is_dir() && super::shelf_ui::regular(&m))
            || !path
                .symlink_metadata()
                .is_ok_and(|m| m.is_file() && super::shelf_ui::regular(&m))
        {
            return Err("章节路径已改变".into());
        }
        cancel.check()?;
        std::fs::remove_file(path).map_err(|_| "未能清理本章缓存".into())
    }
    pub fn prune(&self) {
        prune_images(&self.dir);
    }
}

#[derive(Clone)]
pub(crate) enum Picture {
    Archive(Arc<Vec<u8>>, String),
    Pdf(super::pdf::Pages, usize),
    Cover(Cache, String),
    Online(Url, Cache),
}

impl Picture {
    fn load(self, cancel: Cancel, large: bool) -> Result<ColorImage, String> {
        let size = if large { 1800 } else { 240 };
        match self {
            Picture::Pdf(pages, page) => {
                cancel.check()?;
                let image = pages.render(page, size)?;
                cancel.check()?;
                Ok(ColorImage::from_rgba_unmultiplied(
                    [image.width() as usize, image.height() as usize],
                    image.as_raw(),
                ))
            }
            Picture::Archive(bytes, member) => {
                decode_bitmap(&content::picture(&bytes, &member)?, size)
            }
            Picture::Cover(cache, id) => decode_bitmap(&cache.read(&id, 16 << 20)?, size),
            Picture::Online(url, dir) => {
                let target = content::digest(url.as_str().as_bytes());
                if let Ok(bytes) = dir.read(&target, 4 << 20) {
                    if let Ok(image) = decode_bitmap(&bytes, size) {
                        return Ok(image);
                    }
                }
                let (_, bytes) = fetch(&url, 4 << 20, &cancel, Some(true))?;
                let picture = decode_bitmap(&bytes, size)?;
                if dir.save(&target, &bytes, &cancel).is_ok() {
                    dir.prune();
                }
                Ok(picture)
            }
        }
    }
}

fn prune_images(dir: &Path) {
    let Ok(files) = std::fs::read_dir(dir) else {
        return;
    };
    let mut items = Vec::new();
    let mut total = 0;
    for f in files.flatten() {
        if hex_id(&f.file_name().to_string_lossy(), 64) {
            if let Ok(meta) = f.metadata() {
                if meta.is_file() {
                    items.push((meta.modified().ok(), meta.len(), f.path()));
                    total += meta.len();
                }
            }
        }
    }
    if total > 96 << 20 {
        items.sort_by_key(|r| r.0);
        for (_, size, path) in items {
            if std::fs::remove_file(path).is_ok() {
                total = total.saturating_sub(size);
            }
            if total < 72 << 20 {
                break;
            }
        }
    }
}

#[derive(Default)]
pub(crate) struct Pictures {
    textures: VecDeque<(String, Option<TextureHandle>)>,
    inflight: Vec<(String, Job<ColorImage>)>,
}

impl Pictures {
    pub(super) fn unreadable(&self, key: &str) -> bool {
        self.textures
            .iter()
            .any(|(id, texture)| id.strip_prefix("true/") == Some(key) && texture.is_none())
    }
    pub(super) fn retry(&mut self, key: &str) {
        self.textures
            .retain(|(id, texture)| id.strip_prefix("true/") != Some(key) || texture.is_some());
    }
    pub fn reset(&mut self) {
        *self = Self::default();
    }
    pub fn tick(&mut self, ctx: &egui::Context) {
        self.inflight.retain(|(key, job)| {
            let Some(result) = job.poll() else {
                return true;
            };
            let texture = result
                .ok()
                .map(|image| ctx.load_texture("reader-picture", image, TextureOptions::LINEAR));
            self.textures.push_front((key.clone(), texture));
            false
        });
        let mut pixels = 0;
        self.textures.retain(|(_, t)| {
            pixels += t.as_ref().map_or(0, |t| t.size()[0] * t.size()[1]);
            pixels < 14_000_000
        });
        self.textures.truncate(100);
    }
    pub fn load(
        &mut self,
        ctx: &egui::Context,
        key: &str,
        large: bool,
        image: Picture,
    ) -> Option<TextureHandle> {
        let key = format!("{large}/{key}");
        if let Some(index) = self.textures.iter().position(|item| item.0 == key) {
            let item = self.textures.remove(index)?;
            let tex = item.1.clone();
            self.textures.push_front(item);
            return tex;
        }
        if self.inflight.len() < 3 && !self.inflight.iter().any(|item| item.0 == key) {
            self.inflight.push((
                key,
                Job::launch(ctx, move |cancel| image.load(cancel, large)),
            ));
        }
        None
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn reused_field_cannot_undo_to_previous_account() {
        let ctx = egui::Context::default();
        let mut value = String::new();
        let frame = |value: &mut String, events| {
            let raw = egui::RawInput {
                events,
                ..Default::default()
            };
            let _ = ctx.run(raw, |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| {
                    super::confidential(ui, egui::TextEdit::singleline(value).password(true))
                        .request_focus();
                });
            });
        };
        frame(&mut value, vec![]);
        frame(&mut value, vec![egui::Event::Paste("synthetic".into())]);
        assert_eq!(&value, "synthetic");
        frame(&mut value, vec![egui::Event::Text("2".into())]);
        value.clear();
        frame(
            &mut value,
            vec![egui::Event::Key {
                key: egui::Key::Z,
                physical_key: None,
                pressed: true,
                repeat: false,
                modifiers: egui::Modifiers::COMMAND,
            }],
        );
        assert!(value.is_empty());
    }
    use super::*;
    #[test]
    fn no_local_redirect_or_credentialed_links() {
        for s in [
            "http://site.invalid/a",
            "https://secret@site.invalid",
            "https://127.1",
            "https://[::1]/",
            "https://x.local",
            "https://100.64.0.1",
            "https://0.0.0.0/",
            "https://224.0.0.1/",
            "https://[::ffff:192.168.1.1]/",
            "file:///tmp/a",
            "https://localhost:9876/",
            "https://site.invalid/\\foo",
        ] {
            assert!(address(s, None).is_none(), "{s}");
        }
        let base = address("https://read.example.invalid/news/", None).unwrap();
        assert_eq!(
            media("../article.jpg", Some(&base)).unwrap().as_str(),
            "https://read.example.invalid/article.jpg"
        );
        assert!(media("../pixel.png?TOKEN=hidden", Some(&base)).is_none());
        assert!(media("../pixel.png", Some(&base)).is_none());
        assert!(media("../avatar.png?width=1", Some(&base)).is_none());
        assert!(media("/f.php?h=q2-Yx7_xo4s&t=12", Some(&base)).is_some());
        assert!(media("/f.php?h=q2-Yx7_xo4s&t=12&t=32", Some(&base)).is_none());
        assert!(media("/f.php?w=32", Some(&base)).is_none());
        assert!(media("/token%2Ffeed", Some(&base)).is_none());
        assert!(media("/%2574oken", Some(&base)).is_none());
        assert!(article("https://example.org/sign/redirect?a=1").is_none());
        assert_eq!(
            article("https://example.org/article?id=23&utm_source=a")
                .unwrap()
                .as_str(),
            "https://example.org/article?id=23"
        );
        let cancel = Cancel::default();
        cancel.0.store(true, Ordering::Release);
        assert!(client(&base, &cancel).is_err());
    }
}
