//! Only unencrypted text records reach this module. Provenance in kindle.rs.
use super::{block, number, short, Records, Result, BROKEN, LIMIT};

pub(super) fn body(mut src: &[u8], flags: usize) -> Result<&[u8]> {
    for _ in 0..(flags >> 1).count_ones() {
        let mut size = 0usize;
        let mut len = 0;
        for &b in src.iter().rev().take(4) {
            size += ((b & 0x7f) as usize) << (7 * len);
            len += 1;
            if b & 0x80 != 0 {
                break;
            }
        }
        if len == 0 || size < len || size > src.len() || src[src.len() - len] & 0x80 == 0 {
            return Err(BROKEN);
        }
        src = &src[..src.len() - size];
    }
    if flags & 1 != 0 {
        let n = (src.last().ok_or(BROKEN)? & 3) as usize + 1;
        src = &src[..src.len().checked_sub(n).ok_or(BROKEN)?];
    }
    Ok(src)
}

// A PalmDOC back reference cannot cross a record boundary.
pub(super) fn palm(mut input: &[u8], out: &mut Vec<u8>, cap: usize) -> Result<()> {
    let start = out.len();
    while let Some((&token, rest)) = input.split_first() {
        input = rest;
        match token {
            1..=8 => {
                let n = token as usize;
                out.extend_from_slice(block(input, 0, n)?);
                input = &input[n..];
            }
            128..=191 => {
                let pair = (((token & 63) as usize) << 8) | *input.first().ok_or(BROKEN)? as usize;
                input = &input[1..];
                let back = pair >> 3;
                if back == 0 || back > out.len() - start {
                    return Err(BROKEN);
                }
                for _ in 0..(pair & 7) + 3 {
                    out.push(out[out.len() - back]);
                }
            }
            192..=255 => out.extend_from_slice(&[b' ', token & 127]),
            _ => out.push(token),
        }
        if out.len() - start > cap {
            return Err(BROKEN);
        }
    }
    Ok(())
}

pub(super) struct Dictionary<'a> {
    direct: &'a [u8],
    ranges: &'a [u8],
    words: Vec<(bool, &'a [u8])>,
}
impl<'a> Dictionary<'a> {
    pub(super) fn load(db: &Records<'a>, header: &[u8]) -> Result<Self> {
        let start = number(header, 112)?;
        let count = number(header, 116)?;
        if !(2..=1025).contains(&count) || start <= short(header, 8)? {
            return Err(BROKEN);
        }
        let huff = db.get(start)?;
        if block(huff, 0, 4)? != b"HUFF" {
            return Err(BROKEN);
        }
        let direct = block(huff, number(huff, 8)?, 256 * 4)?;
        let ranges = block(huff, number(huff, 12)?, 32 * 8)?;
        let mut words = vec![];
        let mut total = 0;
        for i in 1..count {
            let data = db.get(start + i)?;
            if block(data, 0, 4)? != b"CDIC" {
                return Err(BROKEN);
            }
            let n = number(data, 8)?;
            let bits = number(data, 12)?;
            if n > 262144 || bits > 16 {
                return Err(LIMIT);
            }
            if (total != 0 && total != n) || n <= words.len() {
                return Err(BROKEN);
            }
            total = n;
            let table = data.get(number(data, 4)?..).ok_or(BROKEN)?;
            let len = (n - words.len()).min(1 << bits);
            for j in 0..len {
                let pos = short(table, j * 2)?;
                let flag = short(table, pos)?;
                if pos < len * 2 || flag & 0x7fff == 0 {
                    return Err(BROKEN);
                }
                words.push((flag & 0x8000 != 0, block(table, pos + 2, flag & 0x7fff)?));
            }
        }
        if words.len() != total {
            return Err(BROKEN);
        }
        Ok(Self {
            direct,
            ranges,
            words,
        })
    }

    pub(super) fn decode(
        &self,
        input: &[u8],
        out: &mut Vec<u8>,
        cap: usize,
        budget: &mut usize,
    ) -> Result<()> {
        self.expand(input, out, out.len() + cap, budget, 0)
    }

    fn expand(
        &self,
        input: &[u8],
        out: &mut Vec<u8>,
        end: usize,
        budget: &mut usize,
        depth: u8,
    ) -> Result<()> {
        if depth > 24 {
            return Err(LIMIT);
        }
        let mut at = 0;
        while at < 8 * input.len() {
            *budget = budget.checked_sub(1).ok_or(LIMIT)?;
            let mut word = [0u8; 8];
            let available = &input[at / 8..];
            let count = available.len().min(5);
            word[..count].copy_from_slice(&available[..count]);
            let bits = ((u64::from_be_bytes(word) << (at % 8)) >> 32) as usize;
            let hint = number(self.direct, (bits >> 24) * 4)?;
            let mut n = hint & 31;
            if n == 0 {
                return Err(BROKEN);
            }
            let high = if hint & 128 != 0 {
                hint >> 8
            } else {
                while bits >> (32 - n) < number(self.ranges, (n - 1) * 8)? {
                    n += 1;
                    if n > 32 {
                        return Err(BROKEN);
                    }
                }
                number(self.ranges, (n - 1) * 8 + 4)?
            };
            at += n;
            if at > input.len() * 8 {
                break;
            }
            let code = high.checked_sub(bits >> (32 - n)).ok_or(BROKEN)?;
            let &(literal, data) = self.words.get(code).ok_or(BROKEN)?;
            if literal {
                if out.len() + data.len() > end {
                    return Err(BROKEN);
                }
                out.extend_from_slice(data);
            } else {
                self.expand(data, out, end, budget, depth + 1)?;
            }
        }
        Ok(())
    }
}
