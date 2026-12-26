//! Receipt-only archives are read in memory. No archive-provided name is ever a filesystem path.
use super::*;
use flate2::read::MultiGzDecoder;
use serde::{Deserialize, Serialize};
use std::{
    fs::File,
    io::{Cursor, Read, Write},
    path::Path,
};
use zip::{write::SimpleFileOptions, ZipArchive, ZipWriter};

const MAX_ARCHIVE: usize = 32 << 20;
const MAX_EXPANDED: usize = 40 << 20;
const MAX_COUNT: usize = 1024;
const META: usize = 2 << 20;
const MAX_IMAGE: usize = 4 << 20;
const BAD: &str = "附件包目录、校验或清单无效。请选择 Litz 附件 ZIP 或原版专用附件 tar.gz。";
const LARGE: &str = "附件包超出安全范围。压缩包最多 32 MiB，解包最多 40 MiB，最多 1024 张图片。";
const FORMAT: &str = "LitzAttachments1";

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Header {
    #[serde(default)]
    litz_format: Option<String>,
    #[serde(default)]
    version: Option<u32>,
    #[serde(default)]
    count: Option<usize>,
    #[serde(default)]
    exported_at: Option<String>,
    attachments: Vec<Item>,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Item {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    transaction_id: Option<i64>,
    file_name: String,
    #[serde(default)]
    sort_order: Option<i64>,
    #[serde(default)]
    file_size: Option<usize>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    row_key: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    source_key: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    proof: Option<String>,
}

pub(super) fn proof(row: &Row) -> String {
    let mut payload = String::new();
    let moment = Zone::Local
        .show(row.at)
        .format("%Y-%m-%dT%H:%M:%S")
        .to_string();
    let kind = match row.kind {
        Kind::Expense => "expense",
        Kind::Income => "income",
        Kind::Transfer => "transfer",
    };
    let amount = row.amount.to_string();
    let other = if row.kind == Kind::Transfer {
        row.received()
    } else {
        0
    }
    .to_string();
    let category = if row.kind == Kind::Transfer {
        ""
    } else {
        row.category.as_str()
    };
    for field in [
        moment.as_str(),
        kind,
        &amount,
        &row.currency,
        category,
        &row.account,
        &row.to_account,
        &other,
        &row.note,
    ] {
        payload.push_str(&field.len().to_string());
        payload.push(':');
        payload.push_str(field);
    }
    digest(payload.as_bytes())
}

pub(super) fn key(row: &Row) -> String {
    digest(format!("litz|{}", row.id).as_bytes())[..32].to_string()
}

fn file_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 180
        && !name.starts_with('.')
        && !name.ends_with(['.', ' '])
        && !name.contains("..")
        && !name.contains(['/', '\\', ':'])
        && !name.chars().any(char::is_control)
}
fn path_kind(name: &str, is_dir: bool) -> Result<u8> {
    if is_dir {
        require(
            matches!(
                name.trim_end_matches('/'),
                "images" | "avatar" | "custom_icons"
            ) && !name.contains("//"),
            BAD,
        )?;
        return Ok(0);
    }
    if name == "metadata.json" {
        return Ok(1);
    }
    let (dir, leaf) = name.split_once('/').ok_or(BAD)?;
    require(file_name(leaf), BAD)?;
    match dir {
        "images" => Ok(2),
        "avatar" | "custom_icons" => Ok(3),
        _ => Err(BAD),
    }
}

#[derive(Default)]
struct Files {
    count: usize,
    total: usize,
    metadata: Option<Vec<u8>>,
    photos: BTreeMap<String, Vec<u8>>,
    ignored: usize,
}

impl Files {
    fn accept(&mut self, name: &str, dir: bool, reader: impl Read, size: usize) -> Result<()> {
        self.count += 1;
        self.total = self.total.checked_add(size).ok_or(LARGE)?;
        require(
            self.count <= MAX_COUNT + 128 && self.total <= MAX_EXPANDED,
            LARGE,
        )?;
        let kind = path_kind(name, dir)?;
        require(!dir || size == 0, BAD)?;
        require(kind != 1 || size <= META, LARGE)?;
        let mut data = Vec::new();
        reader
            .take(size as u64 + 1)
            .read_to_end(&mut data)
            .map_err(|_| BAD)?;
        require(data.len() == size, BAD)?;
        match kind {
            1 => require(self.metadata.replace(data).is_none(), BAD)?,
            2 => {
                let key = name.strip_prefix("images/").ok_or(BAD)?.to_owned();
                if let Some(old) = self.photos.get(&key) {
                    // Upstream can archive the same content-addressed image for multiple rows.
                    require(old == &data, BAD)?;
                } else {
                    require(self.photos.len() < MAX_COUNT, LARGE)?;
                    self.photos.insert(key, data);
                }
            }
            3 => self.ignored += 1,
            _ => {}
        }
        Ok(())
    }

