import SwiftUI
import AppKit

extension Color {
    init(_ rgb: UInt32) {
        self.init(.sRGB, red: Double((rgb >> 16) & 255) / 255,
                  green: Double((rgb >> 8) & 255) / 255, blue: Double(rgb & 255) / 255)
    }

    static func adaptive(_ day: UInt32, _ night: UInt32) -> Color {
        func ns(_ rgb: UInt32) -> NSColor {
            NSColor(srgbRed: CGFloat((rgb >> 16) & 255) / 255,
                    green: CGFloat((rgb >> 8) & 255) / 255, blue: CGFloat(rgb & 255) / 255, alpha: 1)
        }
        let a = ns(day), b = ns(night)
        return Color(nsColor: NSColor(name: nil) { appearance in
            appearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua ? b : a
        })
    }

    static let paper = adaptive(0xf2f4f8, 0x101925)
    static let rail = adaptive(0xfafbfD, 0x141f2f)
    static let panel = adaptive(0xffffff, 0x1f2e42)
    static let ink = adaptive(0x19283d, 0xe6edf4)
    static let quiet = adaptive(0x617086, 0xb0c0d4)
    static let rule = adaptive(0xe1e6ef, 0x314257)
    static let tide = adaptive(0x087865, 0x85ddc4)
    static let plum = adaptive(0x765286, 0xe1bcec)
    static let copper = adaptive(0xac482d, 0xffbd99)
    static let sea = adaptive(0xd9f2e9, 0x133f3b)
    static let rose = adaptive(0xeee6f4, 0x392d4c)
    static let melon = adaptive(0xfce9dd, 0x483328)
    static let navy = Color(0x17283e)
    static let foam = Color(0x85ddc4)
    static let apricot = Color(0xffbd99)
    static let cloud = Color(0xa8b8ce)
    static let lilac = Color(0xabbcff)
}

extension Font {
    static func wen(_ size: CGFloat) -> Font {
        .custom("LXGWWenKai-Medium", fixedSize: size)
    }
    static func digits(_ size: CGFloat, weight: Font.Weight = .semibold) -> Font {
        .system(size: size, weight: weight, design: .rounded).monospacedDigit()
    }
}

struct UsageArc: View {
    let value: Double?
    let color: Color
    var weight: CGFloat = 5

    var body: some View {
        ZStack {
            Circle().stroke(color.opacity(0.18), lineWidth: weight)
            if let value {
                Circle().trim(from: 0, to: CGFloat(min(1, max(0, value / 100))))
                    .stroke(color, style: StrokeStyle(lineWidth: weight, lineCap: .round))
                    .rotationEffect(.degrees(-90))
            }
        }.accessibilityHidden(true)
    }
}

struct TrackBar: View {
    let percent: Double?
    let ink: Color
    var height: CGFloat = 5

    var body: some View {
        GeometryReader { proxy in
            ZStack(alignment: .leading) {
                Capsule().fill(ink.opacity(0.15))
                if let percent {
                    Capsule().fill(ink)
                        .frame(width: proxy.size.width * CGFloat(min(1, max(0, percent / 100))))
                }
            }
        }
        .frame(height: height)
        .accessibilityHidden(true)
    }
}

extension CardTint {
    var background: Color {
        switch self {
        case .navy: return Color(0x17283e)
        case .sea: return Color(0xd9f2e9)
        case .apricot: return Color(0xfce9dd)
        case .orchid: return Color(0xeee6f4)
        }
    }
    var foreground: Color {
        switch self {
        case .navy: return .white
        case .sea: return Color(0x13453b)
        case .apricot: return Color(0x733326)
        case .orchid: return Color(0x493c5e)
        }
    }
    var accent: Color {
        switch self {
        case .navy: return .foam
        case .sea: return Color(0x087865)
        case .apricot: return Color(0xac482d)
        case .orchid: return Color(0x765286)
        }
    }
}
