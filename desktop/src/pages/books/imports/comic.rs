//! Turn a reviewed image folder into an ordinary, reproducible CBZ in memory.
use super::*;
use std::{
    fs,
    io::{Cursor, Write},
    path::PathBuf,
    time::SystemTime,
};

#[derive(Clone, PartialEq)]
pub(super) struct Page {
    pub name: String,
    path: PathBuf,
    length: usize,
    modified: Option<SystemTime>,
}

#[derive(Clone)]
pub(in crate::pages::books) struct Album {
    root: PathBuf,
    pub(super) title: String,
    pub(super) pages: Vec<Page>,
    pub(super) size: usize,
    pub(super) skipped: usize,
}

fn check_dir(path: &Path) -> Result<(), String> {
    if path
        .symlink_metadata()
        .is_ok_and(|m| m.is_dir() && shelf_ui::regular(&m))
    {
        Ok(())
    } else {
        Err("请选择普通文件夹，不经过快捷方式或链接".into())
    }
}

pub(super) fn scan(root: PathBuf, stop: &Cancel) -> Result<Album, String> {
    let mut dirs = vec![(root.clone(), 0)];
    let (mut pages, mut size, mut skipped, mut seen) = (vec![], 0usize, 0, 0);
    while let Some((path, depth)) = dirs.pop() {
        stop.check()?;
        check_dir(&path)?;
        let entries = fs::read_dir(&path).map_err(|_| "无法打开漫画目录，请检查权限")?;
        for entry in entries {
            stop.check()?;
            seen += 1;
            if seen > 24000 {
                return Err("目录超过 24,000 项，请选择更小的目录".into());
            }
            let path = entry.map_err(|_| "读取目录失败，请重新选择")?.path();
            let name = path.file_name().unwrap_or_default().to_string_lossy();
            let meta = path
                .symlink_metadata()
                .map_err(|_| "目录已变化，请重新选择")?;
            if !shelf_ui::regular(&meta) || name.starts_with('.') || name == "__MACOSX" {
                skipped += 1;
                continue;
            }
            if meta.is_dir() {
                if depth >= 6 {
                    return Err("漫画子目录超过 6 级，请改选内层文件夹".into());
                }
                dirs.push((path, depth + 1));
                continue;
            }
            if !meta.is_file() || !content::supported_image(&name) {
                skipped += 1;
                continue;
            }
            if meta.len() == 0 || meta.len() > 16 << 20 {
                return Err("有空图或单页超过 16 MiB，请先整理图片".into());
            }
            let length = meta.len() as usize;
            // Include room for the central directory and deterministic page names.
            size += length;
            if pages.len() >= 12000 || size + (pages.len() + 1) * 256 > content::FILE_LIMIT {
                return Err("漫画超过 12,000 页或 128 MiB，请分册导入".into());
            }
            let name = path
                .strip_prefix(&root)
                .map_err(|_| "无法确认文件所属目录")?
                .to_string_lossy()
                .replace('\\', "/");
            pages.push(Page {
                name,
                path,
                length,
                modified: meta.modified().ok(),
            });
        }
    }
    if pages.is_empty() {
        return Err("没有找到 JPG、PNG、GIF 或 WebP 图片".into());
    }
    pages.sort_by_cached_key(|p| (content::natural(&p.name), p.name.clone()));
    let title = root
        .file_name()
        .unwrap_or_default()
        .to_string_lossy()
        .chars()
        .take(130)
        .collect();
    Ok(Album {
        root,
        title,
        pages,
        size,
        skipped,
    })
}

impl Album {
    pub(super) fn archive(&self, stop: &Cancel) -> Result<Vec<u8>, String> {
        if scan(self.root.clone(), stop)?.pages != self.pages {
            return Err("目录内容已变化，请重新预览再成册".into());
        }
        let mut zip = zip::ZipWriter::new(Cursor::new(Vec::with_capacity(self.size)));
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored)
            .last_modified_time(zip::DateTime::default());
        for (i, page) in self.pages.iter().enumerate() {
            stop.check()?;
            for parent in page.path.ancestors().skip(1) {
                check_dir(parent)?;
                if parent == self.root {
                    break;
                }
            }
            if !page.path.symlink_metadata().is_ok_and(|m| {
                m.is_file()
                    && shelf_ui::regular(&m)
                    && m.len() == page.length as u64
                    && m.modified().ok() == page.modified
            }) {
                return Err("图片已移动或修改，请重新选择文件夹".into());
            }
            let bytes = content::read_binary(&page.path, page.length)?;
            if bytes.len() != page.length || runtime::decode_bitmap(&bytes, 32).is_err() {
                return Err(format!("第 {} 页过大或图片损坏，请检查后重新导入", i + 1));
            }
            let ext = page
                .path
                .extension()
                .unwrap_or_default()
                .to_string_lossy()
                .to_ascii_lowercase();
            zip.start_file(format!("{:05}.{ext}", i + 1), opts)
                .map_err(|_| "创建漫画页失败")?;
            zip.write_all(&bytes).map_err(|_| "写入漫画页失败")?;
        }
        stop.check()?;
        let bytes = zip.finish().map_err(|_| "无法合并漫画")?.into_inner();
        if bytes.len() > content::FILE_LIMIT {
            return Err("漫画包超过 128 MiB，请分册导入".into());
        }
        Ok(bytes)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_regular_pictures_in_natural_order_form_a_deterministic_book() {
        let tmp = std::env::temp_dir().join(format!("comic-{}", uuid::Uuid::new_v4()));
        fs::create_dir(&tmp).unwrap();
        let mut buffer = Cursor::new(vec![]);
        image::RgbaImage::new(5, 6)
            .write_to(&mut buffer, image::ImageFormat::Png)
            .unwrap();
        let bytes = buffer.into_inner();
        for n in ["10.png", "2.PNG", ".3.png", "1.txt"] {
            fs::write(tmp.join(n), &bytes).unwrap();
        }
        let stop = Cancel::default();
        let album = scan(tmp.clone(), &stop).unwrap();
        assert_eq!(album.pages[0].name, "2.PNG");
        assert_eq!(album.skipped, 2);
        let cbz = album.archive(&stop).unwrap();
        assert_eq!(album.archive(&stop).unwrap(), cbz);
        let doc = content::parse(&cbz, "cbz").unwrap();
        assert_eq!(doc.chapters.len(), 2);
        assert_eq!(doc.chapters[0].key, "00001.png");
        assert_eq!(content::picture(&cbz, "00001.png").unwrap(), bytes);
        fs::write(tmp.join("2.PNG"), b"changed").unwrap();
        assert!(album.archive(&stop).is_err());
        assert!(scan(tmp.clone(), &stop).unwrap().archive(&stop).is_err());
        for n in ["10.png", "2.PNG", ".3.png", "1.txt"] {
            fs::remove_file(tmp.join(n)).unwrap();
        }
        fs::remove_dir(tmp).unwrap();
    }
}
