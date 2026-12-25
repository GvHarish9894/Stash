import XCTest

final class SaveToStashTests: XCTestCase {
    private var inbox: URL!

    override func setUpWithError() throws {
        inbox = FileManager.default.temporaryDirectory.appendingPathComponent("inbox-\(UUID().uuidString)", isDirectory: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: inbox)
    }

    private func files() -> [URL] {
        (try? FileManager.default.contentsOfDirectory(at: inbox, includingPropertiesForKeys: nil)) ?? []
    }

    func testWritesOneShareWithTheLinkForTheAppToDrain() throws {
        try SaveToStash.save(" HTTPS://example.com/a?b=1#c\n", to: inbox)

        let file = try XCTUnwrap(files().first)
        XCTAssertEqual(files().count, 1)
        let entry = try JSONDecoder().decode(InboxEntry.self, from: Data(contentsOf: file))
        XCTAssertEqual(entry, InboxEntry(text: "HTTPS://example.com/a?b=1#c", subject: nil, sourceApp: nil, at: entry.at))
    }

    func testRefusesWhatIsNotOneWebLinkAndWritesNothing() {
        for text in [
            "", "just words", "example.com/a", "https://", "https://exa mple.com", "ftp://example.com/file", "stash://add",
            "mailto:someone@example.com?body=https://example.com",
            // The app would keep only the last link of a longer text.
            "Read https://example.com/a", "https://example.com/a https://example.com/b", "https://example.com/a\nhttps://example.com/b",
        ] {
            XCTAssertThrowsError(try SaveToStash.save(text, to: inbox), text) { XCTAssertEqual($0 as? SaveToStash.Failure, .notALink, text) }
        }
        XCTAssertEqual(files(), [])
    }

    func testSaysSoWhenTheInboxCannotBeWritten() throws {
        let link = "https://example.com/a"
        // Signed without the App Group.
        XCTAssertThrowsError(try SaveToStash.save(link, to: nil)) { XCTAssertEqual($0 as? SaveToStash.Failure, .notSaved) }
        // A file where the directory should be.
        try Data().write(to: inbox)
        XCTAssertThrowsError(try SaveToStash.save(link, to: inbox)) { XCTAssertEqual($0 as? SaveToStash.Failure, .notSaved) }
    }
}
