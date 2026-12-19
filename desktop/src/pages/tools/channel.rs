use super::{pinned, protocol::*};
use rustls::{pki_types::ServerName, ClientConnection, StreamOwned};
use std::{
    io::{self, Read, Write},
    net::{IpAddr, Shutdown, SocketAddr, TcpStream},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use zeroize::Zeroizing;

const LOST: &str = "无法读取状态，请检查两端的 Tailscale 和电脑助手。";
const CERT: &str = "无法验证电脑证书、地址或连接，未发送凭据。";

// Cancel both the current socket and any future second step of a toggle.
// A write already delivered to the PC cannot be recalled.
#[derive(Clone, Default)]
pub(super) struct Guard(Arc<Mutex<State>>);
#[derive(Default)]
struct State {
    stopped: bool,
    socket: Option<TcpStream>,
}

impl Guard {
    pub fn cancel(&self) {
        if let Ok(mut state) = self.0.lock() {
            state.stopped = true;
            if let Some(sock) = state.socket.take() {
                let _ = sock.shutdown(Shutdown::Both);
            }
        }
    }
    pub fn check(&self) -> Result<()> {
        if self.0.lock().map_err(|_| CANCELLED)?.stopped {
            Err(CANCELLED)
        } else {
            Ok(())
        }
    }
    fn attach(&self, sock: &TcpStream) -> Result<()> {
        let mut state = self.0.lock().map_err(|_| CANCELLED)?;
        if state.stopped {
            return Err(CANCELLED);
        }
        state.socket = Some(sock.try_clone().map_err(|_| LOST)?);
        Ok(())
    }
}

struct Socket {
    tcp: TcpStream,
    until: Instant,
}
impl Socket {
    fn left(&self) -> io::Result<Duration> {
        self.until
            .checked_duration_since(Instant::now())
            .filter(|d| !d.is_zero())
            .ok_or(io::ErrorKind::TimedOut.into())
    }
}
impl Read for Socket {
    fn read(&mut self, data: &mut [u8]) -> io::Result<usize> {
        self.tcp.set_read_timeout(Some(self.left()?))?;
        self.tcp.read(data)
    }
}
impl Write for Socket {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        self.tcp.set_write_timeout(Some(self.left()?))?;
        self.tcp.write(data)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.tcp.flush()
    }
}

pub(super) fn exchange(link: &Link, cmd: Command, guard: &Guard) -> Result<Status> {
    guard.check()?;
    let until = Instant::now() + Duration::from_secs(if cmd == Command::Status { 4 } else { 12 });
    let address = SocketAddr::new(IpAddr::V4(link.ip), PORT);
    let tcp = TcpStream::connect_timeout(&address, Duration::from_secs(4)).map_err(|_| LOST)?;
    exchange_on(tcp, until, link, cmd, guard)
}

pub(super) fn exchange_on(
    tcp: TcpStream,
    until: Instant,
    link: &Link,
    cmd: Command,
    guard: &Guard,
) -> Result<Status> {
    guard.attach(&tcp)?;
    let mut digest = [0; 32];
    hex::decode_to_slice(&link.fingerprint, &mut digest).map_err(|_| CERT)?;
    let config = pinned(link.ip, digest)?;
    let name = ServerName::IpAddress(IpAddr::V4(link.ip).into());
    let mut tls = ClientConnection::new(Arc::new(config), name).map_err(|_| CERT)?;
    let mut socket = Socket { tcp, until };
    while tls.is_handshaking() {
        guard.check()?;
        tls.complete_io(&mut socket).map_err(|_| CERT)?;
    }
    let mut stream = StreamOwned::new(tls, socket);
    let lost = if cmd == Command::Status {
        LOST
    } else {
        UNKNOWN
    };
    guard.check()?;
    // Only send after peer verification, once, without redirects or retries.
    let request = Zeroizing::new(link.request(cmd));
    stream
        .write_all(request.as_bytes())
        .and_then(|_| stream.flush())
        .map_err(|_| lost)?;
    let mut buffer = [0u8; 10240];
    let mut len = 0;
    loop {
        guard.check()?;
        let n = stream.read(&mut buffer[len..]).map_err(|_| lost)?;
        if n == 0 {
            return Err(lost);
        }
        len += n;
        match response(&buffer[..len], cmd) {
            Ok(Some(status)) => return Ok(status),
            Ok(None) => continue,
            Err(INVALID) if cmd != Command::Status => return Err(UNKNOWN),
            Err(other) => return Err(other),
        }
    }
}
