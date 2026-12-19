//! PC1 has four requests. No caller-supplied URL, headers, path or arguments.
use serde::Deserialize;
use std::{collections::BTreeMap, net::Ipv4Addr};
pub(super) type Result<T> = std::result::Result<T, &'static str>;
pub(super) const PORT: u16 = 47126;
pub(super) const INVALID: &str = "电脑回复无法识别，请核对助手版本。";
pub(super) const UNKNOWN: &str = "操作结果未确认，未重发。请先查询状态。";
pub(super) const CANCELLED: &str = "请求已取消。已发送的操作仍有可能完成，请重新查询。";
const BAD: &str = "请粘贴电脑助手为本机单独生成的 PC1 连接串。";

// Do not derive Debug or Serialize. Only the secret store receives the original.
pub(super) struct Link {
    pub ip: Ipv4Addr,
    pub fingerprint: String,
    token: zeroize::Zeroizing<String>,
}

impl Link {
    pub fn parse(raw: &str) -> Result<Self> {
        if !raw.is_ascii() || raw.len() > 192 {
            return Err(BAD);
        }
        let fields: Vec<_> = raw.trim().split('|').collect();
        let ["LITZPC1", address, "47126", fingerprint, token] = fields.as_slice() else {
            return Err(BAD);
        };
        let ip = address.parse::<Ipv4Addr>().map_err(|_| BAD)?;
        let [a, b, _, _] = ip.octets();
        let valid_hex = |s: &str| {
            s.len() == 64
                && s.bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        };
        if a != 100
            || !(64..=127).contains(&b)
            || ip.to_string() != *address
            || !valid_hex(fingerprint)
            || !valid_hex(token)
        {
            return Err(BAD);
        }
        Ok(Self {
            ip,
            fingerprint: fingerprint.to_string(),
            token: zeroize::Zeroizing::new(token.to_string()),
        })
    }

    pub(super) fn request(&self, command: Command) -> String {
        let path = match command {
            Command::Status => "/v1/status",
            Command::Start => "/v1/rustdesk/start",
            Command::System => "/v1/bettbox/system",
            Command::Tun => "/v1/bettbox/tun",
        };
        let (method, body) = if command == Command::Status {
            ("GET", "")
        } else {
            ("POST", "Content-Length: 0\r\n")
        };
        format!("{method} {path} HTTP/1.1\r\nHost: {}:{PORT}\r\nAuthorization: Bearer {}\r\nAccept: application/json\r\nAccept-Encoding: identity\r\n{body}Connection: close\r\n\r\n", self.ip, self.token.as_str())
    }
}

#[derive(Copy, Clone, PartialEq, Debug)]
pub(super) enum Command {
    Status,
    Start,
    System,
    Tun,
}
#[derive(Copy, Clone, PartialEq, Debug, Deserialize)]
#[serde(rename_all = "lowercase")]
pub(super) enum Service {
    Running,
    Stopped,
    Disabled,
    Missing,
    Unknown,
}
#[derive(Copy, Clone, PartialEq, Debug, Deserialize)]
#[serde(rename_all = "lowercase")]
pub(super) enum Mode {
    System,
    Tun,
    Unknown,
}
#[derive(Copy, Clone, PartialEq, Debug)]
pub(super) struct Status {
    pub service: Service,
    pub mode: Mode,
    pub already: bool,
}

