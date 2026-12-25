import AppIntents

/// "Save to Stash" in the Shortcuts app and Siri. It does not open the app and takes the Share Extension's path: one file in
/// the App Group inbox and its Darwin notification; the app drains, cleans and de-duplicates.
struct SaveToStash: AppIntent {
    static let title: LocalizedStringResource = "Save to Stash"
    static let description: IntentDescription? = IntentDescription("Puts a link on your shelf without opening Stash.")

    @Parameter(title: "Link")
    var link: URL

    static var parameterSummary: some ParameterSummary {
        Summary("Save \(\.$link) to Stash")
    }

    func perform() async throws -> some IntentResult & ProvidesDialog {
        try Self.save(link, to: InboxWriter.inboxDirectory)
        InboxWriter.notifyApp()
        return .result(dialog: "Tucked into your shelf")
    }

    /// Throws instead of answering like a success, so a shortcut stops before a step that counts on the link being saved.
    static func save(_ link: URL, to inbox: URL?) throws {
        // The scheme as well: SharedLink also finds a web link inside another URL, such as a mailto.
        guard ["http", "https"].contains(link.scheme?.lowercased()), SharedLink.containsWebURL(link.absoluteString) else { throw Failure.notALink }
        guard let inbox, (try? InboxWriter.write(text: link.absoluteString, subject: nil, sourceApp: nil, to: inbox)) != nil else { throw Failure.notSaved }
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
