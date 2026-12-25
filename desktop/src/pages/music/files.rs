//! Audio files, sidecars and cover decoding are always inspected on a worker.
//! Only the user's picks and same-folder sidecars are read. No path from a
//! playlist, a lyric tag or a remote device becomes a local file.
use super::{
    library::{hash, label, Source, Stats, Track, LIMIT, MAX_MS},
    lyrics::{self, Line, MAX_TEXT},
    work::{Outcome, Stop},
};
use std::{
    collections::HashSet,
    fs::{self, File},
    io::{Cursor, Read},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    },
};
use symphonia::core::{
    io::MediaSourceStream,
    meta::{Limit, MetadataOptions, MetadataRevision, StandardTagKey, StandardVisualKey},
    probe::Hint,
};

pub(super) const FORMATS: &[&str] = &[
    "mp3", "flac", "m4a", "aac", "ogg", "oga", "wav", "aiff", "aif", "alac", "mp4",
];
pub(super) const IMAGE_TYPES: &[&str] = &["jpg", "jpeg", "png", "webp"];
const MAX_IMAGE: usize = 8 << 20;

#[derive(Default)]
struct Tags {
    title: String,
    artist: String,
    album: String,
    album_artist: String,
    lyrics: String,
    picture: Vec<u8>,
    duration: u64,
}
impl Tags {
    fn read(&mut self, revision: &MetadataRevision, media: bool) {
        for tag in revision.tags() {
            let dest = match tag.std_key {
                Some(StandardTagKey::TrackTitle) => &mut self.title,
                Some(StandardTagKey::Artist) => &mut self.artist,
                Some(StandardTagKey::AlbumArtist) => &mut self.album_artist,
                Some(StandardTagKey::Album) => &mut self.album,
                Some(StandardTagKey::Lyrics) if media => {
                    let words = tag.value.to_string();
                    if self.lyrics.is_empty() && words.len() <= MAX_TEXT {
                        self.lyrics = words;
                    }
                    continue;
                }
                _ => continue,
            };
            if dest.is_empty() {
                *dest = label(&tag.value.to_string());
            }
        }
        if media && self.picture.is_empty() {
            let best = revision
                .visuals()
                .iter()
                .filter(|v| !v.data.is_empty() && v.data.len() <= MAX_IMAGE)
                .min_by_key(|v| v.usage != Some(StandardVisualKey::FrontCover));
            if let Some(v) = best {
                self.picture = v.data.to_vec();
            }
        }
    }
}
fn inspect(path: &Path, media: bool) -> Option<Tags> {
    let mut hint = Hint::new();
    hint.with_extension(path.extension()?.to_str()?);
    let source = MediaSourceStream::new(Box::new(File::open(path).ok()?), Default::default());
    let mut meta = symphonia::default::get_probe()
        .format(
            &hint,
            source,
            &Default::default(),
            &MetadataOptions {
                limit_metadata_bytes: Limit::Maximum(MAX_TEXT),
                limit_visual_bytes: Limit::Maximum(MAX_IMAGE),
            },
        )
        .ok()?;
    let mut tags = Tags::default();
    let params = &meta.format.default_track()?.codec_params;
    if let (Some(frames), Some(time)) = (params.n_frames, params.time_base) {
        let value = time.calc_time(frames);
        tags.duration = value
            .seconds
            .saturating_mul(1000)
            .saturating_add((value.frac * 1000.0) as u64)
            .min(MAX_MS);
    }
    if let Some(outer) = meta.metadata.get() {
        if let Some(r) = outer.current() {
            tags.read(r, media);
        }
    }
    if let Some(r) = meta.format.metadata().current() {
        tags.read(r, media);
    }
    Some(tags)
}
fn local(path: PathBuf) -> Option<Track> {
    if !FORMATS.contains(&path.extension()?.to_str()?.to_ascii_lowercase().as_str()) {
        return None;
    }
    let path = path.canonicalize().ok()?;
    let mut meta = inspect(&path, false)?;
    let stem = path.file_stem()?.to_str()?;
    if meta.artist.is_empty() {
        meta.artist = meta.album_artist;
    }
    if meta.title.is_empty() {
        let (artist, title) = stem.split_once(" - ").unwrap_or(("", stem));
        meta.title = label(title);
        if meta.artist.is_empty() {
            meta.artist = label(artist);
        }
    }
    if meta.title.is_empty() {
        meta.title = "无标题".into();
    }
    Some(Track {
        id: hash(format!("file|{}", path.to_str()?)),
        title: meta.title,
        artist: meta.artist,
        album: meta.album,
        duration: meta.duration,
        source: Source::Local(path),
    })
}

#[derive(Default)]
pub(super) struct Import {
    pub items: Vec<Track>,
    pub unreadable: usize,
    pub limited: bool,
}

pub(super) fn link(meta: &fs::Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        if meta.file_attributes() & 0x400 != 0 {
            return true;
        }
    }
    meta.is_symlink()
}

