import SharedCore
import SwiftUI
import UIKit
import XCTest
@testable import NuvioTV

/// Spec S5 4.1 (review r1 P2-2): the Settings subtitle preview's sample line stays on ONE line at the
/// largest size (40 sp, 222 %) with Bold and Background on, in every shipped language.
///
/// What is measured, and where it comes from (nothing is copied as a number):
/// - the view: `SubtitleStylePreviewLayout.sampleLine`, the same `AetherSubtitleLine` the preview
///   draws, so its font (`.system(size: fontPoints, weight: .bold)`) and the background box's
///   horizontal padding (`fontPoints × 0.25` per side) are the view's own;
/// - the style: `SubtitleStylePreviewLayout.resolvedStyle`, the preview's own rule (the Aether
///   overlay's mapping for a `SubtitleStylePreviewLayout.size.height`-tall area), at 40 sp, Bold on,
///   Background 100 %, Outline on;
/// - the limit: `SubtitleStylePreviewLayout.innerWidth`, the frame width less the inset the preview
///   puts on each side.
/// The line is hosted with `.fixedSize()` so it reports its single-line width instead of wrapping.
///
/// The copy is read from `Localizable.xcstrings` in the source tree (resolved from `#filePath`, like
/// `SettingsExplainerFitTests`): the test host runs in one locale.
///
/// Not covered here: the on-screen geometry in the simulator (G4), which needs a real measurement first.
@MainActor
final class SubtitleStylePreviewFitTests: XCTestCase {
    private static let locales = ["en", "de", "es", "fr", "it", "vi"]

    private var largestStyle: AetherSubtitleStyle {
        let style = SubtitleStyleState(textColor: 0xFFFF_FFFF, backgroundColor: 0xFF00_0000, outlineColor: 0xFF00_0000,
                                       outlineEnabled: true, outlineWidth: 2, bold: true,
                                       fontSizeSp: SubtitleSizeScale.shared.MAX_SP, bottomOffset: 20,
                                       stripSdh: false, useForcedSubtitles: false, showOnlyPreferredLanguages: false)
        return SubtitleStylePreviewLayout.resolvedStyle(style)
    }

    func testSampleFitsOnOneLineAtTheLargestSizeInEveryLanguage() throws {
        let catalog = try loadCatalog()
        let style = largestStyle
        XCTAssertTrue(style.bold)
        XCTAssertTrue(style.showsBackground)
        XCTAssertEqual(style.fontPoints, 61.05, accuracy: 0.01, "222 % at 360 points tall")
        var report: [String] = []
        for locale in Self.locales {
            let text = try translation(of: SubtitleStylePreviewLayout.sampleKey, in: locale, catalog: catalog)
            let size = measured(text, style: style)
            report.append("\(locale) '\(text)': width=\(Int(size.width.rounded())) height=\(Int(size.height.rounded())) limit=\(Int(SubtitleStylePreviewLayout.innerWidth))")
            XCTAssertLessThanOrEqual(size.width, SubtitleStylePreviewLayout.innerWidth,
                                     "\(locale): '\(text)' is \(Int(size.width.rounded())) pt wide at 222 % bold with the box")
        }
        let attachment = XCTAttachment(string: report.joined(separator: "\n"))
        attachment.name = "subtitle_preview_sample_widths"
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    /// Guards the measurement: the old 45-character French pangram must read as too wide, so the test
    /// above cannot pass by measuring nothing; and a one-line measurement is one line tall.
    func testMeasurementSeesOverflow() {
        let style = largestStyle
        let long = measured("Portez ce vieux whisky au juge blond qui fume", style: style)
        XCTAssertGreaterThan(long.width, SubtitleStylePreviewLayout.innerWidth, "measured \(long)")
        let short = measured("Ab", style: style)
        XCTAssertGreaterThan(short.width, 2 * style.fontPoints * 0.25, "the box padding alone")
        XCTAssertLessThan(short.height, style.fontPoints * 2, "one line")
    }

    /// The key the test reads is the one the app shows in English.
    func testEnglishSampleIsTheCatalogKey() {
        XCTAssertEqual(SubtitleStylePreviewLayout.sampleText, SubtitleStylePreviewLayout.sampleKey)
        XCTAssertEqual(SubtitleStylePreviewLayout.innerWidth,
                       SubtitleStylePreviewLayout.size.width - 2 * SubtitleStylePreviewLayout.horizontalInset)
    }

    // MARK: - Measurement

    private func measured(_ text: String, style: AetherSubtitleStyle) -> CGSize {
        let host = UIHostingController(rootView: SubtitleStylePreviewLayout.sampleLine(style: style, text: text).fixedSize())
        return host.sizeThatFits(in: CGSize(width: CGFloat.greatestFiniteMagnitude, height: .greatestFiniteMagnitude))
    }

    // MARK: - Catalog

    private var catalogURL: URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("NuvioTV/Localizable.xcstrings")
    }

    private func loadCatalog() throws -> [String: Any] {
        let data = try Data(contentsOf: catalogURL)
        let root = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        return try XCTUnwrap(root["strings"] as? [String: Any], "no strings in \(catalogURL.path)")
    }

    private func translation(of key: String, in locale: String, catalog: [String: Any]) throws -> String {
        let entry = try XCTUnwrap(catalog[key] as? [String: Any], "'\(key)' is not in the catalog")
        if locale == "en" { return key }
        let localizations = try XCTUnwrap(entry["localizations"] as? [String: Any], "'\(key)' has no translations")
        let unit = try XCTUnwrap((localizations[locale] as? [String: Any])?["stringUnit"] as? [String: Any],
                                 "'\(key)' has no \(locale) translation")
        return try XCTUnwrap(unit["value"] as? String)
    }
}
