//! Parse timestamped LRC and plain text. Equal timestamps can include a
//! translation or pronunciation. Never treat lyric text as markup or links.
pub(super) const MAX_TEXT: usize = 512 * 1024;
#[derive(Clone, Default)]
pub(super) struct Line {
    pub ms: Option<u64>,
    pub words: String,
}

fn timestamp(value: &str) -> Option<u64> {
    let (minute, rest) = value.split_once(':')?;
    if minute.len() > 5 || minute.is_empty() || !minute.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let (sec, part) = rest.split_once(['.', ':']).unwrap_or((rest, ""));
    if sec.is_empty()
        || sec.len() > 2
        || !sec.bytes().all(|b| b.is_ascii_digit())
        || !part.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    let s = sec.parse::<u64>().ok()?;
    if s > 59 {
        return None;
    }
    let mut ms = 0;
    for i in 0..3 {
        ms = ms * 10 + u64::from(part.as_bytes().get(i).copied().unwrap_or(b'0') - b'0');
    }
    Some((minute.parse::<u64>().ok()? * 60 + s) * 1000 + ms)
}
pub(super) fn parse(raw: &str) -> Vec<Line> {
    if raw.len() > MAX_TEXT {
        return Vec::new();
    }
    let mut plain = Vec::new();
    let mut timed = Vec::new();
    let mut offset = 0_i64;
    for row in raw.trim_start_matches('\u{feff}').lines().take(4000) {
        let mut src = row.trim();
        let mut times = Vec::new();
        while let Some(tag) = src.strip_prefix('[').and_then(|rest| rest.split_once(']')) {
            if let Some(ms) = timestamp(tag.0) {
                times.push(ms);
            } else if let Some(v) = tag.0.strip_prefix("offset:") {
                offset = v
                    .trim()
                    .parse::<i64>()
                    .unwrap_or_default()
                    .clamp(-120_000, 120_000);
            } else if !["ar:", "ti:", "al:", "by:", "length:", "re:", "ve:"]
                .iter()
                .any(|s| tag.0.starts_with(s))
            {
                break;
            }
            src = tag.1.trim_start();
            if times.len() == 8 {
                break;
            }
        }
        let text = src
            .chars()
            .filter(|c| !c.is_control())
            .take(600)
            .collect::<String>();
        if text.is_empty() {
            continue;
        }
        if times.is_empty() {
            plain.push(Line {
                ms: None,
                words: text,
            });
        } else {
            for ms in times {
                timed.push((ms, text.clone()));
            }
        }
    }
    if timed.is_empty() {
        return plain;
    }
    timed.sort_by_key(|(t, _)| *t);
    let mut options: Vec<Line> = Vec::new();
    for (t, words) in timed {
        let ms = Some(t.saturating_add_signed(-offset));
        if let Some(prior) = options.last_mut().filter(|p| p.ms == ms) {
            if prior.words.len() < 2400 && !prior.words.lines().any(|s| s == words) {
                prior.words.push('\n');
                prior.words.push_str(&words);
            }
        } else {
            options.push(Line { ms, words });
        }
    }
    options
}
pub(super) fn current(lines: &[Line], position: u64, adjust: i64) -> Option<usize> {
    lines.first()?.ms?;
    let time = position.saturating_add_signed(adjust.clamp(-120_000, 120_000));
    lines
        .partition_point(|l| l.ms.is_some_and(|ms| ms <= time))
        .checked_sub(1)
}
pub(super) fn decode(bytes: &[u8]) -> Option<String> {
    if bytes.len() > MAX_TEXT {
        return None;
    }
    if bytes.starts_with(&[0xff, 0xfe]) || bytes.starts_with(&[0xfe, 0xff]) {
        let (points, rest) = bytes[2..].as_chunks::<2>();
        let chars = points
            .iter()
            .map(|b| {
                if bytes[0] == 0xff {
                    u16::from_le_bytes(*b)
                } else {
                    u16::from_be_bytes(*b)
                }
            })
            .collect::<Vec<_>>();
        return rest.is_empty().then(|| String::from_utf16_lossy(&chars));
    }
    match std::str::from_utf8(bytes) {
        Ok(text) => Some(text.trim_start_matches('\u{feff}').to_owned()),
        Err(_) => encoding_rs::GB18030
            .decode_without_bom_handling_and_without_replacement(bytes)
            .map(|text| text.into_owned()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn grouped_lyrics_offset_and_seek() {
        let v=parse("\u{feff}[ar:乐手]\n[01:00.12][00:10.120]第一行\n[00:10.12]译文\n[offset:+120]\n[00:20.000]第二行");
        assert_eq!(v.len(), 3);
        assert_eq!(v[0].words, "第一行\n译文");
        assert_eq!(current(&v, 9900, 0), None);
        assert_eq!(current(&v, 9900, 100), Some(0));
        assert_eq!(current(&v, 62100, 0), Some(2));
        assert_eq!(current(&v, 23000, 0), Some(1));
    }
    #[test]
    fn decode_bom_and_untimed_text() {
        assert_eq!(decode(&[0xd2, 0xf4, 0xc0, 0xd6]).unwrap(), "音乐");
        assert_eq!(decode(&[255, 254, 65, 0]), Some("A".to_owned()));
        assert_eq!(decode(&[254, 255, 0, 66]), Some("B".to_owned()));
        assert_eq!(current(&parse("普通文字\n下一行"), 300, 0), None);
        assert!(parse(&"x".repeat(MAX_TEXT + 1)).is_empty());
    }
}
