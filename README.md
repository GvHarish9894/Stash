This is a Kotlin Multiplatform project targeting Android, iOS.

* [/iosApp](./iosApp/iosApp) contains an iOS application. Even if you’re sharing your UI with Compose Multiplatform,
  you need this entry point for your iOS app. This is also where you should add SwiftUI code for your project.

* [/shared](./shared/src) is for code that will be shared across your Compose Multiplatform applications.
  It contains several subfolders:
  - [commonMain](./shared/src/commonMain/kotlin) is for code that’s common for all targets.
  - Other folders are for Kotlin code that will be compiled for only the platform indicated in the folder name.
    For example, if you want to use Apple’s CoreCrypto for the iOS part of your Kotlin app,
    the [iosMain](./shared/src/iosMain/kotlin) folder would be the right place for such calls.
    Similarly, if you want to edit the Desktop (JVM) specific part, the [jvmMain](./shared/src/jvmMain/kotlin)
    folder is the appropriate location.

### Running the apps

Use the run configurations provided by the run widget in your IDE's toolbar. You can also use these commands and options:

- Android app: `./gradlew :androidApp:assembleDebug`
- iOS app: open the [/iosApp](./iosApp) directory in Xcode and run it from there.

### Haptics and sound

- Settings: every switch plays a toggle haptic, and every picker (segmented control, option card, accent, swipe
  action) plays a selection tick when the value changes.
- Streak celebration: a confirm haptic and a soft chime when the candle lights. The chime stays silent when the
  phone is on silent or vibrate.

The same code runs on Android and iOS; see [feature/README.md](./feature/README.md) (UI feedback) for the details.

### Running tests

Use the run button in your IDE's editor gutter, or run tests using Gradle tasks:

- Android tests: `./gradlew :shared:testAndroidHostTest`
- iOS tests: `./gradlew :shared:iosSimulatorArm64Test`

### Exploratory test of a pull request

Put the label `exploratory-test` on a pull request and push to it. Once the checks pass, two testers try the debug app
on Android emulators and leave a comment with what they found. They run again on every push while the label is on.

To see the result as a map of the app, run this with the number of the pull request:

```bash
scripts/testers-dashboard.sh 13
```

It downloads the newest report (reports are kept for 7 days) and opens the map in your browser. You need the
[GitHub CLI](https://cli.github.com), signed in with `gh auth login`, and Python 3.9 or later. The first run also downloads the dashboard, which can take a minute.
Press Ctrl+C to stop it.

- **A card** is a screen of the app. Click it to see its screenshots and what was found there.
- **A coloured line** is the path of one tester. Click a name at the top left to see only that path.
- **Bright spots** show where the testers tapped.
- **Device** at the top shows the screens of one phone only.

Findings can be wrong: look at the screenshot first. The map stays on your computer. If the port is already in use, add
another one: `scripts/testers-dashboard.sh 13 --port 8800`.

---

Learn more about [Kotlin Multiplatform](https://www.jetbrains.com/help/kotlin-multiplatform-dev/get-started.html)…