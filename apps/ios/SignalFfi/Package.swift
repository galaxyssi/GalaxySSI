// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "GalaxySSISignalFfi",
    platforms: [.iOS(.v15)],
    products: [.library(name: "GalaxySSISignalFfi", targets: ["LibSignalFfi"])],
    targets: [.binaryTarget(
        name: "LibSignalFfi",
        url: "https://build-artifacts.signal.org/libraries/libsignal-client-ios-build-v0.109.1.xcframework.zip",
        checksum: "922e59d4f44bee00d5690a36a9bc82975f6c855f697b31adf1ca8e028626b1c3"
    )]
)