    fn zip(mut file: File) -> Result<Self> {
        use std::io::{Seek, SeekFrom};
        // ZipArchive indexes by name. Compare with the end record before trusting that
        // index, so duplicate names cannot silently replace earlier image entries.
        let end = file.metadata().map_err(|_| BAD)?.len();
        file.seek(SeekFrom::Start(end.saturating_sub(65557)))
            .map_err(|_| BAD)?;
        let mut tail = Vec::new();
        Read::take(&mut file, 65558)
            .read_to_end(&mut tail)
            .map_err(|_| BAD)?;
        let footer = tail
            .windows(22)
            .enumerate()
            .rev()
            .find_map(|(i, b)| {
                let comment = usize::from(u16::from_le_bytes([b[20], b[21]]));
                (b[..4] == [80, 75, 5, 6] && i + 22 + comment == tail.len()).then_some(b)
            })
            .ok_or(BAD)?;
        require(
            footer[4..8] == [0; 4] && footer[8..10] == footer[10..12],
            BAD,
        )?;
        let declared = usize::from(u16::from_le_bytes([footer[10], footer[11]]));
        require(declared <= MAX_COUNT + 128, LARGE)?;
        file.seek(SeekFrom::Start(0)).map_err(|_| BAD)?;
        let mut zip = ZipArchive::new(file).map_err(|_| BAD)?;
        require(zip.len() == declared, BAD)?;
        let mut files = Self::default();
        for i in 0..zip.len() {
            let mut entry = zip.by_index(i).map_err(|_| BAD)?;
            let is_dir = entry.is_dir();
            if let Some(mode) = entry.unix_mode() {
                let attr = mode & 0o170000;
                require(
                    attr == 0 || attr == if is_dir { 0o040000 } else { 0o100000 },
                    BAD,
                )?;
            }
            let name = std::str::from_utf8(entry.name_raw())
                .map_err(|_| BAD)?
                .to_owned();
            let size = usize::try_from(entry.size()).map_err(|_| LARGE)?;
            files.accept(&name, is_dir, &mut entry, size)?;
        }
        Ok(files)
    }

    fn gzip(file: File) -> Result<Self> {
        let mut input = MultiGzDecoder::new(file.take(MAX_ARCHIVE as u64 + 1))
            .take((MAX_EXPANDED + 2 * 1024 * 1024 + 1) as u64);
        let mut files = Self::default();
        let mut header = [0_u8; 512];
        loop {
            input.read_exact(&mut header).map_err(|_| BAD)?;
            if header.iter().all(|&n| n == 0) {
                let mut rest = Vec::new();
                input.read_to_end(&mut rest).map_err(|_| BAD)?;
                require(
                    input.limit() > 0
                        && rest.len() >= 512
                        && rest.len() % 512 == 0
                        && rest.iter().all(|&n| n == 0),
                    BAD,
                )?;
                break;
            }
            let checksum = octal(&header[148..156])?;
            let sum: usize = header
                .iter()
                .enumerate()
                .map(|(i, &n)| {
                    if (148..156).contains(&i) {
                        32
                    } else {
                        usize::from(n)
                    }
                })
                .sum();
            require(
                checksum == sum && matches!(header[156], 0 | b'0' | b'5'),
                BAD,
            )?;
            require(header[345..500].iter().all(|&n| n == 0), BAD)?;
            let end = header[..100].iter().position(|&n| n == 0).unwrap_or(100);
            require(header[end..100].iter().all(|&n| n == 0), BAD)?;
            let name = std::str::from_utf8(&header[..end]).map_err(|_| BAD)?;
            let size = octal(&header[124..136])?;
            files.accept(
                name,
                header[156] == b'5',
                (&mut input).take(size as u64),
                size,
            )?;
            let padding = (512 - size % 512) % 512;
            input.read_exact(&mut header[..padding]).map_err(|_| BAD)?;
            require(header[..padding].iter().all(|&v| v == 0), BAD)?;
        }
        Ok(files)
    }
}

