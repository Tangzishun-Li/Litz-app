import AppKit
import SwiftUI

enum CatIcon: String, CaseIterable {
    case paws = "Litz", flowers = "litz_flowers", music = "litz_music", stretch = "litz_stretch"

    static let preference = "LitzMac.appIcon"
    var title: String {
        switch self {
        case .paws: return "搓手手"
        case .flowers: return "捧花"
        case .music: return "听音乐"
        case .stretch: return "伸懒腰"
        }
    }

    @MainActor private static let images: [CatIcon: NSImage] = {
        var result: [CatIcon: NSImage] = [:]
        for icon in CatIcon.allCases {
            if let url = Bundle.main.url(forResource: icon.rawValue, withExtension: "png") {
                result[icon] = NSImage(contentsOf: url)
            }
        }
        return result
    }()

    @MainActor var image: NSImage? { Self.images[self] }
}

struct Logo: View {
    let size: CGFloat
    @AppStorage(CatIcon.preference) private var icon = CatIcon.paws

    var body: some View {
        Group {
            if let picture = icon.image ?? CatIcon.paws.image {
                Image(nsImage: picture).resizable().interpolation(.high)
            } else {
                Image(systemName: "pawprint.fill").foregroundStyle(Color.foam)
                    .frame(width: size, height: size).background(Color.navy)
            }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }
}

struct Block<Content: View>: View {
    let tone: Color
    let spacing: CGFloat
    let inset: CGFloat
    let content: Content

    init(_ color: Color = .panel, spacing: CGFloat = 14, inset: CGFloat = 20,
         @ViewBuilder content: () -> Content) {
        self.tone = color
        self.spacing = spacing
        self.inset = inset
        self.content = content()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: spacing) { content }
            .padding(inset)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(tone, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
    }
}

struct Heading: View {
    let label: String
    let icon: String
    var color: Color = .tide

    init(_ label: String, _ icon: String, color: Color = .tide) {
        self.label = label
        self.icon = icon
        self.color = color
    }

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: icon).font(.system(size: 15, weight: .medium)).foregroundStyle(color)
            Text(label).font(.wen(18)).lineLimit(1)
        }
    }
}

struct RoundButton: View {
    let icon: String
    let label: String
    var prominent = false
    let action: () -> Void

    @Environment(\.isEnabled) private var enabled
    @State private var hovered = false

    var body: some View {
        Button(action: action) {
            Image(systemName: icon).font(.system(size: 15, weight: .semibold))
                .frame(width: 34, height: 34)
                .foregroundStyle(prominent ? Color.foam : Color.ink)
                .background(prominent ? Color.navy : (hovered ? Color.sea : Color.paper), in: Circle())
                .opacity(enabled ? 1 : 0.5)
                .contentShape(Circle())
        }.buttonStyle(.plain).help(label).accessibilityLabel(label)
            .onHover { hovered = $0 }
    }
}

struct InlineLink: View {
    let title: String
    let action: () -> Void

    init(_ label: String, action: @escaping () -> Void) {
        title = label
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: 4) {
                Text(title)
                Image(systemName: "chevron.right").font(.system(size: 10, weight: .semibold))
            }
            .font(.system(size: 13, weight: .medium)).foregroundStyle(Color.tide)
        }
        .buttonStyle(.plain)
    }
}

struct Primary: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.system(size: 13, weight: .semibold))
            .foregroundStyle(Color.white)
            .padding(.horizontal, 16).padding(.vertical, 9)
            .background(Color(0x087865), in: Capsule())
            .opacity(!enabled ? 0.5 : configuration.isPressed ? 0.72 : 1)
            .contentShape(Capsule())
    }
}

struct EmptyRow: View {
    let icon: String
    let text: String

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: icon).font(.title3)
            Text(text).fixedSize(horizontal: false, vertical: true)
        }
        .foregroundStyle(Color.quiet)
        .font(.system(size: 13.5))
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.vertical, 8)
    }
}

struct FinePrint: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text).font(.system(size: 13)).lineSpacing(3)
            .foregroundStyle(Color.quiet).fixedSize(horizontal: false, vertical: true)
    }
}

struct Cut: View {
    var body: some View { Rectangle().fill(Color.rule).frame(height: 1) }
}

struct TrendPlot: View {
    let values: [Double?]
    var secondary: [Double?] = []
    var primaryColor: Color = .foam
    var dark = true

    var body: some View {
        Canvas { context, size in
            for n in 0...4 {
                let height = CGFloat(n) / 4 * size.height
                var rule = Path()
                rule.move(to: CGPoint(x: 0, y: height))
                rule.addLine(to: CGPoint(x: size.width, y: height))
                context.stroke(rule, with: .color((dark ? Color.white : Color.quiet).opacity(0.15)),
                               style: StrokeStyle(lineWidth: 0.7, dash: [3, 4]))
            }
            func trace(_ array: [Double?], color: Color, fill: Bool) {
                guard !array.isEmpty else { return }
                var points = [CGPoint]()
                func draw() {
                    guard let start = points.first, let end = points.last else { return }
                    var line = Path()
                    line.move(to: start)
                    for p in points.dropFirst() { line.addLine(to: p) }
                    context.stroke(line, with: .color(color),
                                   style: StrokeStyle(lineWidth: 2.2, lineCap: .round, lineJoin: .round))
                    if fill {
                        line.addLine(to: CGPoint(x: end.x, y: size.height))
                        line.addLine(to: CGPoint(x: start.x, y: size.height))
                        line.closeSubpath()
                        context.fill(line, with: .linearGradient(Gradient(colors: [color.opacity(0.34), color.opacity(0)]),
                                                                startPoint: .zero, endPoint: CGPoint(x: 0, y: size.height)))
                    }
                    let dot = CGRect(x: end.x - 3, y: end.y - 3, width: 6, height: 6)
                    context.fill(Path(ellipseIn: dot), with: .color(color))
                    points.removeAll(keepingCapacity: true)
                }
                for (index, item) in array.enumerated() {
                    guard let value = item else { draw(); continue }
                    let width = CGFloat(max(12, array.count) - 1)
                    let x = size.width * (1 - CGFloat(array.count - 1 - index) / width)
                    points.append(CGPoint(x: x, y: size.height * (1 - CGFloat(value / 100))))
                }
                draw()
            }
            trace(values, color: primaryColor, fill: true)
            trace(secondary, color: .lilac, fill: false)
        }
        .accessibilityHidden(true)
    }
}
