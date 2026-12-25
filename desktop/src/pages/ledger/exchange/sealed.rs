use super::super::model::{require, Result};
use ring::{
    aead::{self, Aad, LessSafeKey, Nonce, UnboundKey},
    pbkdf2,
    rand::{SecureRandom, SystemRandom},
};
use std::num::NonZeroU32;
use zeroize::Zeroizing;

pub const BACKUP: &[u8] = b"LitzBeeDesktop1";
pub const SYNC: &[u8] = b"LitzBeeMirror1";
const FAILED: &str = "无法处理加密文件，请核对文件版本和密码。";

fn key(password: &str, salt: &[u8]) -> Result<LessSafeKey> {
    require(
        (12..=256).contains(&password.encode_utf16().count()),
        "请使用 12 至 256 位独立密码。",
    )?;
    let mut material = Zeroizing::new([0u8; 32]);
    pbkdf2::derive(
        pbkdf2::PBKDF2_HMAC_SHA256,
        NonZeroU32::new(600000).ok_or(FAILED)?,
        salt,
        password.as_bytes(),
        material.as_mut_slice(),
    );
    let key = UnboundKey::new(&aead::AES_256_GCM, material.as_slice()).map_err(|_| FAILED)?;
    Ok(LessSafeKey::new(key))
}

pub fn seal(prefix: &[u8], bytes: &[u8], password: &str) -> Result<Vec<u8>> {
    let rng = SystemRandom::new();
    let (mut salt, mut nonce) = ([0; 16], [0; 12]);
    rng.fill(&mut salt).map_err(|_| FAILED)?;
    rng.fill(&mut nonce).map_err(|_| FAILED)?;
    let mut payload = bytes.to_vec();
    key(password, &salt)?
        .seal_in_place_append_tag(
            Nonce::assume_unique_for_key(nonce),
            Aad::from(prefix),
            &mut payload,
        )
        .map_err(|_| FAILED)?;
    Ok([prefix, &salt, &nonce, &payload].concat())
}

pub fn open(prefix: &[u8], bytes: &[u8], password: &str) -> Result<Zeroizing<Vec<u8>>> {
    let raw = bytes.strip_prefix(prefix).ok_or(FAILED)?;
    require(raw.len() >= 44, FAILED)?;
    let nonce = raw[16..28].try_into().map_err(|_| FAILED)?;
    let mut payload = Zeroizing::new(raw[28..].to_vec());
    let size = key(password, &raw[..16])?
        .open_in_place(
            Nonce::assume_unique_for_key(nonce),
            Aad::from(prefix),
            payload.as_mut_slice(),
        )
        .map_err(|_| FAILED)?
        .len();
    payload.truncate(size);
    Ok(payload)
}
