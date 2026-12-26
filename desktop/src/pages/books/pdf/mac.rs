use super::{fit, Reply, FAILED, INVALID};
use objc2_core_foundation::{CFData, CFRetained, CGPoint, CGRect, CGSize};
use objc2_core_graphics::{
    CGBitmapContextCreate, CGColorSpace, CGContext, CGDataProvider, CGImageAlphaInfo, CGPDFBox,
    CGPDFDocument, CGPDFPage,
};

pub(super) struct File(CFRetained<CGPDFDocument>);

impl File {
    pub(super) fn open(raw: &[u8]) -> Result<Self, String> {
        let data = CFData::from_bytes(raw);
        let provider = CGDataProvider::with_cf_data(Some(&data)).ok_or(INVALID)?;
        let doc = CGPDFDocument::with_provider(Some(&provider)).ok_or(INVALID)?;
        if !CGPDFDocument::is_unlocked(Some(&doc)) {
            return Err(INVALID.into());
        }
        Ok(Self(doc))
    }
    pub(super) fn count(&self) -> usize {
        CGPDFDocument::number_of_pages(Some(&self.0))
    }
    pub(super) fn raster(&self, index: usize, longest: u32) -> Reply {
        let page = CGPDFDocument::page(Some(&self.0), index + 1).ok_or(FAILED)?;
        let bounds = CGPDFPage::box_rect(Some(&page), CGPDFBox::CropBox);
        let (mut w, mut h) = (bounds.size.width, bounds.size.height);
        if CGPDFPage::rotation_angle(Some(&page)).rem_euclid(180) == 90 {
            std::mem::swap(&mut w, &mut h);
        }
        let (width, height) = fit(w, h, longest)?;
        let rect = CGRect::new(
            CGPoint::new(0., 0.),
            CGSize::new(width.into(), height.into()),
        );
        let space = CGColorSpace::new_device_rgb().ok_or(FAILED)?;
        let mut image = image::RgbaImage::new(width, height);
        {
            // SAFETY: a bounded, initialized RGBA buffer of width * height * 4
            // bytes stays at a fixed address until this bitmap context drops.
            let bitmap = unsafe {
                CGBitmapContextCreate(
                    image.as_mut_ptr().cast(),
                    width as usize,
                    height as usize,
                    8,
                    width as usize * 4,
                    Some(&space),
                    CGImageAlphaInfo::PremultipliedLast.0,
                )
            }
            .ok_or(FAILED)?;
            CGContext::set_rgb_fill_color(Some(&bitmap), 1., 1., 1., 1.);
            CGContext::fill_rect(Some(&bitmap), rect);
            let transform =
                CGPDFPage::drawing_transform(Some(&page), CGPDFBox::CropBox, rect, 0, true);
            CGContext::concat_ctm(Some(&bitmap), transform);
            CGContext::draw_pdf_page(Some(&bitmap), Some(&page));
        }
        Ok(image)
    }
}
