//! A v2 desktop credential stays on the fixed same-origin books endpoint.
//! It is never offered to the separate encrypted sync space or to a book URL.
use super::{digest, Cancel, Store, E_DENIED, E_INVALID, E_OFFLINE, E_OLD};
use reqwest::{blocking::Client, header, redirect::Policy};
use serde::Deserialize;
use serde_json::Value;
use std::{io::Read, time::Duration};
use zeroize::Zeroizing;

pub(super) const BLOCK: usize = 512 * 1024;

#[derive(Deserialize)]
enum Credential {
    Read { origin: String, token: String },
}

pub(super) struct Access {
    pub identity: String,
    origin: String,
    token: Zeroizing<String>,
}

pub(super) fn access(store: &Store) -> Option<Access> {
    if !store.enabled("books") || !store.enabled("devices") {
        return None;
    }
    // read_origin performs the desktop's canonical HTTPS and read-token checks.
    let checked = crate::pages::devices::read_origin(store)?;
    let raw = Zeroizing::new(store.secret("devices.read.v1")?);
    let Credential::Read { origin, token } = serde_json::from_str(raw.as_str()).ok()?;
    let token = Zeroizing::new(token);
    if origin != checked {
        return None;
    }
    Some(Access {
        identity: digest(raw.as_bytes()),
        origin,
        token,
    })
}

pub(super) trait Api {
    fn post(&self, action: &str, body: &Value, cancel: &Cancel) -> Result<Vec<u8>, String>;
}

pub(super) struct Gateway {
    access: Access,
    client: Client,
}

impl Gateway {
    pub fn new(access: Access) -> Result<Self, String> {
        let client = Client::builder()
            .no_proxy()
            .https_only(true)
            .redirect(Policy::none())
            .http1_only()
            .connect_timeout(Duration::from_secs(6))
            .timeout(Duration::from_secs(20))
            .build()
            .map_err(|_| E_OFFLINE)?;
        Ok(Self { client, access })
    }
}

pub(super) fn status(code: u16, action: &str) -> Result<(), String> {
    match code {
        200 => Ok(()),
        404 | 405 => Err(E_OLD.into()),
        401 if action == "request" => Err("请核对电脑配对或升级书库服务，原有同步仍可使用".into()),
        401 | 403 | 409 => Err(E_DENIED.into()),
        408 | 429 | 500..=599 => Err(E_OFFLINE.into()),
        _ => Err(E_INVALID.into()),
    }
}

impl Api for Gateway {
    fn post(&self, action: &str, body: &Value, cancel: &Cancel) -> Result<Vec<u8>, String> {
        cancel.check()?;
        let response = self
            .client
            .post(format!(
                "{}/pulse-edge/desktop/books/{action}",
                self.access.origin
            ))
            .bearer_auth(self.access.token.as_str())
            .header(header::ACCEPT_ENCODING, "identity")
            .header(header::CACHE_CONTROL, "no-store")
            .json(body)
            .send()
            .map_err(|_| E_OFFLINE)?;
        cancel.check()?;
        status(response.status().as_u16(), action)?;
        let (limit, mime) = if action == "chunk" {
            (BLOCK + 32, "application/octet-stream")
        } else {
            (8192, "application/json")
        };
        if response.content_length().is_some_and(|n| n > limit as u64)
            || response
                .headers()
                .get(header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .and_then(|v| v.split(';').next())
                != Some(mime)
        {
            return Err(E_INVALID.into());
        }
        let mut data = Vec::new();
        let mut stream = response.take(limit as u64 + 1);
        let mut buffer = [0; 16384];
        loop {
            cancel.check()?;
            let n = stream.read(&mut buffer).map_err(|_| E_OFFLINE)?;
            if n == 0 {
                break;
            }
            data.extend_from_slice(&buffer[..n]);
            if data.len() > limit {
                return Err(E_INVALID.into());
            }
        }
        cancel.check()?;
        Ok(data)
    }
}
