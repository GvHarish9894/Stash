#!/usr/bin/env bash
# Build, install and run the Maestro suite on one device configuration.
#   scripts/e2e.sh <target> [extra maestro args, e.g. --include-tags smoke]
# Targets: android-phone | android-foldable | android-tablet | android-desktop | android-resize
#          ios-iphone | ios-ipad
#          android-export-import | ios-export-import (no extra args; wipes the app and removes old exports)
#          android-import-other-apps | ios-import-other-apps (no extra args; wipes the app)
#          android-drive-backup (no extra args; wipes the app: the case that --include-tags drive-backup cannot set up)
#          android-upgrade | ios-upgrade (no extra args; wipes the app, then installs OLD_BUILD and this build over it)
# Env: OLD_BUILD, for the upgrade targets: the .apk or simulator .app of an older version, signed like this build,
#      ANDROID_SERIAL (default: the first running emulator), IOS_DEVICE (simulator name or UDID),
#      ORIENTATION=PORTRAIT|LANDSCAPE_LEFT (default PORTRAIT), SKIP_BUILD=1 to reuse the last build.
# Results: build/e2e/<target>/ (junit report, screenshots, device.txt).
set -euo pipefail
cd "$(dirname "$0")/.."

target="${1:?target required, see the header of this script}"
shift
out="build/e2e/$target"
rm -rf "$out" && mkdir -p "$out"

run() { # run <device> <flow path> [maestro args]
  local device="$1" flows="$2"
  shift 2
  maestro --device "$device" test -e ORIENTATION="${ORIENTATION:-PORTRAIT}" --format junit --output "$out/report.xml" \
    --test-output-dir "$out/artifacts" "$@" "$flows"
}

step() { # step <device> <flow>: one flow of a journey, with a report and artifacts of its own
  local out="$out/${2//\//-}"
  mkdir -p "$out"
  run "$1" ".maestro/$2.yaml"
}

# Files of other apps. Each flow starts from a clean app; each platform defines put_file below.
import_other_apps() { # import_other_apps <device>
  put_file pocket-export.csv
  step "$1" shared/import-pocket
  step "$1" shared/import-unreachable-page
  put_file pocket-zipped.zip
  step "$1" shared/import-zip
  put_file notes.txt
  step "$1" shared/import-no-links
  put_file browser-bookmarks.html
  step "$1" shared/import-bookmarks
  put_file reading-list.txt
  step "$1" shared/import-text-file
  put_file instapaper-export.csv
  step "$1" shared/import-instapaper
  put_file omnivore-metadata.json
  step "$1" shared/import-omnivore
  put_file links-table.csv
  step "$1" shared/import-links-table
  put_file saved-page.html
  step "$1" shared/import-saved-page
}

if [[ "$target" == *-upgrade && ! -e "${OLD_BUILD:-}" ]]; then
  echo "Set OLD_BUILD to the .apk or .app of the older version." >&2
  exit 2
fi

