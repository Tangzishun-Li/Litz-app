use super::package::{self, Original, Ticket};
use super::transport::{Api, BLOCK};
use super::{digest, hex_id, now, Book, Cache, Cancel, E_DENIED, E_INVALID};
use base64::{engine::general_purpose::STANDARD, Engine};
use ring::{agreement, rand::SystemRandom};
use serde::Deserialize;
use serde_json::json;
use sha2::{Digest, Sha256};
use std::{
    fs::File,
    io::{Read, Seek, Write},
    sync::atomic::{AtomicUsize, Ordering},
};

const STORAGE: &str = "无法保存原件，请检查磁盘空间后重新申请";

#[derive(Deserialize, Clone, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub(super) struct Registration {
    pub v: u8,
    pub device: String,
    pub session: String,
    pub public: String,
    pub expires: i64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct List {
    v: u8,
    device: String,
    session: String,
    public: String,
    expires: i64,
    books: Vec<Ticket>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Receipt {
    v: u8,
    session: String,
    blob: String,
}

pub(super) struct Transfer {
    pub registration: Registration,
    pub fingerprint: String,
    private: Option<agreement::EphemeralPrivateKey>,
    pub approved: Option<Original>,
    partial: Option<Partial>,
}

pub(super) struct Ready {
    pub dir: super::super::runtime::ReceivingDir,
    pub book: Book,
    pub expires: i64,
}

struct Partial {
    file: File,
    offset: usize,
    checked: Sha256,
}

impl Partial {
    fn new() -> Result<Self, String> {
        Ok(Self {
            file: tempfile::tempfile().map_err(|_| STORAGE)?,
            offset: 0,
            checked: Sha256::new(),
        })
    }

    fn append(&mut self, response: &[u8], size: usize, cancel: &Cancel) -> Result<(), String> {
        let expected = size.saturating_sub(self.offset).min(BLOCK);
        if expected == 0
            || response.len() != expected + 32
            || Sha256::digest(&response[32..])[..] != response[..32]
        {
            return Err(E_INVALID.into());
        }
        cancel.check()?;
        self.file.write_all(&response[32..]).map_err(|_| STORAGE)?;
        self.checked.update(&response[32..]);
        self.offset += expected;
        Ok(())
    }

    fn verify(&mut self, ticket: &Ticket, cancel: &Cancel) -> Result<(), String> {
        // Before requesting another block, recheck the interrupted file against
        // the in-memory digest of all previously verified bytes.
        if self.offset > ticket.size
            || (self.offset != ticket.size && self.offset % BLOCK != 0)
            || self.file.metadata().map_err(|_| STORAGE)?.len() != self.offset as u64
        {
            return Err(E_INVALID.into());
        }
        self.file.rewind().map_err(|_| STORAGE)?;
        let mut hash = Sha256::new();
        let mut buf = [0; 32768];
        loop {
            cancel.check()?;
            let count = self.file.read(&mut buf).map_err(|_| STORAGE)?;
            if count == 0 {
                break;
            }
            hash.update(&buf[..count]);
        }
        let digest = hash.finalize();
        if digest != self.checked.clone().finalize()
            || (self.offset == ticket.size && hex::encode(digest) != ticket.blob)
        {
            return Err(E_INVALID.into());
        }
        if self.offset == ticket.size {
            self.file.rewind().map_err(|_| STORAGE)?;
        }
        Ok(())
    }
}

impl Transfer {
    pub fn request(api: &impl Api, cancel: &Cancel) -> Result<Self, String> {
        let private =
            agreement::EphemeralPrivateKey::generate(&agreement::ECDH_P256, &SystemRandom::new())
                .map_err(|_| E_INVALID)?;
        let key = private.compute_public_key().map_err(|_| E_INVALID)?;
        let public = STANDARD.encode(key.as_ref());
        let raw = api.post("request", &json!({"v":1,"public":public}), cancel)?;
        let reg: Registration = serde_json::from_slice(&raw).map_err(|_| E_INVALID)?;
        let time = now();
        if reg.v != 1
            || reg.public != public
            || !hex_id(&reg.session, 32)
            || !hex_id(&reg.device, 16)
            || reg.expires <= time
            || reg.expires > time + 1800
        {
            return Err(E_INVALID.into());
        }
        Ok(Self {
            registration: reg,
            fingerprint: digest(key.as_ref())[..16].to_owned(),
            private: Some(private),
            approved: None,
            partial: None,
        })
    }

    fn check(&self, cancel: &Cancel) -> Result<(), String> {
        cancel.check()?;
        let time = now();
        if time >= self.registration.expires || self.registration.expires > time + 1800 {
            return Err(E_DENIED.into());
        }
        Ok(())
    }

    #[cfg(test)]
    pub(super) fn damage_partial(&mut self) {
        let file = &mut self.partial.as_mut().unwrap().file;
        file.rewind().unwrap();
        file.write_all(b"bad").unwrap();
    }

    pub fn refresh(&mut self, api: &impl Api, cancel: &Cancel) -> Result<(), String> {
        self.check(cancel)?;
        let reg = &self.registration;
        let raw = api.post("list", &json!({"v":1,"session":reg.session}), cancel)?;
        self.check(cancel)?;
        let reply: List = serde_json::from_slice(&raw).map_err(|_| E_INVALID)?;
        if reply.v != 1
            || reply.session != reg.session
            || reply.public != reg.public
            || reply.expires != reg.expires
            || reply.device != reg.device
            || reply.books.len() > 1
        {
            return Err(E_DENIED.into());
        }
        match (reply.books.into_iter().next(), &self.approved) {
            (None, None) => {}
            (Some(ticket), None) => {
                let private = self.private.take().ok_or(E_DENIED)?;
                self.approved = Some(package::open(private, reg, ticket)?);
            }
            (Some(ticket), Some(old)) if old.ticket == ticket => {}
            _ => return Err(E_DENIED.into()),
        }
        Ok(())
    }

    pub fn receive(
        &mut self,
        api: &impl Api,
        cache: &Cache,
        progress: &AtomicUsize,
        cancel: &Cancel,
    ) -> Result<Ready, String> {
        // Re-list before continuing after any interruption. A replacement ticket
        // can never inherit the already-checked bytes of another request.
        self.refresh(api, cancel)?;
        let original = self.approved.as_ref().ok_or(E_DENIED)?;
        let ticket = &original.ticket;
        let reg = &self.registration;
        if let Some(partial) = self.partial.as_mut() {
            partial.verify(ticket, cancel)?;
            self.check(cancel)?;
        } else {
            self.partial = Some(Partial::new()?);
        }
        let partial = self.partial.as_mut().ok_or(STORAGE)?;
        while partial.offset < ticket.size {
            cancel.check()?;
            if now() >= reg.expires {
                return Err(E_DENIED.into());
            }
            let raw = api.post(
                "chunk",
                &json!({
                    "v":1, "session":reg.session, "blob":ticket.blob, "index":partial.offset / BLOCK
                }),
                cancel,
            )?;
            if now() >= reg.expires {
                return Err(E_DENIED.into());
            }
            partial.append(&raw, ticket.size, cancel)?;
            progress.store(partial.offset, Ordering::Release);
        }
        partial.verify(ticket, cancel)?;
        let bytes = package::unpack(&mut partial.file, original, cancel)?;
        cancel.check()?;
        let (dir, staging) = cache.staging()?;
        // No server-provided filename or path is passed to the importer.
        let name = format!("{}.{}", original.hash, original.ext);
        let mut book =
            super::super::prepare(&staging, &name, &bytes, Some(&original.hash[..32]), cancel)?;
        drop(bytes);
        book.title = original.title.clone();
        self.check(cancel)?;
        let ack = api.post(
            "finish",
            &json!({
                "v":1, "session":reg.session, "blob":ticket.blob
            }),
            cancel,
        )?;
        let receipt: Receipt = serde_json::from_slice(&ack).map_err(|_| E_INVALID)?;
        self.check(cancel)?;
        if receipt.v != 1 || receipt.session != reg.session || receipt.blob != ticket.blob {
            return Err(E_DENIED.into());
        }
        Ok(Ready {
            dir,
            book,
            expires: reg.expires,
        })
    }
}