impl Status {
    pub fn next(self) -> Result<Command> {
        match self.mode {
            Mode::Tun => Ok(Command::System),
            Mode::System => Ok(Command::Tun),
            Mode::Unknown => Err("未识别当前模式，未执行切换。可直接选择目标模式。"),
        }
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Reply {
    v: u8,
    code: String,
    #[serde(default, deserialize_with = "non_null")]
    rustdesk: Option<Service>,
    #[serde(default, deserialize_with = "non_null")]
    mode: Option<Mode>,
}

fn non_null<'de, T: Deserialize<'de>, D: serde::Deserializer<'de>>(
    d: D,
) -> std::result::Result<Option<T>, D::Error> {
    let text = String::deserialize(d)?;
    T::deserialize(serde::de::value::StringDeserializer::<D::Error>::new(text)).map(Some)
}

fn decode(body: &[u8], http: u16, cmd: Command) -> Result<Status> {
    if body.iter().find(|b| !b.is_ascii_whitespace()) != Some(&b'{') {
        return Err(INVALID);
    }
    let r: Reply = serde_json::from_slice(body).map_err(|_| INVALID)?;
    if r.v != 1 {
        return Err(INVALID);
    }
    let pair = (http, r.code.as_str());
    if cmd == Command::Start
        && r.mode.is_some()
        && matches!(pair, (503, "unavailable") | (502, "failed"))
    {
        match r.rustdesk {
            Some(Service::Missing) => return Err("服务未登记，请先在电脑端安装 RustDesk 服务。"),
            Some(Service::Disabled) => return Err("服务已禁用，请在 Windows 服务中启用。"),
            _ => {}
        }
    }
    match pair {
        (200, "ok" | "already") => {}
        (401, "unauthorized") => return Err("授权已失效，请在电脑助手核对授权。"),
        (403, "denied") => return Err("电脑拒绝操作，请检查本机的授权范围。"),
        (409, "busy") => return Err("电脑正在处理其他操作，请稍后刷新。"),
        (409, "rolled_back") => return Err("电脑已回退，请刷新当前模式。"),
        (503, "unavailable") | (502, "failed") if cmd == Command::Start => {
            return Err("启动未确认，请查状态。")
        }
        (503, "unavailable") => return Err("服务暂时不可用。"),
        (502, "failed") if matches!(cmd, Command::System | Command::Tun) => {
            return Err("模式未确认，请先刷新。")
        }
        (502, "failed") => return Err("电脑未能完成操作。"),
        (504, "timeout") if cmd == Command::Status => return Err("查询超时，请检查电脑助手。"),
        (504, "timeout") => return Err(UNKNOWN),
        _ => return Err(INVALID),
    }
    let service = r.rustdesk.ok_or(INVALID)?;
    let mode = r.mode.ok_or(INVALID)?;
    match cmd {
        Command::Start if service != Service::Running => Err(UNKNOWN),
        Command::System if mode != Mode::System => Err(UNKNOWN),
        Command::Tun if mode != Mode::Tun => Err(UNKNOWN),
        _ => Ok(Status {
            service,
            mode,
            already: r.code == "already",
        }),
    }
}

/// As in the Mac helper client, accept exactly one bounded, uncompressed,
/// fixed-length response. Require a complete body even for error diagnoses.
pub(super) fn response(buf: &[u8], cmd: Command) -> Result<Option<Status>> {
    if buf.len() > 10240 {
        return Err(INVALID);
    }
    let Some(end) = buf.windows(4).position(|b| b == b"\r\n\r\n") else {
        return if buf.len() < 8192 {
            Ok(None)
        } else {
            Err(INVALID)
        };
    };
    if end + 4 > 8192 || !buf[..end].is_ascii() {
        return Err(INVALID);
    }
    let mut lines = std::str::from_utf8(&buf[..end])
        .map_err(|_| INVALID)?
        .split("\r\n");
    let mut first = lines.next().ok_or(INVALID)?.split(' ');
    if first.next() != Some("HTTP/1.1") {
        return Err(INVALID);
    }
    let code = first
        .next()
        .filter(|v| v.len() == 3 && v.bytes().all(|b| b.is_ascii_digit()))
        .ok_or(INVALID)?;
    let http = code.parse::<u16>().map_err(|_| INVALID)?;
    let mut fields = BTreeMap::new();
    for line in lines {
        let (name, value) = line.split_once(':').ok_or(INVALID)?;
        if name.is_empty()
            || !name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
            || value.bytes().any(|b| b.is_ascii_control() && b != b'\t')
            || fields
                .insert(name.to_ascii_lowercase(), value.trim().to_ascii_lowercase())
                .is_some()
        {
            return Err(INVALID);
        }
    }
    let length = fields.get("content-length").ok_or(INVALID)?;
    let n = length.parse::<usize>().map_err(|_| INVALID)?;
    if !(1..=2048).contains(&n)
        || &n.to_string() != length
        || [
            "transfer-encoding",
            "content-encoding",
            "location",
            "upgrade",
        ]
        .iter()
        .any(|s| fields.contains_key(*s))
        || fields.get("connection").map(String::as_str) != Some("close")
        || fields
            .get("content-type")
            .and_then(|v| v.split(';').next())
            .map(str::trim)
            != Some("application/json")
    {
        return Err(INVALID);
    }
    let body = &buf[end + 4..];
    if body.len() > n {
        return Err(INVALID);
    }
    if body.len() < n {
        return Ok(None);
    }
    decode(body, http, cmd).map(Some)
}
