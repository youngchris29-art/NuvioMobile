// swift-tools-version: 6.1
// NuvioAether: the only module in NuvioTV that imports AetherEngine (Aether Phase 1, 2026-11-01).
//
// MPVKit's `Libavutil` (FFmpeg 8.1.2) and Aether's `AetherLibavutil` (8.1.3 + patches) define the same
// inline functions with different bodies, and Clang refuses to load both in one compilation ("has
// different definitions in different modules"). Every file here that needs the engine writes
// `internal import AetherEngine`, and library evolution keeps it out of this module's interface, so the
// app only ever loads NuvioAether and sees fork-owned types. Never import MPVKit here.
import PackageDescription

let package = Package(
    name: "NuvioAether",
    platforms: [.tvOS(.v18), .iOS(.v18), .macOS(.v15)],
    // Dynamic (2026-11-02, link isolation): NuvioAether.framework is the only image that links the Aether
    // FFmpeg xcframeworks, so the app binary's libav* references can only bind to MPVKit's static
    // archives. As a static product, the app linked AetherLibav* itself and ld resolved mpv's FFmpeg
    // calls to Aether's dylibs (no network protocols: mpv could not open http://).
    products: [.library(name: "NuvioAether", type: .dynamic, targets: ["NuvioAether"])],
    dependencies: [
        // Pinned: Aether ships minors almost daily, and a bump is its own task with the fixture matrix
        // rerun (plan section 11).
        // Fork pin (2026-12-15): 7.71.2 plus four availability guards raised to tvOS 27.2 for the tvOS 27.3 SDK
        // (MetalFX). Drop the fork when the engine is bumped past 7.83.0. LGPL v3: the modified source stays public.
        .package(
            url: "https://github.com/youngchris29-art/AetherEngine",
            revision: "276200a96a21c1f44b8272afd9205cbc31695156",
            traits: ["TrueHDObjectAudio", "DTSXObjectAudio", "DualLayerDolbyVision"]
        ),
    ],
    targets: [
        .target(
            name: "NuvioAether",
            dependencies: [.product(name: "AetherEngine", package: "AetherEngine")],
            swiftSettings: [
                .swiftLanguageMode(.v5),
                // Library evolution is what makes `internal import AetherEngine` hide the engine's Clang
                // modules from the app (SE-0409): without it the binary swiftmodule still makes clients
                // load AetherLibavutil, which clashes with MPVKit's Libavutil (spike, 2026-11-01).
                .unsafeFlags(["-enable-library-evolution"]),
            ]
        ),
        .testTarget(
            name: "NuvioAetherTests",
            // The engine product is here only so tests can read `LoadOptions` fields (disk cache mapping).
            // The test target does not link MPVKit, so the Libavutil clash does not apply.
            dependencies: ["NuvioAether", .product(name: "AetherEngine", package: "AetherEngine")],
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
    ]
)
