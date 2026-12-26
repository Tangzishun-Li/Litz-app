//! Read cell values only. Neither spreadsheet formulas nor links are followed.
use super::super::model::{require, Result};
use quick_xml::{
    events::{BytesStart, Event},
    Reader,
};
use std::io::{Cursor, Read};

const BAD: &str = "账单格式无效。请选择带表头的 CSV、TSV 或仅含值的 XLSX 首张工作表。";
const LIMIT: &str = "请拆分账单。最多 5 万行、128 列、60 万个单元格和 48 MiB 解压数据。";
fn push(rows: &mut Vec<Vec<String>>, row: &mut Vec<String>, count: &mut usize) -> Result<()> {
    *count += row.len();
    require(
        rows.len() < 50000 && row.len() <= 128 && *count <= 600000,
        LIMIT,
    )?;
    if row.iter().any(|cell| !cell.trim().is_empty()) {
        rows.push(std::mem::take(row));
    } else {
        row.clear();
    }
    Ok(())
}

pub fn parse(bytes: &[u8]) -> Result<Vec<Vec<String>>> {
    if bytes.starts_with(b"PK") {
        return xlsx(bytes);
    }
    let decoded = std::str::from_utf8(bytes)
        .ok()
        .map(std::borrow::Cow::Borrowed)
        .or_else(|| encoding_rs::GB18030.decode_without_bom_handling_and_without_replacement(bytes))
        .ok_or(BAD)?;
    delimited(&decoded, false)
}

pub fn portable(bytes: &[u8]) -> Result<Vec<Vec<String>>> {
    delimited(std::str::from_utf8(bytes).map_err(|_| BAD)?, true)
}

fn delimited(decoded: &str, portable: bool) -> Result<Vec<Vec<String>>> {
    let text = decoded
        .trim_start_matches('\u{feff}')
        .replace("\r\n", "\n")
        .replace('\r', "\n");
    require(!text.contains('\0'), BAD)?;
    let head = text
        .lines()
        .next()
        .unwrap_or_default()
        .split(',')
        .map(|s| s.trim_matches('"').to_owned())
        .collect::<Vec<_>>();
    let sep = if portable || super::bills::original_head(&head) {
        ','
    } else {
        [',', '\t', ';']
            .into_iter()
            .max_by_key(|c| {
                text.lines()
                    .take(70)
                    .map(|line| line.matches(*c).count())
                    .max()
                    .unwrap_or_default()
            })
            .ok_or(BAD)?
    };
    let (mut out, mut row, mut field, mut quoted, mut count) =
        (vec![], vec![], String::new(), false, 0);
    let mut chars = text.chars().chain(std::iter::once('\n')).peekable();
    while let Some(c) = chars.next() {
        if c == '"' && quoted && chars.peek() == Some(&'"') {
            chars.next();
            field.push('"');
        } else if c == '"' && (quoted || field.is_empty()) {
            quoted = !quoted;
        } else if !quoted && (c == sep || c == '\n') {
            require(row.len() < 128, LIMIT)?;
            row.push(field.trim().to_owned());
            field.clear();
            if c == '\n' {
                push(&mut out, &mut row, &mut count)?;
            }
        } else {
            field.push(c);
        }
        require(field.len() <= 16384, LIMIT)?;
    }
    require(!quoted, BAD)?;
    Ok(out)
}

fn attr(e: &BytesStart<'_>, key: &[u8]) -> Result<String> {
    match e.try_get_attribute(key).map_err(|_| BAD)? {
        Some(a) => Ok(a.unescape_value().map_err(|_| BAD)?.into_owned()),
        None => Ok(String::new()),
    }
}

fn xlsx(bytes: &[u8]) -> Result<Vec<Vec<String>>> {
    let mut archive = zip::ZipArchive::new(Cursor::new(bytes)).map_err(|_| BAD)?;
    require(archive.len() <= 512, LIMIT)?;
    let mut budget = 48 * 1024 * 1024u64;
    let (mut strings, mut rows, mut count) = (Vec::<String>::new(), vec![], 0);
    for path in [
        "xl/workbook.xml",
        "xl/sharedStrings.xml",
        "xl/worksheets/sheet1.xml",
    ] {
        let Ok(file) = archive.by_name(path) else {
            continue;
        };
        require(file.size() <= budget, LIMIT)?;
        let mut xml = String::new();
        file.take(budget + 1)
            .read_to_string(&mut xml)
            .map_err(|_| BAD)?;
        budget = budget.checked_sub(xml.len() as u64).ok_or(LIMIT)?;
        let mut reader = Reader::from_str(&xml);
        reader.config_mut().expand_empty_elements = true;
        let mut row = vec![];
        let (mut field, mut kind, mut col, mut capture) =
            (String::new(), String::new(), 0usize, false);
        let mut depth = 0usize;
        loop {
            match reader.read_event().map_err(|_| BAD)? {
                Event::Eof => {
                    require(depth == 0, BAD)?;
                    break;
                }
                Event::DocType(_) => return Err(BAD),
                Event::Start(e) => {
                    depth += 1;
                    require(depth <= 64, LIMIT)?;
                    match e.local_name().as_ref() {
                        b"workbookPr" => require(
                            !matches!(attr(&e, b"date1904")?.as_str(), "1" | "true"),
                            BAD,
                        )?,
                        b"row" => row.clear(),
                        b"c" => {
                            let reference = attr(&e, b"r")?;
                            let mut n = 0;
                            for c in reference.bytes().take_while(u8::is_ascii_uppercase) {
                                n = n * 26 + usize::from(c - b'A') + 1;
                                require(n <= 128, LIMIT)?;
                            }
                            col = n.checked_sub(1).unwrap_or(row.len());
                            require(col >= row.len() && col < 128, LIMIT)?;
                            kind = attr(&e, b"t")?;
                            field.clear();
                        }
                        b"f" => return Err("请先把表格公式转为数值再导入。"),
                        b"si" => field.clear(),
                        b"t" | b"v" => capture = true,
                        _ => {}
                    }
                }
                Event::Text(t) if capture => field.push_str(&t.unescape().map_err(|_| BAD)?),
                Event::CData(t) if capture => {
                    field.push_str(std::str::from_utf8(t.as_ref()).map_err(|_| BAD)?)
                }
                Event::End(e) => {
                    depth = depth.checked_sub(1).ok_or(BAD)?;
                    match e.local_name().as_ref() {
                        b"t" | b"v" => capture = false,
                        b"si" => {
                            require(strings.len() < 600000, LIMIT)?;
                            strings.push(std::mem::take(&mut field));
                        }
                        b"c" => {
                            row.resize(col, String::new());
                            let value = if kind == "s" {
                                strings
                                    .get(field.parse::<usize>().map_err(|_| BAD)?)
                                    .ok_or(BAD)?
                                    .clone()
                            } else {
                                std::mem::take(&mut field)
                            };
                            budget = budget.checked_sub(value.len() as u64).ok_or(LIMIT)?;
                            row.push(value);
                        }
                        b"row" => push(&mut rows, &mut row, &mut count)?,
                        _ => {}
                    }
                }
                _ => {}
            }
            require(field.len() <= 16384, LIMIT)?;
        }
    }
    Ok(rows)
}
