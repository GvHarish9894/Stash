import AppIntents

/// "Save to Stash" in the Shortcuts app and Siri. It does not open the app and takes the Share Extension's path: one file in
/// the App Group inbox and its Darwin notification; the app drains, cleans and de-duplicates.
struct SaveToStash: AppIntent {
    static let title: LocalizedStringResource = "Save to Stash"
    static let description: IntentDescription? = IntentDescription("Puts a link on your shelf without opening Stash.")

    /// Text, not a URL: for words typed into a URL parameter the Shortcuts app closes its question without running the action,
    /// so nobody would say what was wrong. A page shared from Safari arrives as its address.
    @Parameter(title: "Link", inputOptions: .init(keyboardType: .URL, capitalizationType: .none, autocorrect: false))
    var link: String

    static var parameterSummary: some ParameterSummary {
        Summary("Save \(\.$link) to Stash")
    }

    func perform() async throws -> some IntentResult & ProvidesDialog {
        try Self.save(link, to: InboxWriter.inboxDirectory)
        InboxWriter.notifyApp()
        return .result(dialog: "Tucked into your shelf")
    }

    /// Throws instead of answering like a success, so a shortcut stops before a step that counts on the link being saved.
    static func save(_ text: String, to inbox: URL?) throws {
        let link = text.trimmingCharacters(in: .whitespacesAndNewlines)
        // One link and nothing else: of a longer text the app would keep only the last link.
        guard link.wholeMatch(of: #/https?://\S+/#.ignoresCase()) != nil, SharedLink.containsWebURL(link) else { throw Failure.notALink }
        guard let inbox, (try? InboxWriter.write(text: link, subject: nil, sourceApp: nil, to: inbox)) != nil else { throw Failure.notSaved }
    }

    /// The Shortcuts app and Siri show or say the text.
    enum Failure: Error, CustomLocalizedStringResourceConvertible {
        case notALink, notSaved

        var localizedStringResource: LocalizedStringResource {
            switch self {
            case .notALink: "That doesn’t look like a link. Try one that starts with https://"
            case .notSaved: "Couldn’t save this link"
            }
        }
    }
}

/// Offers "Save to Stash" in the Shortcuts app, Spotlight and Siri without any setup.
struct StashShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: SaveToStash(),
            phrases: ["Save to \(.applicationName)", "Save a link to \(.applicationName)"],
            shortTitle: "Save to Stash",
            systemImageName: "bookmark",
        )
    }
}
