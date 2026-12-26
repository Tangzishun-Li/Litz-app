//! Offline text extraction from unencrypted BOOKMOBI databases.
//! Adapted for Rust from the record layouts and decompression routines in
//! foliate-js mobi.js, rev 78914aef4466eb960965702401634c2cb348e9b1.
//! Copyright (c) 2022 John Factotum. MIT, see app/src/main/assets/licenses/Foliate-js-MIT.txt.
mod codec;
mod sections;
#[cfg(test)]
mod tests;

use super::{
    content::{Document, FILE_LIMIT, TEXT_LIMIT},
    markup,
    text::Profile,
};
use encoding_rs::{Encoding, UTF_8, WINDOWS_1252};
type Result<T> = std::result::Result<T, &'static str>;
const BROKEN: &str = "电子书的记录不完整或格式异常，请换一份完整的原书";
const LIMIT: &str = "电子书正文或索引过大，请尝试分卷或 EPUB 版本";

fn block(src: &[u8], offset: usize, len: usize) -> Result<&[u8]> {
    src.get(offset..)
        .and_then(|data| data.get(..len))
        .ok_or(BROKEN)
}
fn short(src: &[u8], offset: usize) -> Result<usize> {
    Ok(u16::from_be_bytes(block(src, offset, 2)?.try_into().unwrap()) as usize)
}
fn number(src: &[u8], offset: usize) -> Result<usize> {
    Ok(u32::from_be_bytes(block(src, offset, 4)?.try_into().unwrap()) as usize)
}

struct Records<'a>(Vec<&'a [u8]>);
impl<'a> Records<'a> {
    fn open(src: &'a [u8]) -> Result<Self> {
        if src.len() > FILE_LIMIT || src.get(60..68) != Some(b"BOOKMOBI") {
            return Err("请选择 MOBI、AZW 或 AZW3 格式的文字书");
        }
        let n = short(src, 76)?;
        if n < 2 {
            return Err(BROKEN);
        }
        let table = block(src, 78, 8 * n)?;
        let mut offsets = Vec::with_capacity(n + 1);
        for row in table.chunks_exact(8) {
            let at = number(row, 0)?;
            if at < 78 + table.len() || at >= src.len() || offsets.last().is_some_and(|x| *x >= at)
            {
                return Err(BROKEN);
            }
            offsets.push(at);
        }
        offsets.push(src.len());
        Ok(Self(offsets.windows(2).map(|w| &src[w[0]..w[1]]).collect()))
    }
    fn get(&self, i: usize) -> Result<&'a [u8]> {
        self.0.get(i).copied().ok_or(BROKEN)
    }
}

struct Header<'a> {
    raw: &'a [u8],
    codec: &'static Encoding,
    version: usize,
    count: usize,
    total: usize,
    flags: usize,
    title: String,
    author: String,
}