fn octal(bytes: &[u8]) -> Result<usize> {
    let n = std::str::from_utf8(bytes)
        .map_err(|_| BAD)?
        .trim_matches([' ', '\0']);
    require(
        !n.is_empty() && n.bytes().all(|b| matches!(b, b'0'..=b'7')),
        BAD,
    )?;
    usize::from_str_radix(n, 8).map_err(|_| BAD)
}

fn picture(bytes: &[u8]) -> Result<&'static str> {
    require((1..=MAX_IMAGE).contains(&bytes.len()), BAD)?;
    let mut r = image::ImageReader::new(Cursor::new(bytes))
        .with_guessed_format()
        .map_err(|_| BAD)?;
    let format = match r.format() {
        Some(image::ImageFormat::Jpeg) => "jpg",
        Some(image::ImageFormat::Png) => "png",
        Some(image::ImageFormat::WebP) => "webp",
        _ => return Err(BAD),
    };
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(7000);
    limits.max_image_height = Some(7000);
    limits.max_alloc = Some(72 << 20);
    r.limits(limits);
    let image = r.decode().map_err(|_| BAD)?;
    require(
        image.width() > 0
            && image.height() > 0
            && u64::from(image.width()) * u64::from(image.height()) <= 18 * 1024 * 1024,
        BAD,
    )?;
    Ok(format)
}

fn hexadecimal(s: &str, n: usize) -> bool {
    s.len() == n
        && s.bytes()
            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}

pub(super) struct Package {
    pub native: bool,
    pub groups: Vec<Incoming>,
    pub ignored: usize,
    pub unreferenced: usize,
}
pub(super) struct Incoming {
    pub number: Option<i64>,
    pub proof: String,
    pub source: String,
    pub direct: String,
    pub images: Vec<Receipt>,
    pub names: Vec<String>,
    pub invalid: usize,
}

pub(super) fn open(path: &Path) -> Result<Package> {
    use std::io::{Seek, SeekFrom};
    let mut input = File::open(path).map_err(|_| BAD)?;
    let info = input.metadata().map_err(|_| BAD)?;
    require(info.is_file() && info.len() <= MAX_ARCHIVE as u64, LARGE)?;
    let mut magic = [0; 2];
    input.read_exact(&mut magic).map_err(|_| BAD)?;
    input.seek(SeekFrom::Start(0)).map_err(|_| BAD)?;
    let mut files = match magic {
        [0x1f, 0x8b] => Files::gzip(input)?,
        [0x50, 0x4b] => Files::zip(input)?,
        _ => return Err(BAD),
    };
    let metadata: Header =
        serde_json::from_slice(&files.metadata.take().ok_or(BAD)?).map_err(|_| BAD)?;
    let native = metadata.litz_format.as_deref() == Some(FORMAT);
    require(
        if native {
            metadata.version == Some(1)
        } else {
            metadata.litz_format.is_none() && (1..=3).contains(&metadata.version.unwrap_or(1))
        },
        BAD,
    )?;
    require(
        metadata
            .count
            .is_none_or(|n| n == metadata.attachments.len()),
        BAD,
    )?;
    require(
        !metadata.attachments.is_empty(),
        "包中没有流水小票。头像和自定义图标不会导入。",
    )?;
    require(metadata.attachments.len() <= MAX_COUNT, LARGE)?;
    let mut rows = BTreeMap::<String, Vec<Item>>::new();
    for (i, item) in metadata.attachments.into_iter().enumerate() {
        require(file_name(&item.file_name), BAD)?;
        let group = if native {
            let primary = item.row_key.as_deref().ok_or(BAD)?;
            require(
                hexadecimal(primary, 32)
                    && hexadecimal(item.source_key.as_deref().ok_or(BAD)?, 32)
                    && hexadecimal(item.proof.as_deref().ok_or(BAD)?, 64),
                BAD,
            )?;
            primary.to_string()
        } else if let Some(id) = item.transaction_id.filter(|&id| id > 0) {
            format!("tx-{id}")
        } else {
            format!("file-{i}")
        };
        rows.entry(group).or_default().push(item);
    }
    let mut decoded = BTreeMap::<String, Option<Receipt>>::new();
    let mut expanded = 0_usize;
    let mut groups = Vec::new();
    for (_, mut items) in rows {
        items.sort_by_key(|i| i.sort_order.unwrap_or_default());
        let first = &items[0];
        let mut group = Incoming {
            number: first.transaction_id.filter(|&n| n > 0),
            proof: first.proof.clone().unwrap_or_default(),
            source: first.source_key.clone().unwrap_or_default(),
            direct: first.row_key.clone().unwrap_or_default(),
            images: Vec::new(),
            names: Vec::new(),
            invalid: 0,
        };
        for (n, item) in items.into_iter().enumerate() {
            if native {
                require(
                    item.proof.as_ref() == Some(&group.proof)
                        && item.source_key.as_ref() == Some(&group.source)
                        && item.sort_order == Some(n as i64),
                    BAD,
                )?;
            }
            let data = files.photos.get(&item.file_name);
            let len = data.map_or(0, Vec::len);
            if native {
                require(item.file_name.starts_with("sha_"), BAD)?;
            }
            let wrong_size = native && item.file_size != Some(len);
            let receipt = decoded.entry(item.file_name.clone()).or_insert_with(|| {
                let bytes = data?;
                let format = picture(bytes).ok()?;
                if let Some(stem) = item.file_name.strip_prefix("sha_") {
                    let (hash, _) = stem.split_once('.')?;
                    if !digest(bytes).eq_ignore_ascii_case(hash) {
                        return None;
                    }
                }
                Some(Receipt {
                    format: format.into(),
                    content: STANDARD.encode(bytes),
                    extra: Vec::new(),
                })
            });
            group.names.push(item.file_name);
            if n >= 9 || wrong_size {
                group.invalid += 1;
                continue;
            }
            if let Some(image) = receipt {
                expanded += image.content.len();
                require(expanded <= 48 << 20, LARGE)?;
                group.images.push(image.clone());
            } else {
                group.invalid += 1;
            }
        }
        groups.push(group);
    }
    let unreferenced = files
        .photos
        .keys()
        .filter(|name| !decoded.contains_key(*name))
        .count();
    Ok(Package {
        native,
        groups,
        ignored: files.ignored,
        unreferenced,
    })
}

