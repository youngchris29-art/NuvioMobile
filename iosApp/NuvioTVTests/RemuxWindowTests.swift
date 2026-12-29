import XCTest
import Libavformat
import Libavutil
@testable import NuvioTV

/// The two halves of the freeze before the end after a seek: which requests wake the remux worker
/// (`RemuxWindow`), and the I/O error FFmpeg keeps on the input across a seek (`RemuxInputError`).
final class RemuxWindowTests: XCTestCase {

    private func assertCovers(_ expected: Bool, _ indices: [Int], producing: Int, pending: Int? = nil,
                              parked: Bool = false, file: StaticString = #filePath, line: UInt = #line) {
        for idx in indices {
            XCTAssertEqual(RemuxWindow.covers(idx, producing: producing, pending: pending,
                                              parkedAfterFailure: parked, margin: 6),
                           expected, "segment \(idx)", file: file, line: line)
        }
    }

    func testSegmentBeingWrittenIsCovered() {
        assertCovers(true, [497], producing: 497)
    }

    func testWorkerParkedAfterFailureCoversNothing() {
        assertCovers(false, [496, 497], producing: 497, parked: true)
        assertCovers(false, [100, 106], producing: 100, parked: true)
        assertCovers(false, [1, 3], producing: 3, parked: true)     // low segments must wake it too
    }

    func testPendingTargetIsCoveredWhileStillParked() {
        assertCovers(true, [497], producing: 497, pending: 497, parked: true)
    }

    func testProducingWindow() {
        assertCovers(false, [99, 107], producing: 100)
        assertCovers(true, [100, 106], producing: 100)
    }

    func testPendingTargetMovesTheWindow() {
        assertCovers(false, [100, 299, 307], producing: 100, pending: 300)
        assertCovers(true, [300, 306], producing: 100, pending: 300)
    }

    func testStartUpWindow() {
        assertCovers(true, [1, 6], producing: 0)
        assertCovers(false, [7], producing: 0)
    }

    // MARK: - Stale input error

    /// An interrupted read, a seek, the rest of the file, then the true end: what the demuxer's
    /// input sees across a reposition.
    private func readAtEndAfterInterrupt(clearing: Bool) throws -> Int32 {
        let script = ReadScript()
        let buffer = try XCTUnwrap(av_malloc(64)).assumingMemoryBound(to: UInt8.self)
        var ctx: UnsafeMutablePointer<AVIOContext>? = avio_alloc_context(
            buffer, 64, 0, Unmanaged.passUnretained(script).toOpaque(),
            { opaque, buf, _ in
                let script = Unmanaged<ReadScript>.fromOpaque(opaque!).takeUnretainedValue()
                script.calls += 1
                if script.calls == 1 { return avErrorExit }
                if script.calls == 2 {
                    for i in 0..<4 { buf![i] = UInt8(i) }
                    return 4
                }
                return avErrorEOF
            }, nil, nil)
        let pb = try XCTUnwrap(ctx)
        defer {
            av_free(pb.pointee.buffer)
            avio_context_free(&ctx)
        }
        return withExtendedLifetime(script) {
            var out = [UInt8](repeating: 0, count: 16)
            XCTAssertEqual(avio_read(pb, &out, 16), avErrorExit)
            if clearing { XCTAssertEqual(RemuxInputError.clearStale(pb), avErrorExit) }
            XCTAssertEqual(avio_seek(pb, 0, SEEK_SET), 0)
            XCTAssertEqual(avio_read(pb, &out, 16), 4)
            return avio_read(pb, &out, 16)
        }
    }

    func testSeekAloneKeepsTheInterruptErrorUntilTheEnd() throws {
        XCTAssertEqual(try readAtEndAfterInterrupt(clearing: false), avErrorExit)
    }

    func testClearedInputEndsWithEOF() throws {
        XCTAssertEqual(try readAtEndAfterInterrupt(clearing: true), avErrorEOF)
    }
}

private final class ReadScript {
    var calls = 0
}
