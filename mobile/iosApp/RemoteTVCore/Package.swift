// swift-tools-version: 6.0
// Pure-Swift pieces of the iOS phone-brain app that do not need the KMP `Shared` framework:
// the Foundation Models adapter core, the Control Center quick-key sender, secret storage,
// the gadget BLE provisioning codec. Builds and runs with Command Line Tools on macOS.
import PackageDescription

let package = Package(
    name: "RemoteTVCore",
    platforms: [.iOS(.v18), .macOS(.v15)],
    products: [
        .library(name: "RemoteTVCore", targets: ["RemoteTVCore"]),
    ],
    targets: [
        .target(name: "RemoteTVCore"),
        .executableTarget(name: "RemoteTVCoreVerifier", dependencies: ["RemoteTVCore"]),
    ]
)
