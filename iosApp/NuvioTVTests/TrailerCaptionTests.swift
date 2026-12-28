import XCTest
@testable import NuvioTV

/// Detail trailer cards: the second caption line drops a type that only repeats the title.
final class TrailerCaptionTests: XCTestCase {
    func testTypeAndYearWhenTheTitleDiffers() {
        XCTAssertEqual(TrailerCaption.metaLine(title: "Official Trailer", type: "Trailer", publishedAt: "2024-05-01",
                                               trailerWord: "Trailer"),
                       "Trailer \u{2022} 2024")
        XCTAssertEqual(TrailerCaption.metaLine(title: "Official Trailer", type: "Trailer", publishedAt: nil,
                                               trailerWord: "Trailer"), "Trailer")
        XCTAssertEqual(TrailerCaption.metaLine(title: "Official Trailer", type: "Trailer", publishedAt: "",
                                               trailerWord: "Trailer"), "Trailer")
    }

    func testRepeatedTypeIsDroppedAndTheYearKept() {
        XCTAssertEqual(TrailerCaption.metaLine(title: "Trailer", type: "Trailer", publishedAt: "2019-01-01",
                                               trailerWord: "Trailer"), "2019")
        XCTAssertEqual(TrailerCaption.metaLine(title: "  trailer ", type: "Trailer", publishedAt: "2019",
                                               trailerWord: "Trailer"), "2019")
    }

    func testRepeatedTypeWithoutYearHidesTheLine() {
        XCTAssertNil(TrailerCaption.metaLine(title: "Trailer", type: "Trailer", publishedAt: nil,
                                             trailerWord: "Trailer"))
        XCTAssertNil(TrailerCaption.metaLine(title: "TRAILER", type: " trailer ", publishedAt: "  ",
                                             trailerWord: "Trailer"))
    }

    func testEmptyTypeNeverShowsABullet() {
        XCTAssertEqual(TrailerCaption.metaLine(title: "Teaser 2", type: "", publishedAt: "2020-02-02",
                                               trailerWord: "Trailer"), "2020")
        XCTAssertNil(TrailerCaption.metaLine(title: "Teaser 2", type: "", publishedAt: nil, trailerWord: "Trailer"))
    }

    func testRawTrailerTypeIsShownTranslated() {
        XCTAssertEqual(french(title: "Official Trailer", type: "Trailer"), "Bande-annonce")
        XCTAssertEqual(french(title: "Official Trailer", type: " trailer ", publishedAt: "2024-05-01"),
                       "Bande-annonce \u{2022} 2024")
    }

    func testTitleEqualToTheRawOrTranslatedWordDropsTheType() {
        XCTAssertNil(french(title: "Trailer", type: "Trailer"))
        XCTAssertNil(french(title: " bande-annonce ", type: "Trailer"))
        XCTAssertEqual(french(title: "Bande-annonce", type: "Trailer", publishedAt: "2024"), "2024")
    }

    func testOtherTypesAreUntouched() {
        for type in ["Teaser", "Clip", "Featurette"] {
            XCTAssertEqual(french(title: "Bande-annonce", type: type), type)
        }
    }

    private func french(title: String, type: String, publishedAt: String? = nil) -> String? {
        TrailerCaption.metaLine(title: title, type: type, publishedAt: publishedAt, trailerWord: "Bande-annonce")
    }
}
