use super::{fit, Reply, FAILED, INVALID};
use windows::{
    Data::Pdf::{PdfDocument, PdfPageRenderOptions},
    Storage::Streams::{DataReader, DataWriter, InMemoryRandomAccessStream},
    Win32::System::WinRT::{RoInitialize, RoUninitialize, RO_INIT_MULTITHREADED},
};

struct Apartment;
impl Drop for Apartment {
    fn drop(&mut self) {
        // SAFETY: created only after successful initialization on this worker.
        unsafe {
            RoUninitialize();
        }
    }
}
pub(super) struct File {
    doc: PdfDocument,
    count: usize,
    _source: InMemoryRandomAccessStream,
    _runtime: Apartment,
}
impl File {
    pub(super) fn open(raw: &[u8]) -> Result<Self, String> {
        // SAFETY: this is the dedicated renderer thread. It owns all WinRT values
        // and the apartment guard is dropped last, on this same thread.
        unsafe { RoInitialize(RO_INIT_MULTITHREADED) }.map_err(|_| "不能启动系统 PDF 引擎")?;
        let runtime = Apartment;
        let input = InMemoryRandomAccessStream::new().map_err(|_| INVALID)?;
        let sink = input.GetOutputStreamAt(0).map_err(|_| INVALID)?;
        let writer = DataWriter::CreateDataWriter(&sink).map_err(|_| INVALID)?;
        for chunk in raw.chunks(1 << 20) {
            writer.WriteBytes(chunk).map_err(|_| INVALID)?;
            let stored = writer
                .StoreAsync()
                .and_then(|op| op.get())
                .map_err(|_| INVALID)?;
            if stored as usize != chunk.len() {
                return Err(INVALID.into());
            }
        }
        writer
            .FlushAsync()
            .and_then(|op| op.get())
            .map_err(|_| INVALID)?;
        writer.DetachStream().map_err(|_| INVALID)?;
        input.Seek(0).map_err(|_| INVALID)?;
        let doc = PdfDocument::LoadFromStreamAsync(&input)
            .and_then(|op| op.get())
            .map_err(|_| INVALID)?;
        let count = doc.PageCount().map_err(|_| INVALID)? as usize;
        Ok(Self {
            doc,
            count,
            _source: input,
            _runtime: runtime,
        })
    }
    pub(super) fn count(&self) -> usize {
        self.count
    }
    pub(super) fn raster(&self, index: usize, longest: u32) -> Reply {
        let page = self.doc.GetPage(index as u32).map_err(|_| FAILED)?;
        let size = page.Size().map_err(|_| FAILED)?;
        let (w, h) = fit(f64::from(size.Width), f64::from(size.Height), longest)?;
        let opt = PdfPageRenderOptions::new().map_err(|_| FAILED)?;
        opt.SetDestinationWidth(w).map_err(|_| FAILED)?;
        opt.SetDestinationHeight(h).map_err(|_| FAILED)?;
        let buffer = InMemoryRandomAccessStream::new().map_err(|_| FAILED)?;
        let outcome = page
            .RenderWithOptionsToStreamAsync(&buffer, &opt)
            .and_then(|op| op.get());
        let _ = page.Close();
        outcome.map_err(|_| FAILED)?;
        let length = buffer.Size().map_err(|_| FAILED)?;
        if !(1..=20 << 20).contains(&length) {
            return Err(FAILED.into());
        }
        let input = buffer.GetInputStreamAt(0).map_err(|_| FAILED)?;
        let reader = DataReader::CreateDataReader(&input).map_err(|_| FAILED)?;
        let read = reader
            .LoadAsync(length as u32)
            .and_then(|op| op.get())
            .map_err(|_| FAILED)?;
        if u64::from(read) != length {
            return Err(FAILED.into());
        }
        let mut bytes = vec![0; read as usize];
        reader.ReadBytes(&mut bytes).map_err(|_| FAILED)?;
        // Decode only the bounded bitmap just produced by the system renderer.
        let mut dec = image::ImageReader::new(std::io::Cursor::new(bytes))
            .with_guessed_format()
            .map_err(|_| FAILED)?;
        let mut limits = image::Limits::default();
        limits.max_image_width = Some(2048);
        limits.max_image_height = Some(2048);
        limits.max_alloc = Some(48 << 20);
        dec.limits(limits);
        Ok(dec.decode().map_err(|_| FAILED)?.to_rgba8())
    }
}