case "$target" in
  android-*)
    # Emulators only: never install on or drive a phone that happens to be plugged in.
    serial="${ANDROID_SERIAL:-$(adb devices | awk '/^emulator-.*device$/ {print $1; exit}')}"
    [[ "$serial" == emulator-* ]] || { echo "No running emulator. Start the Resizable_Experimental AVD." >&2; exit 2; }
    resize() { adb -s "$serial" emu resize-display "$1" >/dev/null; sleep 5; } # the console gives no completion signal
    [[ -n "${SKIP_BUILD:-}" ]] || ./gradlew :androidApp:assembleDebug
    adb -s "$serial" install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk >/dev/null
    {
      echo "avd: $(adb -s "$serial" emu avd name | head -1)"
      echo "android: $(adb -s "$serial" shell getprop ro.build.version.release) (API $(adb -s "$serial" shell getprop ro.build.version.sdk))"
    } > "$out/device.txt"
    case "$target" in
      android-phone) mode=0 ;;
      android-foldable) mode=1 ;;
      android-tablet) mode=2 ;;
      android-desktop) mode=3 ;;
      android-resize) mode=0 ;;
      android-export-import | android-import-other-apps | android-drive-backup | android-upgrade) mode=0 ;;
      *) echo "Unknown target $target" >&2; exit 2 ;;
    esac
    put_file() { # into Downloads, where the file dialog lists only what the media scanner has seen
      adb -s "$serial" push ".maestro/fixtures/$1" "/sdcard/Download/$1" >/dev/null
      adb -s "$serial" shell touch "/sdcard/Download/$1" # push keeps the file's date, and Recent leaves out old files
      adb -s "$serial" shell content call --uri content://media --method scan_file --arg "/sdcard/Download/$1" >/dev/null
    }
    trap 'resize 0' EXIT # leave the emulator in phone mode
    resize "$mode"
    echo "orientation: ${ORIENTATION:-PORTRAIT}" >> "$out/device.txt"
    echo "display: $(adb -s "$serial" shell wm size | tail -1), $(adb -s "$serial" shell wm density | tail -1)" >> "$out/device.txt"
    if [[ "$target" == android-resize ]]; then
      # State must survive each display-mode change (activity recreation).
      for next in 2 1 0; do
        run "$serial" .maestro/android/resize-before.yaml "$@"
        resize "$next"
        run "$serial" .maestro/android/resize-after.yaml "$@"
      done
    elif [[ "$target" == android-export-import ]]; then
      # One journey: each flow builds on the ones before, and what a flow cannot do happens in between.
      adb -s "$serial" shell "rm -f /sdcard/Download/stash-*.json /sdcard/Download/pending-link.json /sdcard/Download/not-an-export.json"
      step "$serial" android/export
      adb -s "$serial" shell pm clear com.techgv.stash >/dev/null
      step "$serial" shared/import-after-wipe
      step "$serial" shared/import-again
      put_file pending-link.json
      step "$serial" shared/import-pending-link
      put_file not-an-export.json
      step "$serial" shared/import-not-an-export
      step "$serial" android/leave-file-dialogs
    elif [[ "$target" == android-drive-backup ]]; then
      # The settings of a phone whose connected Google account was removed. Without a real account no flow gets there.
      settings=stash.preferences_pb
      adb -s "$serial" shell pm clear com.techgv.stash >/dev/null
      adb -s "$serial" push .maestro/fixtures/drive-backup-account-gone.preferences_pb "/data/local/tmp/$settings" >/dev/null
      adb -s "$serial" shell "run-as com.techgv.stash sh -c 'mkdir -p files && cp /data/local/tmp/$settings files/$settings'"
      step "$serial" android/drive-backup-account-gone
    elif [[ "$target" == android-import-other-apps ]]; then
      import_other_apps "$serial"
    elif [[ "$target" == android-upgrade ]]; then
      adb -s "$serial" uninstall com.techgv.stash >/dev/null # an older version cannot open this one's database
      adb -s "$serial" install "$OLD_BUILD" >/dev/null
      step "$serial" shared/upgrade-before
      adb -s "$serial" install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk >/dev/null
      step "$serial" shared/upgrade-after
    else
      run "$serial" .maestro --exclude-tags ios "$@"
    fi
    ;;
  ios-*)
    export DEVELOPER_DIR="${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}"
    case "$target" in
      ios-iphone | ios-export-import | ios-import-other-apps | ios-upgrade) device="${IOS_DEVICE:-iPhone 17 Pro}" ;;
      ios-ipad) device="${IOS_DEVICE:-iPad Pro 11-inch (M5)}" ;;
      *) echo "Unknown target $target" >&2; exit 2 ;;
    esac
    xcrun simctl boot "$device" 2>/dev/null || true # already booted is fine
    xcrun simctl bootstatus "$device" >/dev/null
    udid="$(xcrun simctl list devices booted | grep -F "$device" | grep -oE '[0-9A-F-]{36}' | head -1)"
    [[ -n "$udid" ]] || { echo "Simulator '$device' is not booted." >&2; exit 2; }
    [[ -n "${SKIP_BUILD:-}" ]] || xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug \
      -sdk iphonesimulator -destination 'generic/platform=iOS Simulator' -derivedDataPath build/ios ARCHS=arm64 -quiet build
    # The app under its id from before v1.0.0, where one is left: iOS could hand it the stash:// links.
    xcrun simctl uninstall "$udid" com.techgv.stash.Stash
    xcrun simctl install "$udid" build/ios/Build/Products/Debug-iphonesimulator/Stash.app
    xcrun simctl list devices booted | grep -B40 -F "$udid" | grep -E '^--|'"$udid" | tail -2 > "$out/device.txt"
    echo "orientation: ${ORIENTATION:-PORTRAIT}" >> "$out/device.txt"
    if [[ "$target" == ios-export-import || "$target" == ios-import-other-apps ]]; then
      # The folder behind On My iPhone, found by its app group.
      for group in "$HOME/Library/Developer/CoreSimulator/Devices/$udid/data/Containers/Shared/AppGroup"/*; do
        id="$(plutil -extract MCMMetadataIdentifier raw "$group/.com.apple.mobile_container_manager.metadata.plist")"
        if [[ "$id" == group.com.apple.FileProvider.LocalStorage ]]; then files="$group/File Provider Storage"; fi
      done
      [[ -d "${files:-}" ]] || { echo "No On My iPhone folder in simulator $udid." >&2; exit 2; }
      rm -f "$files"/stash-*.json
      if [[ "$target" == ios-import-other-apps ]]; then
        put_file() { # Files opens only what was saved through its own sheet: the exported file takes this content and name
          saved="${saved:-$(ls "$files"/stash-*.json)}"
          cat ".maestro/fixtures/$1" > "$saved"
          [[ "$saved" == "$files/$1" ]] || mv "$saved" "$files/$1"
          saved="$files/$1"
          sleep 5 # Files gives no signal that it has seen the new name
        }
        trap 'rm -f "${saved:-}"' EXIT # so the next run replaces no file: Files can lose track of a replaced one
        step "$udid" ios/save-a-file
        import_other_apps "$udid"
      else
        step "$udid" ios/export
        step "$udid" ios/leave-file-dialogs
      fi
    elif [[ "$target" == ios-upgrade ]]; then
      xcrun simctl uninstall "$udid" com.techgv.stash # an older version cannot open this one's database
      xcrun simctl install "$udid" "$OLD_BUILD"
      step "$udid" shared/upgrade-before
      xcrun simctl install "$udid" build/ios/Build/Products/Debug-iphonesimulator/Stash.app
      step "$udid" shared/upgrade-after
    else
      run "$udid" .maestro --exclude-tags android "$@"
    fi
    ;;
  *) echo "Unknown target $target" >&2; exit 2 ;;
esac
