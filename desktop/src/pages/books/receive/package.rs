//! Only the approved per-object key crosses the device boundary. The Android
//! archive has two ZIP layers: the authenticated segments contain an inner ZIP.
use super::{content, digest, hex_id, Cancel, Registration, E_INVALID};
use base64::{engine::general_purpose::STANDARD, Engine};
use ring::{aead, agreement, hkdf};
use serde::Deserialize;
use std::io::{Cursor, Read, Seek, SeekFrom};
use zeroize::{Zeroize, Zeroizing};
use zip::ZipArchive;

pub(super) const MAX_BLOB: usize = 130 * 1024 * 1024;
const SEGMENT: usize = 256 * 1024;

#[derive(Deserialize, Clone, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub(super) struct Ticket {
    pub blob: String,
    pub size: usize,
    pub peer: String,
    pub nonce: String,
    #[serde(rename = "box")]
    pub sealed: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Fields {
    key: String,
    hash: String,
    length: usize,
    ext: String,
    title: String,
}

impl Drop for Fields {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

pub(super) struct Original {
    pub ticket: Ticket,
    pub key: Zeroizing<[u8; 32]>,
    pub hash: String,
    pub length: usize,
    pub ext: String,
    pub title: String,
}

fn decode(s: &str, limit: usize) -> Result<Vec<u8>, String> {
    let bytes = STANDARD.decode(s).map_err(|_| E_INVALID)?;
    if bytes.len() > limit || STANDARD.encode(&bytes) != s {
        return Err(E_INVALID.into());
    }
    Ok(bytes)
}

fn aad(reg: &Registration, t: &Ticket) -> Vec<u8> {
    format!(
        "litz-desktop-book-v1\n{}\n{}\n{}\n{}\n{}\n{}\n{}",
        reg.device, reg.session, reg.expires, reg.public, t.peer, t.blob, t.size
    )
    .into_bytes()
}

fn wrapping_key(shared: &[u8], nonce: &[u8], info: &[u8]) -> Result<aead::LessSafeKey, String> {
    let salt = hkdf::Salt::new(hkdf::HKDF_SHA256, nonce);
    let material = salt.extract(shared);
    let mut key = Zeroizing::new([0u8; 32]);
    material
        .expand(&[info], hkdf::HKDF_SHA256)
        .map_err(|_| E_INVALID)?
        .fill(&mut key[..])
        .map_err(|_| E_INVALID)?;
    aes(&key[..])
}

fn aes(bytes: &[u8]) -> Result<aead::LessSafeKey, String> {
    aead::UnboundKey::new(&aead::AES_256_GCM, bytes)
        .map(aead::LessSafeKey::new)
        .map_err(|_| E_INVALID.into())
}

fn valid(fields: &Fields) -> bool {
    let limit = match fields.ext.as_str() {
        "md" | "markdown" | "txt" => 24 * 1024 * 1024,
        "htm" | "html" | "fb2" => 8 * 1024 * 1024,
        "cbz" | "epub" | "zip" => content::FILE_LIMIT,
        _ => return false,
    };
    hex_id(&fields.hash, 64)
        && (1..=limit).contains(&fields.length)
        && !fields.title.trim().is_empty()
        && fields.title.chars().count() <= 150
        && !fields.title.chars().any(|ch| {
            ch.is_control() || matches!(ch, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
        })
}

pub(super) fn open(
    private: agreement::EphemeralPrivateKey,
    reg: &Registration,
    ticket: Ticket,
) -> Result<Original, String> {
    if !hex_id(&ticket.blob, 64) || !(1..=MAX_BLOB).contains(&ticket.size) {
        return Err(E_INVALID.into());
    }
    let point = decode(&ticket.peer, 65)?;
    let iv = decode(&ticket.nonce, 12)?;
    let mut encrypted = Zeroizing::new(decode(&ticket.sealed, 2048)?);
    if point.len() != 65 || point[0] != 4 || encrypted.len() < 128 {
        return Err(E_INVALID.into());
    }
    let nonce = aead::Nonce::try_assume_unique_for_key(&iv).map_err(|_| E_INVALID)?;
    let info = aad(reg, &ticket);
    let peer = agreement::UnparsedPublicKey::new(&agreement::ECDH_P256, &point);
    let cipher =
        agreement::agree_ephemeral(private, &peer, |shared| wrapping_key(shared, &iv, &info))
            .map_err(|_| E_INVALID)??;
    let raw = cipher
        .open_in_place(nonce, aead::Aad::from(&info[..]), &mut encrypted[..])
        .map_err(|_| E_INVALID)?;
    let fields: Fields = serde_json::from_slice(raw).map_err(|_| E_INVALID)?;
    if !valid(&fields) {
        return Err(E_INVALID.into());
    }
    let mut key = Zeroizing::new([0u8; 32]);
    let bytes = Zeroizing::new(decode(&fields.key, 32)?);
    if bytes.len() != key.len() {
        return Err(E_INVALID.into());
    }
    key.copy_from_slice(&bytes);
    Ok(Original {
        ticket,
        key,
        hash: fields.hash.clone(),
        length: fields.length,
        ext: fields.ext.clone(),
        title: fields.title.clone(),
    })
}

// Reject multiple entries, archive comments, ZIP64/split archives and huge
// central directories before constructing the general-purpose ZIP reader.
fn single<R: Read + Seek>(mut stream: R) -> Result<ZipArchive<R>, String> {
    let mut end = [0u8; 22];
    let offset = stream.seek(SeekFrom::End(-22)).map_err(|_| E_INVALID)?;
    stream.read_exact(&mut end).map_err(|_| E_INVALID)?;
    let field = |i: usize| u32::from_le_bytes([end[i], end[i + 1], end[i + 2], end[i + 3]]) as u64;
    if &end[..12] != b"PK\x05\x06\0\0\0\0\x01\0\x01\0"
        || end[20..] != [0, 0]
        || field(12) > 4096
        || field(12) + field(16) != offset
    {
        return Err(E_INVALID.into());
    }
    stream.rewind().map_err(|_| E_INVALID)?;
    let zip = ZipArchive::new(stream).map_err(|_| E_INVALID)?;
    if zip.len() != 1 {
        return Err(E_INVALID.into());
    }
    Ok(zip)
}

fn exact(input: &mut impl Read, dest: &mut [u8]) -> Result<(), String> {
    input.read_exact(dest).map_err(|_| E_INVALID.into())
}

fn eof(input: &mut impl Read) -> Result<(), String> {
    if input.read(&mut [0]).map_err(|_| E_INVALID)? != 0 {
        return Err(E_INVALID.into());
    }
    Ok(())
}

fn segments(
    input: &mut impl Read,
    key: &[u8],
    cancel: &Cancel,
) -> Result<Zeroizing<Vec<u8>>, String> {
    let mut header = [0; 32];
    exact(input, &mut header)?;
    if &header[..8] != b"LITZBAK1" {
        return Err(E_INVALID.into());
    }
    let cipher = aes(key)?;
    let mut zip = Zeroizing::new(Vec::new());
    let mut buf = Zeroizing::new(vec![0; SEGMENT + 16]);
    for sequence in 0..4096u32 {
        cancel.check()?;
        let mut count = [0; 4];
        exact(input, &mut count)?;
        let len = u32::from_be_bytes(count) as usize;
        if len > SEGMENT || zip.len() + len > MAX_BLOB {
            return Err(E_INVALID.into());
        }
        let mut iv = [0; 12];
        iv[..8].copy_from_slice(&header[24..]);
        iv[8..].copy_from_slice(&sequence.to_be_bytes());
        let mut aad = [0; 40];
        aad[..32].copy_from_slice(&header);
        aad[32..36].copy_from_slice(&sequence.to_be_bytes());
        aad[36..].copy_from_slice(&count);
        let block = &mut buf[..len + 16];
        exact(input, block)?;
        let clear = cipher
            .open_in_place(
                aead::Nonce::assume_unique_for_key(iv),
                aead::Aad::from(&aad[..]),
                block,
            )
            .map_err(|_| E_INVALID)?;
        if len == 0 {
            eof(input)?;
            return Ok(zip);
        }
        zip.extend_from_slice(clear);
    }
    Err(E_INVALID.into())
}

pub(super) fn unpack(
    file: impl Read + Seek,
    book: &Original,
    cancel: &Cancel,
) -> Result<Zeroizing<Vec<u8>>, String> {
    let mut outer = single(file)?;
    let mut entry = outer.by_index(0).map_err(|_| E_INVALID)?;
    if entry.name_raw() != b"litz-v1.enc" || entry.size() > MAX_BLOB as u64 {
        return Err(E_INVALID.into());
    }
    let zipped = segments(&mut entry, &book.key[..], cancel)?;
    let mut inner = single(Cursor::new(&zipped[..]))?;
    let mut original = inner.by_index(0).map_err(|_| E_INVALID)?;
    if original.name_raw() != b"original" || original.size() != book.length as u64 {
        return Err(E_INVALID.into());
    }
    let mut bytes = Zeroizing::new(vec![0; book.length]);
    for part in bytes.chunks_mut(SEGMENT) {
        cancel.check()?;
        exact(&mut original, part)?;
    }
    eof(&mut original)?;
    if digest(&bytes) != book.hash {
        return Err(E_INVALID.into());
    }
    Ok(bytes)
}