pub(super) fn export(book: &LocalBook, path: &Path) -> Result<()> {
    const SAVE: &str = "无法保存附件包。请检查目标目录与空间并使用新文件名。";
    require(
        !book.private
            && path
                .extension()
                .and_then(|e| e.to_str())
                .is_some_and(|e| e.eq_ignore_ascii_case("zip")),
        "请使用 .zip 扩展名。",
    )?;
    let file = tempfile::NamedTempFile::new_in(path.parent().ok_or(SAVE)?).map_err(|_| SAVE)?;
    let mut zip = ZipWriter::new(file);
    let options = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Stored);
    let mut written = BTreeSet::new();
    let mut attachments = Vec::new();
    for row in &book.rows {
        let Some(album) = book.receipts.get(&row.id) else {
            continue;
        };
        let direct = key(row);
        let source = exchange::source_keys(&row.id).next().ok_or(CHANGED)?;
        let proof = proof(row);
        for (order, pic) in album.images().enumerate() {
            require(attachments.len() < MAX_COUNT, LARGE)?;
            let bytes = STANDARD.decode(&pic.content).map_err(|_| BAD)?;
            let ext = picture(&bytes)?;
            let file_name = format!("sha_{}.{ext}", digest(&bytes));
            if written.insert(file_name.clone()) {
                zip.start_file(format!("images/{file_name}"), options)
                    .map_err(|_| SAVE)?;
                zip.write_all(&bytes).map_err(|_| SAVE)?;
            }
            attachments.push(Item {
                transaction_id: None,
                file_name,
                sort_order: Some(order as i64),
                file_size: Some(bytes.len()),
                row_key: Some(direct.clone()),
                source_key: Some(source.clone()),
                proof: Some(proof.clone()),
            });
        }
    }
    require(!attachments.is_empty(), "此账本还没有流水小票。")?;
    let meta = Header {
        litz_format: Some(FORMAT.into()),
        version: Some(1),
        count: Some(attachments.len()),
        exported_at: Some(chrono::Utc::now().to_rfc3339()),
        attachments,
    };
    let bytes = serde_json::to_vec(&meta).map_err(|_| BAD)?;
    require(bytes.len() <= META, LARGE)?;
    zip.start_file("metadata.json", options).map_err(|_| SAVE)?;
    zip.write_all(&bytes).map_err(|_| SAVE)?;
    let file = zip.finish().map_err(|_| SAVE)?;
    file.as_file().sync_all().map_err(|_| SAVE)?;
    require(
        file.as_file().metadata().map_err(|_| SAVE)?.len() <= MAX_ARCHIVE as u64,
        LARGE,
    )?;
    file.persist_noclobber(path).map_err(|_| SAVE)?;
    Ok(())
}
