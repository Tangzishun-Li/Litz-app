import CoreImage
import Foundation

/// Decodes one deliberately pasted local image. No camera, photo library, network
/// address, pasteboard listener, upload or file selection is involved.
enum PCCodeImage {
    static func read(_ bytes: Data) -> String? {
        guard bytes.count <= 8 * 1024 * 1024, let image = CIImage(data: bytes),
              image.extent.width >= 1, image.extent.width <= 4096,
              image.extent.height >= 1, image.extent.height <= 4096,
              let scanner = CIDetector(ofType: CIDetectorTypeQRCode, context: nil,
                                       options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]) else { return nil }
        let codes = scanner.features(in: image).compactMap { ($0 as? CIQRCodeFeature)?.messageString }
        return codes.count == 1 ? codes.first : nil
    }
}
