//! Reassemble KF8 skeletons and fragments before reducing them to plain paragraphs.
//! This reader does not load stylesheets, fonts, images, links or browser code.
use super::{block, number, short, Records, Result, BROKEN, LIMIT};

fn take<'a>(src: &mut &'a [u8], n: usize) -> Result<&'a [u8]> {
    let part = block(src, 0, n)?;
    *src = &src[n..];
    Ok(part)
}

fn variable(data: &mut &[u8]) -> Result<usize> {
    let mut value = 0;
    for _ in 0..4 {
        let byte = take(data, 1)?[0];
        value = (value << 7) + (byte & 127) as usize;
        if byte & 128 != 0 {
            return Ok(value);
        }
    }
    Err(BROKEN)
}

#[derive(Default)]
struct Row {
    insert: usize,
    fragments: usize,
    start: usize,
    len: usize,
}

fn entry(mut data: &[u8], controls: usize, tags: &[u8], fragment: bool) -> Result<Row> {
    let mut row = Row::default();
    let n = take(&mut data, 1)?[0] as usize;
    let label = take(&mut data, n)?;
    if fragment {
        row.insert = std::str::from_utf8(label)
            .ok()
            .and_then(|s| s.trim().parse().ok())
            .ok_or(BROKEN)?;
    }
    let flags = take(&mut data, controls)?;
    let mut groups = Vec::new();
    let mut group = 0;
    for tag in tags.chunks_exact(4) {
        let [id, arity, mask, end] = [tag[0], tag[1], tag[2], tag[3]];
        if end & 1 != 0 {
            group += 1;
            continue;
        }
        if mask == 0 || arity == 0 {
            return Err(BROKEN);
        }
        let active = *flags.get(group).ok_or(BROKEN)? & mask;
        if active == 0 {
            continue;
        }
        // The all-ones indicator stores a byte span before the tag values.
        let wide = active == mask && mask.count_ones() > 1;
        let count = if wide {
            variable(&mut data)?
        } else {
            (active >> mask.trailing_zeros()) as usize * arity as usize
        };
        if count > 4096 {
            return Err(LIMIT);
        }
        groups.push((id, wide, count));
    }
    for (id, wide, count) in groups {
        let mut field = if wide { take(&mut data, count)? } else { &[] };
        let mut j = 0;
        while if wide { !field.is_empty() } else { j < count } {
            let value = if wide {
                variable(&mut field)?
            } else {
                variable(&mut data)?
            };
            match (id, j) {
                (1, 0) => row.fragments = value,
                (6, 0) => row.start = value,
                (6, 1) => row.len = value,
                _ => {}
            }
            j += 1;
        }
    }
    Ok(row)
}

fn rows(db: &Records, idx: usize, fragment: bool) -> Result<Vec<Row>> {
    let header = db.get(idx)?;
    if block(header, 0, 4)? != b"INDX" {
        return Err(BROKEN);
    }
    let count = number(header, 24)?;
    let tags = header.get(number(header, 4)?..).ok_or(BROKEN)?;
    if block(tags, 0, 4)? != b"TAGX" {
        return Err(BROKEN);
    }
    let controls = number(tags, 8)?;
    let tags = block(tags, 0, number(tags, 4)?)?.get(12..).ok_or(BROKEN)?;
    if tags.len() > 512 || tags.len() % 4 != 0 || controls > 64 || count > 4096 {
        return Err(LIMIT);
    }
    let mut result = vec![];
    for k in 1..=count {
        let data = db.get(idx + k)?;
        let table = number(data, 20)?;
        let n = number(data, 24)?;
        if result.len() + n > 100000 {
            return Err(LIMIT);
        }
        if block(data, 0, 4)? != b"INDX" || block(data, table, 4)? != b"IDXT" {
            return Err(BROKEN);
        }
        let offsets = block(data, table + 4, 2 * n)?;
        for i in 0..n {
            let from = short(offsets, 2 * i)?;
            let to = if i + 1 == n {
                table
            } else {
                short(offsets, 2 * (i + 1))?
            };
            if to > table || to <= from || to - from > 16384 {
                return Err(BROKEN);
            }
            result.push(entry(&data[from..to], controls, tags, fragment)?);
        }
    }
    Ok(result)
}

pub(super) fn visit(
    db: &Records,
    header: &[u8],
    raw: &[u8],
    mut add: impl FnMut(&[u8]) -> Result<()>,
) -> Result<()> {
    let present = |idx: usize| idx != 0 && idx != u32::MAX as usize;
    // Only the first flow is the body. Other flows can contain CSS and binary resources.
    let mut flow = raw;
    if header.len() >= 200 && number(header, 196)? > 1 {
        let fdst = db.get(number(header, 192)?)?;
        if block(fdst, 0, 4)? != b"FDST" || number(fdst, 12)? != 0 {
            return Err(BROKEN);
        }
        flow = block(raw, 0, number(fdst, 16)?)?;
    }
    if header.len() < 256 {
        return add(flow);
    }
    let (skel, frag) = (number(header, 252)?, number(header, 248)?);
    if !present(skel) && !present(frag) {
        return add(flow);
    }
    if !present(skel) {
        return Err(BROKEN);
    }
    let sections = rows(db, skel, false)?;
    if sections.is_empty() || sections.len() > 12000 {
        return Err(BROKEN);
    }
    let parts = if present(frag) {
        rows(db, frag, true)?
    } else {
        vec![]
    };
    let mut next = 0;
    let mut previous_end = 0;
    for section in sections {
        if section.start < previous_end {
            return Err(BROKEN);
        }
        let skeleton = block(flow, section.start, section.len)?;
        let fragments = parts.get(next..next + section.fragments).ok_or(BROKEN)?;
        next += section.fragments;
        let size = section.len + fragments.iter().map(|row| row.len).sum::<usize>();
        if size > 12 * 1024 * 1024 {
            return Err(LIMIT);
        }
        let data = block(flow, section.start, size)?;
        let mut assembled = Vec::with_capacity(size);
        let mut cursor = 0;
        for frag in fragments {
            let target = frag
                .insert
                .checked_sub(section.start + assembled.len())
                .ok_or(BROKEN)?;
            assembled.extend_from_slice(block(skeleton, cursor, target)?);
            cursor += target;
            assembled.extend_from_slice(block(data, section.len + frag.start, frag.len)?);
        }
        assembled.extend_from_slice(&skeleton[cursor..]);
        add(&assembled)?;
        previous_end = section.start + size;
    }
    if next != parts.len() {
        return Err(BROKEN);
    }
    Ok(())
}
