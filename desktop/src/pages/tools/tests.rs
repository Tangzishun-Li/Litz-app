use super::*;
#[cfg(windows)]
#[test]
fn returning_to_host_preserves_pairing_and_drops_remote_intent() {
    let mut page = Tools::default();
    page.host.local = false;
    page.target = Some("synthetic".into());
    page.input = "sample".into();
    page.pending = Some(Action::Tun);
    page.allow_start = true;
    page.allow_mode = true;
    page.open_host();
    assert!(page.host.local && page.input.is_empty() && page.pending.is_none());
    assert!(!page.allow_start && !page.allow_mode);
    assert_eq!(page.target.as_deref(), Some("synthetic"));
}
use rustls::{pki_types::PrivatePkcs8KeyDer, ServerConfig, ServerConnection, StreamOwned};
use sha2::{Digest, Sha256};
use std::{
    io::{Read, Write},
    net::{Ipv4Addr, TcpListener, TcpStream},
    sync::Arc,
    time::Instant,
};

const GOOD: &str = r#"{"v":1,"code":"ok","rustdesk":"stopped","mode":"tun"}"#;

fn packet(code: u16, body: &str, more: &str) -> String {
    format!("HTTP/1.1 {code} Result\r\nConnection: close\r\nContent-Type: application/json; charset=utf-8\r\n{more}Content-Length: {}\r\n\r\n{body}",body.len())
}

fn synthetic(host: &str, pin: &str) -> String {
    format!("LITZPC1|{host}|47126|{pin}|{}", "a".repeat(64))
}

#[test]
fn accepts_only_pc1_canonical_private_targets() {
    let hash = "b".repeat(64);
    for addr in [
        "127.0.0.1",
        "100.63.0.3",
        "100.128.0.0",
        "100.64.02.2",
        "100.64.2.256",
        "localhost",
        "100.64.1.1\n",
    ] {
        assert!(Link::parse(&synthetic(addr, &hash)).is_err());
    }
    let raw = synthetic("100.64.2.3", &hash);
    assert!(Link::parse(&raw.replace("47126", "443")).is_err());
    assert!(Link::parse(&raw.to_uppercase()).is_err());
    let link = Link::parse(&raw).unwrap();
    assert!(link
        .request(Command::Status)
        .starts_with("GET /v1/status HTTP/1.1\r\n"));
    assert!(link
        .request(Command::Tun)
        .starts_with("POST /v1/bettbox/tun HTTP/1.1\r\n"));
}