pub(super) fn scan(
    mut paths: Vec<PathBuf>,
    progress: Arc<AtomicUsize>,
    stop: Stop,
) -> Outcome<Import> {
    let mut out = Import::default();
    let mut scanned = HashSet::new();
    let mut visits = 0;
    paths.reverse();
    while let Some(path) = paths.pop() {
        stop.check()?;
        visits += 1;
        if out.items.len() == LIMIT || visits > 100_000 {
            out.limited = true;
            break;
        }
        let Ok(meta) = fs::symlink_metadata(&path) else {
            out.unreadable += 1;
            continue;
        };
        if link(&meta) {
            continue;
        }
        if meta.is_dir() {
            let Ok(list) = fs::read_dir(&path) else {
                out.unreadable += 1;
                continue;
            };
            let mut entries = Vec::new();
            for file in list {
                stop.check()?;
                if visits + paths.len() + entries.len() >= 100_000 {
                    out.limited = true;
                    break;
                }
                match file {
                    Ok(entry) => entries.push(entry.path()),
                    Err(_) => out.unreadable += 1,
                }
            }
            entries.sort_unstable();
            paths.extend(entries.into_iter().rev());
        } else if meta.is_file()
            && path
                .extension()
                .and_then(|e| e.to_str())
                .is_some_and(|s| FORMATS.contains(&s.to_ascii_lowercase().as_str()))
        {
            match local(path) {
                Some(t) if scanned.insert(t.id.clone()) => {
                    out.items.push(t);
                    progress.store(out.items.len(), Ordering::Relaxed);
                }
                Some(_) => (),
                None => out.unreadable += 1,
            }
        }
    }
    Ok(out)
}
fn sibling(path: &Path, limit: usize) -> Option<Vec<u8>> {
    let meta = path.symlink_metadata().ok()?;
    if link(&meta) || !meta.is_file() || meta.len() > limit as u64 {
        return None;
    }
    let mut bytes = Vec::new();
    File::open(path)
        .ok()?
        .take((limit as u64) + 1)
        .read_to_end(&mut bytes)
        .ok()?;
    (bytes.len() <= limit).then_some(bytes)
}
pub(super) fn decode_picture(data: Vec<u8>, size: u32) -> Option<egui::ColorImage> {
    if data.is_empty() || data.len() > MAX_IMAGE {
        return None;
    }
    let mut reader = image::ImageReader::new(Cursor::new(data))
        .with_guessed_format()
        .ok()?;
    if !matches!(
        reader.format()?,
        image::ImageFormat::Png
            | image::ImageFormat::Jpeg
            | image::ImageFormat::WebP
            | image::ImageFormat::Gif
    ) {
        return None;
    }
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(6000);
    limits.max_image_height = Some(6000);
    limits.max_alloc = Some(64 << 20);
    reader.limits(limits);
    let scaled = reader.decode().ok()?.thumbnail(size, size).into_rgba8();
    let s = [scaled.width() as usize, scaled.height() as usize];
    (s[0] > 0 && s[1] > 0).then(|| egui::ColorImage::from_rgba_unmultiplied(s, scaled.as_raw()))
}
pub(super) fn chosen_picture(stats: &Stats, edge: u32) -> Option<egui::ColorImage> {
    decode_picture(sibling(stats.picture_file.as_ref()?, MAX_IMAGE)?, edge)
}
pub(super) fn chosen_lyrics(stats: &Stats) -> Option<Vec<Line>> {
    let text = lyrics::decode(&sibling(stats.lyrics_file.as_ref()?, MAX_TEXT)?)?;
    let words = lyrics::parse(&text);
    (!words.is_empty()).then_some(words)
}
pub(super) fn art(path: &Path, edge: u32) -> Option<egui::ColorImage> {
    if let Some(img) = inspect(path, true).and_then(|t| decode_picture(t.picture, edge)) {
        return Some(img);
    }
    let dir = path.parent()?;
    for prefix in ["", "cover", "folder", "front", "Cover", "Folder", "Front"] {
        for extension in IMAGE_TYPES {
            let choice = if prefix.is_empty() {
                path.with_extension(extension)
            } else {
                dir.join(format!("{prefix}.{extension}"))
            };
            if let Some(img) =
                sibling(&choice, MAX_IMAGE).and_then(|bytes| decode_picture(bytes, edge))
            {
                return Some(img);
            }
        }
    }
    None
}
pub(super) fn words(path: &Path) -> Vec<Line> {
    for ext in ["lrc", "LRC"] {
        if let Some(raw) =
            sibling(&path.with_extension(ext), MAX_TEXT).and_then(|b| lyrics::decode(&b))
        {
            let lines = lyrics::parse(&raw);
            if !lines.is_empty() {
                return lines;
            }
        }
    }
    inspect(path, true)
        .map(|m| lyrics::parse(&m.lyrics))
        .unwrap_or_default()
}

#[cfg(test)]
pub(super) fn sample_wav() -> Vec<u8> {
    // Mono, 8 kHz, 1 s of silence.
    let mut v = b"RIFF".to_vec();
    v.extend(16036u32.to_le_bytes());
    v.extend(b"WAVEfmt ");
    v.extend(16u32.to_le_bytes());
    v.extend([1, 0, 1, 0]);
    v.extend(8000u32.to_le_bytes());
    v.extend(16000u32.to_le_bytes());
    v.extend([2, 0, 16, 0]);
    v.extend(b"data");
    v.extend(16000u32.to_le_bytes());
    v.resize(16044, 0);
    v
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn scan_and_sidecars_use_only_the_picked_folder() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path().to_path_buf();
        let path = dir.join("测试歌手 - 新歌.WAV");
        fs::write(&path, sample_wav()).unwrap();
        fs::write(dir.join("测试歌手 - 新歌.lrc"), "[00:00.10]合成文字").unwrap();
        fs::write(dir.join("bad.mp3"), "not audio").unwrap();
        let img = image::RgbaImage::new(2, 2);
        img.save(dir.join("cover.png")).unwrap();
        let event = scan(
            vec![dir.clone(), path.clone()],
            Default::default(),
            Stop::default(),
        )
        .unwrap();
        assert_eq!(event.items.len(), 1);
        assert_eq!(event.unreadable, 1);
        let t = &event.items[0];
        assert_eq!(
            (&t.title, &t.artist, t.duration),
            (&"新歌".to_string(), &"测试歌手".to_string(), 1000)
        );
        assert_eq!(words(&path)[0].ms, Some(100));
        assert!(art(&path, 100).is_some());
    }
}
