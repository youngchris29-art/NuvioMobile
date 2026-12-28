import SharedCore
import SwiftUI
import UIKit
import XCTest
@testable import NuvioTV

/// The laid-out size of a trailer card, with and without the description line.
@MainActor
final class TrailerThumbCardLayoutTests: XCTestCase {

    /// A Vimeo key has no thumbnail URL, so hosting the card loads nothing.
    private func size(description: String?, cardSize: CGSize, reserves: Bool = false) -> CGSize {
        let trailer = MetaTrailer(id: "t", key: "1", name: "Official Trailer", site: "Vimeo", size: nil,
                                  type: "Trailer", official: true, publishedAt: "2024-05-01", seasonNumber: nil,
                                  displayName: nil, language: nil, typeProvided: true,
                                  descriptionText: description)
        let host = UIHostingController(rootView: TrailerThumbCard(trailer: trailer, isResolving: false,
                                                                  cardSize: cardSize,
                                                                  reservesDescriptionLine: reserves))
        return host.sizeThatFits(in: CGSize(width: 1000, height: CGFloat.greatestFiniteMagnitude))
    }

    func testTheDescriptionAddsAtMostOneLineAndNeverWidensTheCard() {
        let line = Theme.Font.uiFont(for: .caption2).lineHeight
        for appleStyle in [false, true] {
            let cardSize = DetailWideCard.metrics(appleStyle: appleStyle).size
            let plain = size(description: nil, cardSize: cardSize)
            let again = size(description: nil, cardSize: cardSize)
            let short = size(description: "First look", cardSize: cardSize)
            let long = size(description: String(repeating: "long words ", count: 28), cardSize: cardSize)

            for measured in [plain, again, short, long] {
                XCTAssertEqual(measured.width, cardSize.width, accuracy: 0.5, "apple=\(appleStyle)")
            }
            XCTAssertEqual(plain.height, again.height, accuracy: 0.5, "apple=\(appleStyle)")
            XCTAssertGreaterThan(short.height, plain.height, "apple=\(appleStyle)")
            XCTAssertLessThanOrEqual(short.height - plain.height, line.rounded(.up) + Theme.Spacing.sm + 1,
                                     "apple=\(appleStyle)")
            XCTAssertEqual(long.height, short.height, accuracy: 0.5, "apple=\(appleStyle)")

            // On a mixed shelf every card has the described card's height.
            let reserved = size(description: nil, cardSize: cardSize, reserves: true)
            XCTAssertEqual(reserved.height, short.height, accuracy: 0.5, "apple=\(appleStyle)")
            XCTAssertEqual(size(description: "First look", cardSize: cardSize, reserves: true).height, short.height,
                           accuracy: 0.5, "apple=\(appleStyle)")
        }
    }
}
