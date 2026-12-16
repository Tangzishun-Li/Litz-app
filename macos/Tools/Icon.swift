import AppKit

/// macOS iconset rendered from the same 1024-point swallow master as the Android app.
@main
struct ExportIcons {
    static func main() throws {
        let argv = CommandLine.arguments
        guard argv.count == 3, let master = NSImage(contentsOfFile: argv[1]) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        let destination = URL(fileURLWithPath: argv[2], isDirectory: true)
        for edge in [16, 32, 128, 256, 512] {
            for scale in 1...2 {
                let size = edge * scale
                let box = NSRect(x: 0, y: 0, width: CGFloat(size), height: CGFloat(size))
                guard let bitmap = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: size, pixelsHigh: size,
                        bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                        colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0),
                      let context = NSGraphicsContext(bitmapImageRep: bitmap)
                else { throw CocoaError(.fileWriteUnknown) }

                NSGraphicsContext.saveGraphicsState()
                NSGraphicsContext.current = context
                context.imageInterpolation = .high
                context.cgContext.clear(box)
                let inset = size < 64 ? CGFloat(1) : CGFloat(size) * 0.092
                let frame = box.insetBy(dx: inset, dy: inset)
                let r = frame.width * 0.225
                let clip = NSBezierPath(roundedRect: frame, xRadius: r, yRadius: r)
                clip.addClip()
                master.draw(in: frame, from: .zero, operation: .sourceOver, fraction: 1)
                NSGraphicsContext.restoreGraphicsState()
                guard let png = bitmap.representation(using: .png, properties: [:]) else {
                    throw CocoaError(.fileWriteUnknown)
                }
                let suffix = scale == 2 ? "@2x" : ""
                try png.write(to: destination.appendingPathComponent("icon_\(edge)x\(edge)\(suffix).png"))
            }
        }
    }
}
