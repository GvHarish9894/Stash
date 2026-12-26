import XCTest

/// The quick actions of the app icon. They are declared in the app's Info.plist, which this bundle does not contain, so it
/// is read from the sources.
final class QuickActionTests: XCTestCase {
    func testEachQuickActionCarriesTheLinkThatTheAppOpens() throws {
        let sources = URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        let info = try XCTUnwrap(NSDictionary(contentsOf: sources.appending(path: "iosApp/Info.plist")))
        let actions = try XCTUnwrap(info["UIApplicationShortcutItems"] as? [[String: String]])

        // DeepLinksTest (shared) reads the same three.
        XCTAssertEqual(actions.map { $0["UIApplicationShortcutItemType"] }, ["stash://add", "stash://search", "stash-shortcut://read-short"])
        XCTAssertEqual(actions.map { $0["UIApplicationShortcutItemTitle"] }, ["Add link", "Search", "Read something short"])
        for action in actions {
            let symbol = try XCTUnwrap(action["UIApplicationShortcutItemIconSymbolName"])
            XCTAssertNotNil(UIImage(systemName: symbol), symbol)
        }

        // Any web page can open a URL of a registered scheme, and "Read something short" marks an item read.
        let schemes = (info["CFBundleURLTypes"] as? [[String: Any]])?.flatMap { $0["CFBundleURLSchemes"] as? [String] ?? [] }
        XCTAssertEqual(schemes, ["stash"])
    }
}
