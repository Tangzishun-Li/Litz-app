//! One private-interface listener, one user-selected file, one authenticated session.
//! Both the ephemeral TLS certificate and client capability travel out of band.
use super::wire;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD as B64, Engine};
use ring::digest::{Context, SHA256};
use rustls::{
    pki_types::{CertificateDer, PrivatePkcs8KeyDer, ServerName},
    ClientConfig, ClientConnection, RootCertStore, ServerConfig, ServerConnection, StreamOwned,
};
use std::{
    fs::File,
    io::{self, Read, Write},
    net::{IpAddr, Ipv4Addr, Shutdown, SocketAddrV4, TcpListener, TcpStream},
    path::Path,
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        mpsc, Arc, Mutex,
    },
    thread,
    time::{Duration, Instant},
};
use tempfile::NamedTempFile;
type Result<T> = io::Result<T>;
const MAX: u64 = 4 * 1024 * 1024 * 1024;
const EXT: &[&str] = &[
    "epub", "txt", "cbz", "pdf", "mp3", "flac", "wav", "m4a", "ogg", "aac", "opus",
];
fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn require(ok: bool) -> Result<()> {
    if ok {
        Ok(())
    } else {
        Err(invalid())
    }
}
fn private(ip: Ipv4Addr) -> bool {
    ip.is_private() || (cfg!(test) && ip.is_loopback())
}
fn private_addresses(addrs: impl Iterator<Item = IpAddr>) -> Vec<Ipv4Addr> {
    let mut ips: Vec<_> = addrs
        .filter_map(|ip| match ip {
            IpAddr::V4(ip) if ip.is_private() => Some(ip),
            _ => None,
        })
        .collect();
    ips.sort_unstable();
    ips.dedup();
    ips
}
fn suffix(path: &Path) -> Result<String> {
    let s = path
        .extension()
        .and_then(|p| p.to_str())
        .ok_or_else(invalid)?
        .to_ascii_lowercase();
    require(EXT.contains(&s.as_str()))?;
    Ok(s)
}
struct Link {
    addr: SocketAddrV4,
    sending: bool,
    ext: String,
    token: [u8; 32],
    cert: CertificateDer<'static>,
}
impl Link {
    fn code(&self) -> String {
        format!(
            "LZ1|{}|{}|{}|{}|{}|{}",
            self.addr.ip(),
            self.addr.port(),
            if self.sending { "S" } else { "R" },
            self.ext,
            B64.encode(self.token),
            B64.encode(&self.cert)
        )
    }
    fn parse(s: &str) -> Result<Self> {
        require(s.len() <= 2048)?;
        let p: Vec<&str> = s.split('|').collect();
        require(p.len() == 7 && p[0] == "LZ1" && matches!(p[3], "S" | "R") && EXT.contains(&p[4]))?;
        let ip: Ipv4Addr = p[1].parse().map_err(|_| invalid())?;
        let port: u16 = p[2].parse().map_err(|_| invalid())?;
        require(private(ip) && port >= 1024)?;
        let token = B64
            .decode(p[5])
            .map_err(|_| invalid())?
            .try_into()
            .map_err(|_| invalid())?;
        let cert = CertificateDer::from(B64.decode(p[6]).map_err(|_| invalid())?);
        roots(&cert)?;
        Ok(Self {
            addr: SocketAddrV4::new(ip, port),
            sending: p[3] == "S",
            ext: p[4].into(),
            token,
            cert,
        })
    }
}
// Use the provider selected by the host. The shared manifest enables ring only;
// the LAN route also works before any remote connection initializes rustls.
fn provider() -> Arc<rustls::crypto::CryptoProvider> {
    rustls::crypto::CryptoProvider::get_default()
        .cloned()
        .unwrap_or_else(|| {
            #[allow(deprecated)] // ring is the project's TLS backend in rustls 0.23.
            Arc::new(rustls::crypto::ring::default_provider())
        })
}
fn roots(cert: &CertificateDer<'static>) -> Result<RootCertStore> {
    let mut roots = RootCertStore::empty();
    roots.add(cert.clone()).map_err(|_| invalid())?;
    Ok(roots)
}
#[derive(Clone, Default)]
struct Progress {
    stop: Arc<AtomicBool>,
    bytes: Arc<AtomicU64>,
    socket: Arc<Mutex<Option<TcpStream>>>,
}
// A blocked read must not outlive a user's Stop, or keep a rejected peer open.
struct SocketGuard<'a>(&'a Progress);
impl Drop for SocketGuard<'_> {
    fn drop(&mut self) {
        if let Ok(mut guard) = self.0.socket.lock() {
            guard.take();
        }
    }
}
impl Progress {
    fn track(&self, stream: &TcpStream) -> Result<SocketGuard<'_>> {
        let mut guard = self.socket.lock().map_err(|_| invalid())?;
        self.check()?;
        *guard = Some(stream.try_clone()?);
        Ok(SocketGuard(self))
    }
    fn cancel(&self) {
        self.stop.store(true, Ordering::Release);
        if let Ok(mut guard) = self.socket.lock() {
            if let Some(s) = guard.take() {
                let _ = s.shutdown(Shutdown::Both);
            }
        }
    }
    fn check(&self) -> Result<()> {
        require(!self.stop.load(Ordering::Acquire))
    }
    fn update(&self, n: u64) -> Result<()> {
        self.check()?;
        require(n <= MAX)?;
        self.bytes.store(n, Ordering::Release);
        Ok(())
    }
}
fn socket(stream: &TcpStream) -> Result<()> {
    let timeout = Some(Duration::from_secs(12));
    stream.set_read_timeout(timeout)?;
    stream.set_write_timeout(timeout)?;
    let ip = stream.local_addr()?.ip();
    let peer = stream.peer_addr()?.ip();
    require(
        matches!((ip,peer),(std::net::IpAddr::V4(local),std::net::IpAddr::V4(other))
        if private(local) && private(other) && local.octets()[..3]==other.octets()[..3]),
    )
}
fn read_ack(stream: &mut impl Read) -> Result<()> {
    let mut ack = [0u8; 1];
    stream.read_exact(&mut ack)?;
    require(ack == [1])
}
fn send_file(stream: &mut (impl Read + Write), path: &Path, p: &Progress) -> Result<()> {
    require(path.symlink_metadata()?.is_file())?;
    let mut file = File::open(path)?;
    let size = file.metadata()?.len();
    require((1..=MAX).contains(&size))?;
    let mut hash = Context::new(&SHA256);
    let mut sent = 0;
    let mut buf = [0u8; 65536];
    loop {
        p.check()?;
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        sent += n as u64;
        p.update(sent)?;
        stream.write_all(&(n as u32).to_be_bytes())?;
        stream.write_all(&buf[..n])?;
        hash.update(&buf[..n]);
    }
    require(sent == size)?;
    stream.write_all(&0u32.to_be_bytes())?;
    stream.write_all(hash.finish().as_ref())?;
    stream.flush()?;
    read_ack(stream)
}
fn receive_file(stream: &mut (impl Read + Write), path: &Path, p: &Progress) -> Result<()> {
    require(!path.try_exists()?)?;
    let mut tmp = NamedTempFile::new_in(path.parent().ok_or_else(invalid)?)?;
    let mut hash = Context::new(&SHA256);
    let mut received = 0;
    let mut buf = [0u8; 65536];
    loop {
        p.check()?;
        let mut length = [0; 4];
        stream.read_exact(&mut length)?;
        let n = u32::from_be_bytes(length) as usize;
        if n == 0 {
            break;
        }
        require(n <= buf.len())?;
        received += n as u64;
        p.update(received)?;
        stream.read_exact(&mut buf[..n])?;
        tmp.write_all(&buf[..n])?;
        hash.update(&buf[..n]);
    }
    let mut digest = [0; 32];
    stream.read_exact(&mut digest)?;
    require(received > 0 && digest == hash.finish().as_ref())?;
    tmp.as_file().sync_all()?;
    p.check()?;
    tmp.persist_noclobber(path).map_err(|err| err.error)?;
    stream.write_all(&[1])?;
    stream.flush()
}
struct Host {
    link: Link,
    listener: TcpListener,
    config: Arc<ServerConfig>,
}
impl Host {
    fn open(ip: Ipv4Addr, sending: bool, ext: String) -> Result<Self> {
        require(private(ip) && EXT.contains(&ext.as_str()))?;
        let rcgen::CertifiedKey { cert, key_pair } =
            rcgen::generate_simple_self_signed(vec![ip.to_string()]).map_err(|_| invalid())?;
        let der = cert.der().clone();
        let key = PrivatePkcs8KeyDer::from(key_pair.serialize_der());
        let config = ServerConfig::builder_with_provider(provider())
            .with_safe_default_protocol_versions()
            .map_err(|_| invalid())?
            .with_no_client_auth()
            .with_single_cert(vec![der.clone()], key.into())
            .map_err(|_| invalid())?;
        let listener = TcpListener::bind((ip, 0))?;
        listener.set_nonblocking(true)?;
        let addr = SocketAddrV4::new(ip, listener.local_addr()?.port());
        let token = wire::random().map_err(|_| invalid())?;
        Ok(Self {
            link: Link {
                addr,
                sending,
                ext,
                token,
                cert: der,
            },
            config: Arc::new(config),
            listener,
        })
    }
    fn serve(self, path: &Path, p: &Progress) -> Result<()> {
        require(suffix(path)? == self.link.ext)?;
        let end = Instant::now() + Duration::from_secs(180);
        let (mut stream, _socket) = loop {
            p.check()?;
            require(Instant::now() < end)?;
            match self.listener.accept() {
                Ok((incoming, _)) => {
                    incoming.set_nonblocking(false)?;
                    if socket(&incoming).is_err() {
                        continue;
                    }
                    // On Windows shutdown on a cloned handle may not immediately
                    // unblock an outstanding read. Poll while waiting for authentication.
                    incoming.set_read_timeout(Some(Duration::from_millis(350)))?;
                    let guard = p.track(&incoming)?;
                    let tls = ServerConnection::new(self.config.clone()).map_err(|_| invalid())?;
                    let mut stream = StreamOwned::new(tls, incoming);
                    let mut token = [0; 32];
                    let deadline = end.min(Instant::now() + Duration::from_secs(12));
                    let mut filled = 0;
                    while filled < token.len() && Instant::now() < deadline {
                        p.check()?;
                        match stream.read(&mut token[filled..]) {
                            Ok(0) => break,
                            Ok(n) => filled += n,
                            Err(e)
                                if matches!(
                                    e.kind(),
                                    io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                                ) =>
                            {
                                ()
                            }
                            Err(_) => break,
                        }
                    }
                    if filled == token.len()
                        && token == self.link.token
                        && Instant::now() < deadline
                    {
                        stream
                            .sock
                            .set_read_timeout(Some(Duration::from_secs(12)))?;
                        break (stream, guard);
                    }
                    // An unrelated connection must not consume the only valid invitation.
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(80))
                }
                Err(e) => return Err(e),
            }
        };
        drop(self.listener);
        require(Instant::now() < end)?;
        p.check()?;
        stream.write_all(&[1])?;
        stream.flush()?;
        if self.link.sending {
            send_file(&mut stream, path, p)
        } else {
            receive_file(&mut stream, path, p)
        }
    }
}
fn join(link: Link, path: &Path, p: &Progress) -> Result<()> {
    require(suffix(path)? == link.ext)?;
    let config = ClientConfig::builder_with_provider(provider())
        .with_safe_default_protocol_versions()
        .map_err(|_| invalid())?
        .with_root_certificates(roots(&link.cert)?)
        .with_no_client_auth();
    let name = ServerName::IpAddress((*link.addr.ip()).into());
    let tls = ClientConnection::new(Arc::new(config), name).map_err(|_| invalid())?;
    p.check()?;
    let stream = TcpStream::connect_timeout(&link.addr.into(), Duration::from_secs(6))?;
    socket(&stream)?;
    let _socket = p.track(&stream)?;
    let mut tls = StreamOwned::new(tls, stream);
    tls.write_all(&link.token)?;
    tls.flush()?;
    read_ack(&mut tls)?;
    if link.sending {
        receive_file(&mut tls, path, p)
    } else {
        send_file(&mut tls, path, p)
    }
}
enum Update {
    Code(String),
    Done(bool),
}
enum Route {
    Local(Ipv4Addr, bool),
    Peer(Link),
}
#[derive(Default)]
pub(super) struct Panel {
    ip: String,
    addresses: Vec<Ipv4Addr>,
    lookup: Option<mpsc::Receiver<Vec<Ipv4Addr>>>,
    pasted: String,
    code: Option<(String, qrcode::QrCode)>,
    work: Option<mpsc::Receiver<Update>>,
    progress: Progress,
    message: String,
}
impl Drop for Panel {
    fn drop(&mut self) {
        self.stop()
    }
}
impl Panel {
    pub fn busy(&self) -> bool {
        self.work.is_some()
    }
    fn find_addresses(&mut self) {
        let (tx, rx) = mpsc::channel();
        self.lookup = Some(rx);
        self.addresses.clear();
        self.message.clear();
        thread::spawn(move || {
            let interfaces = sysinfo::Networks::new_with_refreshed_list();
            let ips = private_addresses(
                interfaces
                    .values()
                    .flat_map(|net| net.ip_networks().iter().map(|n| n.addr)),
            );
            let _ = tx.send(ips);
        });
    }
    pub fn stop(&mut self) {
        self.progress.cancel();
        self.lookup = None;
        self.addresses.clear();
        self.code = None;
        self.work = None;
        zeroize::Zeroize::zeroize(&mut self.pasted);
    }
    pub fn back(&mut self) -> bool {
        if self.work.is_none() {
            return false;
        }
        self.stop();
        self.message = "已停止互传".into();
        true
    }
    pub fn tick(&mut self, ctx: &egui::Context) {
        if let Some(rx) = self.lookup.as_ref() {
            match rx.try_recv() {
                Err(mpsc::TryRecvError::Empty) => {
                    ctx.request_repaint_after(Duration::from_millis(90))
                }
                result => {
                    self.lookup = None;
                    self.addresses = result.unwrap_or_default();
                    if self.addresses.is_empty() {
                        self.message = "未找到私网地址，请检查网络后填写本机局域网 IPv4。".into();
                    }
                    ctx.request_repaint();
                }
            }
        }
        let Some(rx) = self.work.as_ref() else { return };
        ctx.request_repaint_after(Duration::from_millis(180));
        match rx.try_recv() {
            Ok(Update::Code(s)) => {
                if let Ok(q) = qrcode::QrCode::new(s.as_bytes()) {
                    self.code = Some((s, q))
                } else {
                    self.stop();
                    self.message = "未能创建临时配对码。".into();
                }
            }
            Ok(Update::Done(ok)) => {
                self.stop();
                self.message = if ok {
                    "文件校验完成。可在书架或曲库中导入。"
                } else {
                    "传输未完成。请确认同一网段、文件类型和保存位置，重新配对。已有文件不会被覆盖。"
                }
                .into();
            }
            Err(mpsc::TryRecvError::Disconnected) => {
                self.stop();
                self.message = "传输已中断。".into();
            }
            _ => (),
        }
    }
    fn begin(&mut self, route: Route) -> Result<()> {
        let sending = match &route {
            Route::Local(_, send) => *send,
            Route::Peer(link) => !link.sending,
        };
        let mut picker = rfd::FileDialog::new().add_filter("电子书和音频", EXT);
        if let Route::Peer(link) = &route {
            picker = picker.set_file_name(format!("Litz.{}", link.ext));
        }
        let path = if sending {
            picker.pick_file()
        } else {
            picker.save_file()
        };
        let Some(path) = path else { return Ok(()) };
        let ext = suffix(&path)?;
        if sending {
            require(
                path.symlink_metadata()?.is_file() && (1..=MAX).contains(&path.metadata()?.len()),
            )?
        } else {
            require(!path.try_exists()?)?
        }
        self.stop();
        self.progress = Progress::default();
        let p = self.progress.clone();
        let (tx, rx) = mpsc::channel();
        self.work = Some(rx);
        self.message.clear();
        thread::spawn(move || {
            let done = match route {
                Route::Local(ip, sending) => Host::open(ip, sending, ext).and_then(|host| {
                    tx.send(Update::Code(host.link.code()))
                        .map_err(|_| invalid())?;
                    host.serve(&path, &p)
                }),
                Route::Peer(link) => join(link, &path, &p),
            };
            let _ = tx.send(Update::Done(done.is_ok()));
        });
        Ok(())
    }
    pub fn ui(&mut self, ui: &mut egui::Ui, preview: bool) {
        super::card(ui, "传原书或音乐", |ui| {
            ui.label("无需中转账号。两端请接入同一可信局域网的同一 /24 网段。一次只传一个文件，最大 4 GiB。");
            if !self.message.is_empty() {
                ui.label(&self.message);
            }
            if self.work.is_some() {
                let bytes = self.progress.bytes.load(Ordering::Acquire);
                if let Some((code, q)) = &self.code {
                    if bytes == 0 {
                        ui.label("手机在同步设置扫码，另一台电脑可粘贴配对串。三分钟内有效，只给可信设备查看。");
                        paint(ui, q);
                        if ui.button("复制临时配对串").clicked() {
                            ui.ctx().copy_text(code.clone());
                        }
                    }
                }
                ui.horizontal_wrapped(|ui| {
                    ui.spinner();
                    ui.label(if bytes == 0 {
                        "等待配对".into()
                    } else {
                        format!("已传 {:.1} MiB", bytes as f64 / 1048576.)
                    });
                    if ui.button("停止互传").clicked() {
                        self.back();
                    }
                });
                return;
            }
            if ui.available_width() >= 760. {
                ui.columns(2, |cols| {
                    self.local_transfer(&mut cols[0], preview);
                    self.join_transfer(&mut cols[1], preview);
                });
            } else {
                self.local_transfer(ui, preview);
                ui.separator();
                self.join_transfer(ui, preview);
            }
        });
    }
    fn local_transfer(&mut self, ui: &mut egui::Ui, preview: bool) {
        ui.strong("从本机发起");
        ui.label("在电脑选择地址和传输方向，再用手机的跨设备同步页扫码。接收时请选择新文件名并带正确扩展名。");
        super::controls(ui, !preview, |ui| {
            ui.horizontal_wrapped(|ui| {
                if ui
                    .add_enabled(self.lookup.is_none(), egui::Button::new("查找本机地址"))
                    .clicked()
                {
                    self.find_addresses();
                }
                if self.lookup.is_some() {
                    ui.spinner();
                }
                for ip in &self.addresses {
                    let label = ip.to_string();
                    if ui
                        .selectable_label(self.ip == label, label.as_str())
                        .clicked()
                    {
                        self.ip = label;
                    }
                }
            })
        });
        ui.label("只读取本机网卡地址。选择与手机同一网络的地址，也可手动填写。");
        super::controls(ui, !preview, |ui| {
            super::private_edit(
                ui,
                egui::TextEdit::singleline(&mut self.ip)
                    .char_limit(32)
                    .hint_text("本机局域网 IPv4")
                    .desired_width(ui.available_width().min(340.)),
            );
            ui.horizontal_wrapped(|ui| {
                for (sending, label) in [(true, "选择文件发送"), (false, "选择位置接收")]
                {
                    if ui.button(label).clicked() {
                        let ip = self
                            .ip
                            .trim()
                            .parse::<Ipv4Addr>()
                            .ok()
                            .filter(|&ip| private(ip));
                        if ip.is_none_or(|ip| self.begin(Route::Local(ip, sending)).is_err()) {
                            self.message = "请填写本机私网地址，选择支持的文件或空白位置。".into()
                        }
                    }
                }
            });
        });
        ui.label("支持 EPUB、TXT、CBZ、PDF、MP3、FLAC、WAV、M4A、OGG、AAC、OPUS。");
    }
    fn join_transfer(&mut self, ui: &mut egui::Ui, preview: bool) {
        ui.strong("加入另一台电脑的传输");
        ui.label("在发起端复制临时配对串，粘贴后核对地址与文件类型。");
        super::controls(ui, !preview, |ui| {
            super::private_edit(
                ui,
                egui::TextEdit::singleline(&mut self.pasted)
                    .password(true)
                    .char_limit(2048)
                    .hint_text("粘贴临时配对串")
                    .desired_width(ui.available_width().min(420.)),
            );
            if let Ok(peer) = Link::parse(self.pasted.trim()) {
                ui.label(format!("{} · {}", peer.addr, peer.ext.to_ascii_uppercase()));
                if ui
                    .button(if peer.sending {
                        "选择位置并接收"
                    } else {
                        "选择文件并发送"
                    })
                    .clicked()
                    && self.begin(Route::Peer(peer)).is_err()
                {
                    self.message = "请核对文件类型和保存位置。".into()
                }
            } else if !self.pasted.is_empty() {
                ui.weak("配对串或地址无效。");
            }
        });
    }
}
fn paint(ui: &mut egui::Ui, q: &qrcode::QrCode) {
    let n = q.width();
    let unit = (ui.available_width().min(360.0) / (n + 8) as f32)
        .floor()
        .max(1.0);
    let (rect, _) = ui.allocate_exact_size(
        egui::Vec2::splat((n + 8) as f32 * unit),
        egui::Sense::hover(),
    );
    ui.painter().rect_filled(rect, 0., egui::Color32::WHITE);
    for y in 0..n {
        for x in 0..n {
            if q[(x, y)] == qrcode::Color::Dark {
                let min = rect.min + egui::vec2((x + 4) as f32 * unit, (y + 4) as f32 * unit);
                ui.painter().rect_filled(
                    egui::Rect::from_min_size(min, egui::Vec2::splat(unit)),
                    0.,
                    egui::Color32::BLACK,
                );
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn paired_file_in_both_directions() {
        let dir = tempfile::tempdir().unwrap();
        let bytes = vec![0x55; 165537];
        for ext in ["epub", "mp3"] {
            let src = dir.path().join(format!("a.{ext}"));
            std::fs::write(&src, &bytes).unwrap();
            for send in [true, false] {
                let dst = dir.path().join(format!("{send}.{ext}"));
                let host = Host::open(Ipv4Addr::LOCALHOST, send, ext.into()).unwrap();
                let link = Link::parse(&host.link.code()).unwrap();
                let server = if send { src.clone() } else { dst.clone() };
                let worker = thread::spawn(move || host.serve(&server, &Progress::default()));
                join(link, if send { &dst } else { &src }, &Progress::default()).unwrap();
                worker.join().unwrap().unwrap();
                assert_eq!(std::fs::read(&dst).unwrap(), bytes);
            }
        }
    }
    #[test]
    fn address_picker_only_offers_unique_private_v4_and_does_not_choose_a_route() {
        let ips = private_addresses(
            [
                "192.168.77.8",
                "192.168.77.8",
                "10.1.2.3",
                "0.0.0.0",
                "127.0.0.1",
                "203.0.113.5",
                "169.254.1.2",
                "::1",
                "fe80::a",
            ]
            .into_iter()
            .map(|s| s.parse().unwrap()),
        );
        assert_eq!(
            ips,
            [Ipv4Addr::new(10, 1, 2, 3), Ipv4Addr::new(192, 168, 77, 8)]
        );
        let (tx, rx) = mpsc::channel();
        tx.send(ips).unwrap();
        let mut panel = Panel::default();
        panel.lookup.replace(rx);
        panel.tick(&egui::Context::default());
        assert_eq!(panel.addresses.len(), 2);
        assert!(panel.ip.is_empty() && !panel.busy());
    }

    #[test]
    fn stopping_during_handshake_closes_the_socket_before_any_payload() {
        let host = Host::open(Ipv4Addr::LOCALHOST, true, "epub".into()).unwrap();
        let link = Link::parse(&host.link.code()).unwrap();
        let p = Progress::default();
        let control = p.clone();
        let worker = thread::spawn(move || host.serve(Path::new("never-opened.epub"), &p));
        let mut idle = TcpStream::connect(link.addr).unwrap();
        idle.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let deadline = Instant::now() + Duration::from_secs(3);
        while control.socket.lock().unwrap().is_none() && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(10));
        }
        let before = Instant::now();
        control.cancel();
        assert!(worker.join().unwrap().is_err());
        assert!(before.elapsed() < Duration::from_secs(4));
        assert!(matches!(idle.read(&mut [0]), Ok(0) | Err(_)));
        assert_eq!(control.bytes.load(Ordering::Acquire), 0);
    }

    #[test]
    fn rejects_public_addresses_wrong_peer_and_partial_files() {
        assert!(Host::open(Ipv4Addr::UNSPECIFIED, true, "epub".into()).is_err());
        let dir = tempfile::tempdir().unwrap();
        let src = dir.path().join("a.epub");
        let dst = dir.path().join("b.epub");
        std::fs::write(&src, [1, 2]).unwrap();
        let host = Host::open(Ipv4Addr::LOCALHOST, true, "epub".into()).unwrap();
        let code = host.link.code();
        assert!(Link::parse(&code.replace("127.0.0.1", "203.0.113.9")).is_err());
        let mut link = Link::parse(&code).unwrap();
        link.token[0] ^= 1;
        let worker = thread::spawn(move || host.serve(&src, &Progress::default()));
        assert!(join(link, &dst, &Progress::default()).is_err());
        assert!(!dst.exists());
        let accepted = dir.path().join("authorized.epub");
        join(Link::parse(&code).unwrap(), &accepted, &Progress::default()).unwrap();
        worker.join().unwrap().unwrap();
        assert_eq!(std::fs::read(accepted).unwrap(), [1, 2]);
        let mut truncated = io::Cursor::new(vec![0, 0, 0, 5, 1, 2]);
        assert!(receive_file(&mut truncated, &dst, &Progress::default()).is_err());
        assert!(!dst.exists());
    }
}
