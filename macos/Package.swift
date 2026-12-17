// swift-tools-version: 5.9
import PackageDescription

// SwiftPM exercises the same Foundation and Darwin code that both executables use.
let package = Package(
    name: "LitzMac",
    platforms: [.macOS(.v14)],
    targets: [
        .target(name: "LitzCore", path: "Core"),
        .target(name: "LitzComputer", path: "Computer"),
        .testTarget(name: "LitzCoreTests", dependencies: ["LitzCore", "LitzComputer"], path: "Tests"),
    ]
)