impl<'a> Header<'a> {
    fn parse(db: &Records<'a>) -> Result<Self> {
        let raw = db.get(0)?;
        if short(raw, 12)? != 0 {
            return Err("此书有内容保护，请导入未加密版本");
        }
        let end = 16 + number(raw, 20)?;
        if block(raw, 16, 4)? != b"MOBI" || end < 92 || end > raw.len() {
            return Err(BROKEN);
        }
        let fixed = &raw[..end];
        let count = short(raw, 8)?;
        let total = number(raw, 4)?;
        if total > TEXT_LIMIT || count > 16384 {
            return Err(LIMIT);
        }
        if total == 0 || count == 0 || count >= db.0.len() {
            return Err(BROKEN);
        }
        let codec = match number(raw, 28)? {
            65001 => UTF_8,
            1252 => WINDOWS_1252,
            _ => return Err("暂不支持这本书的文字编码，请尝试 EPUB 版本"),
        };
        let version = number(raw, 36)?;
        let flags = if end >= 244 { number(raw, 240)? } else { 0 };
        let label = |s: &[u8]| -> String {
            codec
                .decode_without_bom_handling(&s[..s.len().min(2048)])
                .0
                .trim_matches(['\0', ' '])
                .chars()
                .filter(|c| !c.is_control())
                .take(220)
                .collect()
        };
        let mut title = label(block(raw, number(raw, 84)?, number(raw, 88)?)?);
        let mut author = String::new();
        if end >= 132 && number(raw, 128)? & 64 != 0 {
            let extra = &raw[end..];
            if block(extra, 0, 4)? != b"EXTH" {
                return Err(BROKEN);
            }
            let mut items = block(extra, 0, number(extra, 4)?)?
                .get(12..)
                .ok_or(BROKEN)?;
            let n = number(extra, 8)?;
            if n > 4096 {
                return Err(LIMIT);
            }
            for _ in 0..n {
                let size = number(items, 4)?;
                let data = block(items, 0, size)?.get(8..).ok_or(BROKEN)?;
                match number(items, 0)? {
                    100 if author.is_empty() => author = label(data),
                    503 if !data.is_empty() => title = label(data),
                    _ => {}
                }
                items = &items[size..];
            }
        }
        Ok(Self {
            raw: fixed,
            codec,
            version,
            count,
            total,
            flags,
            title,
            author,
        })
    }

    fn text(&self, db: &Records) -> Result<Vec<u8>> {
        let compression = short(self.raw, 0)?;
        let huff = match compression {
            1 | 2 => None,
            17480 => Some(codec::Dictionary::load(db, self.raw)?),
            _ => return Err("暂不支持这本书的压缩方式，请尝试 EPUB 版本"),
        };
        let mut data = Vec::with_capacity(self.total);
        let mut budget = TEXT_LIMIT * 3;
        for i in 1..=self.count {
            let input = codec::body(db.get(i)?, self.flags)?;
            let remaining = self.total - data.len();
            if remaining == 0 || input.len() > 128 * 1024 {
                return Err(BROKEN);
            }
            let cap = remaining.min(65536);
            if let Some(dictionary) = &huff {
                dictionary.decode(input, &mut data, cap, &mut budget)?;
            } else if compression == 2 {
                codec::palm(input, &mut data, cap)?;
            } else {
                if input.len() > cap {
                    return Err(BROKEN);
                }
                data.extend_from_slice(input);
            }
        }
        if data.len() != self.total {
            return Err(BROKEN);
        }
        Ok(data)
    }
}

pub(super) fn read(src: &[u8]) -> std::result::Result<Document, String> {
    let db = Records::open(src)?;
    let header = Header::parse(&db)?;
    let raw = header.text(&db)?;
    let mut body = String::new();
    let mut remaining_tags = 300_000usize;
    let mut add = |bytes: &[u8]| -> Result<()> {
        if bytes.len() > 12 * 1024 * 1024 {
            return Err(LIMIT);
        }
        remaining_tags = remaining_tags
            .checked_sub(bytes.iter().filter(|b| **b == b'<').count())
            .ok_or(LIMIT)?;
        let html = header
            .codec
            .decode_without_bom_handling_and_without_replacement(bytes)
            .ok_or("文字数据损坏，无法完整读取")?;
        let page = markup::parse(html.trim_matches('\0'), false);
        for line in page.lines {
            if body.len() + line.len() + 1 > TEXT_LIMIT * 2 {
                return Err(LIMIT);
            }
            body.push_str(&line);
            body.push('\n');
        }
        Ok(())
    };
    if header.version >= 8 {
        sections::visit(&db, header.raw, &raw, &mut add)?;
    } else {
        add(&raw)?;
    }
    if body.trim().is_empty() {
        return Err("没有可阅读的文字，请使用文字版或导入图册".into());
    }
    let mut doc = Profile::default().divide(&body, false, &Default::default())?;
    doc.title = header.title;
    doc.author = header.author;
    Ok(doc)
}
