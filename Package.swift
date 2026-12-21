// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "MagnusSDK",
    platforms: [.iOS(.v13), .macOS(.v10_15)],
    products: [
        .library(name: "MagnusSDK", targets: ["MagnusSDK"])
    ],
    targets: [
        .target(name: "MagnusSDK", resources: [.copy("PrivacyInfo.xcprivacy")]),
        .testTarget(name: "MagnusSDKTests", dependencies: ["MagnusSDK"])
    ]
)
