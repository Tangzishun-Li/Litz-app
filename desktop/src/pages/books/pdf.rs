//! PDF pages are decoded on one worker that owns the platform document.
//! Commands contain only the zero-based page number and a bounded output size.
use super::content::{Chapter, Document, FILE_LIMIT};
use image::RgbaImage;
use std::{io::Cursor, sync::mpsc, time::Duration};

#[cfg(windows)]
#[path = "pdf/win.rs"]
mod native;
#[cfg(target_os = "macos")]
#[path = "pdf/mac.rs"]
mod native;

const INVALID: &str = "无法打开 PDF，请检查是否为完整且不需要密码的文档";
const FAILED: &str = "无法显示这一页，请重试或重新打开 PDF";
type Reply = Result<RgbaImage, String>;

#[derive(Clone)]
pub(crate) struct Pages {
    send: mpsc::SyncSender<Request>,
    count: usize,
}
struct Request {
    page: usize,
    longest: u32,
    answer: mpsc::Sender<Reply>,
}

impl Pages {
    pub(super) fn render(&self, page: usize, longest: u32) -> Reply {
        if page >= self.count {
            return Err(FAILED.into());
        }
        let (answer, receive) = mpsc::channel();
        self.send
            .try_send(Request {
                page,
                longest: longest.clamp(128, 2048),
                answer,
            })
            .map_err(|_| FAILED)?;
        receive
            .recv_timeout(Duration::from_secs(40))
            .map_err(|_| FAILED)?
    }
    pub(super) fn cover(&self) -> Result<Vec<u8>, String> {
        let img = self.render(0, 480)?;
        let mut out = Cursor::new(vec![]);
        img.write_to(&mut out, image::ImageFormat::Png)
            .map_err(|_| FAILED)?;
        Ok(out.into_inner())
    }
}

fn fit(w: f64, h: f64, size: u32) -> Result<(u32, u32), String> {
    if !w.is_finite() || !h.is_finite() || w <= 0. || h <= 0. {
        return Err(FAILED.into());
    }
    let scale = f64::from(size.clamp(128, 2048)) / w.max(h);
    let px = |v: f64| (v * scale).round().clamp(1., 2048.) as u32;
    Ok((px(w), px(h)))
}

#[cfg(any(windows, target_os = "macos"))]
fn run(
    raw: Vec<u8>,
    ready: mpsc::Sender<Result<usize, String>>,
    requests: mpsc::Receiver<Request>,
) {
    let file = match native::File::open(&raw) {
        Ok(file) => file,
        Err(e) => {
            let _ = ready.send(Err(e));
            return;
        }
    };
    drop(raw);
    let count = file.count();
    if !(1..=30000).contains(&count) {
        let _ = ready.send(Err("PDF 没有可显示的页面或超过 30,000 页".into()));
        return;
    }
    if ready.send(Ok(count)).is_err() {
        return;
    }
    while let Ok(r) = requests.recv() {
        let _ = r.answer.send(file.raster(r.page, r.longest));
    }
}
#[cfg(not(any(windows, target_os = "macos")))]
fn run(_: Vec<u8>, ready: mpsc::Sender<Result<usize, String>>, _: mpsc::Receiver<Request>) {
    let _ = ready.send(Err("当前系统未提供可用的 PDF 阅读引擎".into()));
}

pub(super) fn open(bytes: &[u8]) -> Result<Document, String> {
    if bytes.len() > FILE_LIMIT
        || !bytes[..bytes.len().min(1024)]
            .windows(5)
            .any(|p| p == b"%PDF-")
    {
        return Err(INVALID.into());
    }
    let raw = bytes.to_vec();
    let (ready, wait) = mpsc::channel();
    let (send, requests) = mpsc::sync_channel(4);
    std::thread::Builder::new()
        .name("book-page-renderer".into())
        .spawn(move || run(raw, ready, requests))
        .map_err(|_| "暂不能启动 PDF 阅读器")?;
    let count = wait
        .recv_timeout(Duration::from_secs(40))
        .map_err(|_| INVALID)??;
    let chapters = (0..count)
        .map(|page| {
            let key = page.to_string();
            Chapter {
                title: format!("第 {} 页", page + 1),
                key: key.clone(),
                pictures: vec![(0, key, String::new())],
                ..Default::default()
            }
        })
        .collect();
    Ok(Document {
        chapters,
        pdf: Some(Pages { send, count }),
        cover: Some("0".into()),
        ..Default::default()
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(any(windows, target_os = "macos"))]
    fn pair() -> Vec<u8> {
        use std::fmt::Write as _;
        let mut pdf = "%PDF-1.4\n".to_string();
        let mut offsets = vec![];
        let red = "0.9 0.1 0.1 rg 0 0 200 300 re f\n";
        let blue = "0.1 0.1 0.9 rg 0 0 300 200 re f\n";
        let sections=[
            "<< /Type /Catalog /Pages 2 0 R >>".into(),
            "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>".into(),
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 300] /Resources << >> /Contents 5 0 R >>".into(),
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 200] /Resources << >> /Contents 6 0 R >>".into(),
            format!("<< /Length {} >>\nstream\n{red}endstream",red.len()),
            format!("<< /Length {} >>\nstream\n{blue}endstream",blue.len()),
        ];
        for (i, item) in sections.iter().enumerate() {
            offsets.push(pdf.len());
            writeln!(pdf, "{} 0 obj\n{}\nendobj", i + 1, item).unwrap();
        }
        let start = pdf.len();
        pdf.push_str("xref\n0 7\n0000000000 65535 f \n");
        for offset in offsets {
            writeln!(pdf, "{offset:010} 00000 n ").unwrap();
        }
        writeln!(
            pdf,
            "trailer\n<< /Size 7 /Root 1 0 R >>\nstartxref\n{start}\n%%EOF"
        )
        .unwrap();
        pdf.into_bytes()
    }
    #[test]
    fn reject_invalid_document_and_bound_dimensions() {
        assert!(open(b"invalid").is_err());
        assert!(fit(0., 2., 512).is_err() && fit(1., f64::NAN, 512).is_err());
        assert_eq!(fit(400., 200., 4096).unwrap(), (2048, 1024));
    }
    #[cfg(any(windows, target_os = "macos"))]
    #[test]
    fn native_engine_renders_both_orientations_and_uses_phone_page_keys() {
        let data = pair();
        let paper = super::super::content::parse(&data, "pdf").unwrap();
        assert_eq!(paper.chapters.len(), 2);
        assert_eq!(paper.chapters[1].key, "1");
        let p = paper.pdf.unwrap();
        let first = p.render(0, 300).unwrap();
        assert_eq!(first.dimensions(), (200, 300));
        let red = first.get_pixel(100, 100);
        assert!(red[0] > red[2]);
        let second = p.render(1, 300).unwrap();
        assert_eq!(second.dimensions(), (300, 200));
        let blue = second.get_pixel(100, 100);
        assert!(blue[2] > blue[0]);
        assert!(p.render(2, 300).is_err());
        assert!(p.cover().unwrap().starts_with(b"\x89PNG"));
        assert!(open(b"%PDF-1.4\n%%EOF").is_err());
    }
}