#[test]
fn strictly_framed_and_confirmed_replies_only() {
    let good = packet(200, GOOD, "");
    for i in 0..good.len() {
        assert_eq!(response(&good.as_bytes()[..i], Command::Status), Ok(None));
    }
    assert_eq!(
        response(good.as_bytes(), Command::Tun)
            .unwrap()
            .unwrap()
            .mode,
        Mode::Tun
    );
    assert!(response(good.as_bytes(), Command::Start).is_err());
    assert!(response(good.as_bytes(), Command::System).is_err());
    for header in [
        "Location: /elsewhere\r\n",
        "Content-Length: 4\r\n",
        "Transfer-Encoding: chunked\r\n",
        "Content-Encoding: gzip\r\n",
    ] {
        assert!(response(packet(200, GOOD, header).as_bytes(), Command::Status).is_err());
    }
    for bad in [
        good.replace("\"v\":1", "\"v\":1,\"v\":1"),
        good.replace("\"v\":1", "\"v\":2"),
        good.replace("200", "301"),
        good + "!",
    ] {
        assert!(response(bad.as_bytes(), Command::Status).is_err());
    }
    let failure = packet(
        503,
        &GOOD
            .replace("ok", "unavailable")
            .replace("stopped", "disabled"),
        "",
    );
    assert!(response(failure.as_bytes(), Command::Start)
        .unwrap_err()
        .contains("禁用"));
    assert!(!response(failure.as_bytes(), Command::Tun)
        .unwrap_err()
        .contains("禁用"));
    assert!(response(
        packet(502, r#"{"v":1,"code":"failed"}"#, "").as_bytes(),
        Command::Start
    )
    .unwrap_err()
    .contains("未确认"));
}

#[test]
fn conditional_switch_queries_first_no_retry_or_blind_toggle() {
    let mut sent = Vec::new();
    let query = Status {
        service: Service::Stopped,
        mode: Mode::System,
        already: false,
    };
    Action::Pair
        .perform(|cmd| {
            sent.push(cmd);
            Ok(query)
        })
        .unwrap();
    assert_eq!(sent, [Command::Status]);
    assert!(!Action::Start.permitted(false, true));
    assert!(!Action::Toggle.permitted(true, false));
    sent.clear();
    assert!(Action::Toggle
        .perform(|cmd| {
            sent.push(cmd);
            Ok(Status {
                mode: Mode::Unknown,
                ..query
            })
        })
        .is_err());
    assert_eq!(sent, [Command::Status]);
    sent.clear();
    assert!(Action::Toggle
        .perform(|cmd| {
            sent.push(cmd);
            if cmd == Command::Status {
                Ok(query)
            } else {
                Err(UNKNOWN)
            }
        })
        .is_err());
    assert_eq!(sent, [Command::Status, Command::Tun]);
    let guard = Guard::default();
    guard.cancel();
    assert_eq!(guard.check(), Err(CANCELLED));
}

// The socket goes only to an ephemeral loopback listener. The certificate and
// PC1 identity use a separate synthetic address so real DNS is never involved.
fn handshake(san: &str, correct_pin: bool, expired: bool) -> (bool, bool) {
    let key = rcgen::KeyPair::generate().unwrap();
    let mut params = rcgen::CertificateParams::new(vec![san.to_owned()]).unwrap();
    if expired {
        params.not_after = rcgen::date_time_ymd(2001, 1, 1);
    }
    let cert = params.self_signed(&key).unwrap();
    let hash = if correct_pin {
        hex::encode(Sha256::digest(cert.der().as_ref()))
    } else {
        "e".repeat(64)
    };
    let link = Link::parse(&synthetic("100.64.1.2", &hash)).unwrap();
    let cfg =
        ServerConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(
                vec![cert.der().clone()],
                PrivatePkcs8KeyDer::from(key.serialize_der()).into(),
            )
            .unwrap();
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let sock = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
    let server = thread::spawn(move || {
        let (socket, _) = listener.accept().unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(3)))
            .unwrap();
        let mut tls = StreamOwned::new(ServerConnection::new(Arc::new(cfg)).unwrap(), socket);
        let mut buf = [0u8; 1024];
        let mut count = 0;
        while !buf[..count].ends_with(b"\r\n\r\n") {
            match tls.read(&mut buf[count..]) {
                Ok(n) if n > 0 => count += n,
                _ => return count > 0,
            }
        }
        let req = std::str::from_utf8(&buf[..count]).unwrap();
        assert!(req.starts_with("GET /v1/status HTTP/1.1\r\n"));
        assert!(req.contains("Authorization: Bearer "));
        tls.write_all(packet(200, GOOD, "").as_bytes()).unwrap();
        tls.flush().unwrap();
        true
    });
    let result = channel::exchange_on(
        sock,
        Instant::now() + Duration::from_secs(4),
        &link,
        Command::Status,
        &Guard::default(),
    );
    (result.is_ok(), server.join().unwrap())
}

#[test]
fn pinned_tls_sends_credentials_only_to_valid_exact_leaf_and_ip() {
    assert_eq!(handshake("100.64.1.2", true, false), (true, true));
    assert_eq!(handshake("100.64.1.2", false, false), (false, false));
    assert_eq!(handshake("100.64.1.3", true, false), (false, false));
    assert_eq!(handshake("100.64.1.2", true, true), (false, false));
}

#[test]
fn malformed_mode_never_selects_toggle_target() {
    for bad in [
        r#"[1,"ok","running","system"]"#,
        r#"{"v":1,"code":"ok","rustdesk":"running","mode":{"tun":null}}"#,
        r#"{"v":1,"code":"ok","rustdesk":{"running":null},"mode":"system"}"#,
    ] {
        let mut requests = Vec::new();
        let result = Action::Toggle.perform(|cmd| {
            requests.push(cmd);
            response(packet(200, bad, "").as_bytes(), cmd)?.ok_or(INVALID)
        });
        assert_eq!(result, Err(INVALID));
        assert_eq!(requests, [Command::Status]);
    }
}
