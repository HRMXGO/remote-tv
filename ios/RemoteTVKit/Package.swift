// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "RemoteTVKit",
    platforms: [
        .iOS(.v18),
        .macOS(.v15)
    ],
    products: [
        .library(
            name: "RemoteTVKit",
            targets: ["RemoteTVKit"]
        )
    ],
    targets: [
        .target(
            name: "RemoteTVKit",
            path: "Sources/RemoteTVKit",
            swiftSettings: [
                .swiftLanguageMode(.v6)
            ]
        ),
        .executableTarget(
            name: "RemoteTVKitVerifier",
            dependencies: ["RemoteTVKit"],
            path: "Sources/RemoteTVKitVerifier",
            swiftSettings: [
                .swiftLanguageMode(.v6)
            ]
        ),
        .testTarget(
            name: "RemoteTVKitTests",
            dependencies: ["RemoteTVKit"],
            path: "Tests/RemoteTVKitTests",
            swiftSettings: [
                .swiftLanguageMode(.v6)
            ]
        )
    ]
)
