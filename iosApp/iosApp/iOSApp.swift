import SwiftUI
import Shared
import UserNotifications
import WidgetKit

@main
struct iOSApp: App {
    @UIApplicationDelegateAdaptor private var appDelegate: AppDelegate
    @Environment(\.scenePhase) private var scenePhase

    init() {
        // WidgetCenter has no Objective-C API, so the Kotlin widget publisher calls back into Swift for the reload.
        Koin_iosKt.doInitKoin(reloadWidgets: { WidgetCenter.shared.reloadAllTimelines() })
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .onOpenURL { url in openLink(url.absoluteString) }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { AppEventsKt.onForeground() }
        }
    }
}

/// A link from the widget, a notification, a quick action or `onOpenURL`: the navigation host observes `DeepLinks.pending`.
/// False for a URL that is none of the app's links.
@MainActor @discardableResult
func openLink(_ url: String) -> Bool {
    guard DeepLinks.shared.open(url: url) else { return false }
    // A web page, share sheet or file dialog that is still open would hide what the link opens.
    for case let scene as UIWindowScene in UIApplication.shared.connectedScenes {
        (scene.keyWindow ?? scene.windows.first)?.rootViewController?.dismiss(animated: false)
    }
    #if DEBUG
    NSLog("Stash: deep link pending=%@", String(describing: DeepLinks.shared.pending.value))
    #endif
    return true
}

final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    /// Must match the Share Extension's `InboxWriter.inboxChanged`.
    private static let inboxChanged = "com.techgv.stash.inbox-changed"

    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        // Set before launch finishes so a tap that launched the app is delivered.
        UNUserNotificationCenter.current().delegate = self
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(), nil, { _, _, _, _, _ in AppEventsKt.onForeground() },
            AppDelegate.inboxChanged as CFString, nil, .deliverImmediately,
        )
        for name in [UIApplication.significantTimeChangeNotification, .NSSystemTimeZoneDidChange] {
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: nil) { _ in AppEventsKt.onTimeChanged() }
        }
        return true
    }

    func application(
        _ application: UIApplication, configurationForConnecting connectingSceneSession: UISceneSession, options: UIScene.ConnectionOptions,
    ) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(name: nil, sessionRole: connectingSceneSession.role)
        configuration.delegateClass = SceneDelegate.self
        return configuration
    }

    /// A reminder that fires while the app is open is shown as a banner too, as on Android.
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .list, .sound]
    }

    /// A reminder tap: `userInfo["itemId"]` is set by `IosNotificationScheduler` (core/platform, ITEM_ID_KEY).
    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        if let id = response.notification.request.content.userInfo["itemId"] as? String { openLink("stash://reader/\(id)") }
    }
}

/// SwiftUI keeps managing the windows; this only receives the app icon's quick actions (`UIApplicationShortcutItems` in
/// Info.plist). The type of each is the link it opens.
final class SceneDelegate: NSObject, UIWindowSceneDelegate {
    /// The quick action that started the app.
    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options connectionOptions: UIScene.ConnectionOptions) {
        if let action = connectionOptions.shortcutItem { openLink(action.type) }
    }

    func windowScene(_ windowScene: UIWindowScene, performActionFor shortcutItem: UIApplicationShortcutItem, completionHandler: @escaping (Bool) -> Void) {
        completionHandler(openLink(shortcutItem.type))
    }
}
