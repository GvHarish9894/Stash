# Setting up the Google Drive backup

The backup (Settings → Account and backup, Android only) works only after Google knows the app. That takes one project in
the Google Cloud console and nothing in the code: Google recognises Stash by its package name and signing certificate, so
there is no client id, no secret and no file to download. Until it is done, the switch says "Couldn't connect to Google
Drive, so nothing is backed up." and stays off.

## 1. The two certificate fingerprints

Google needs the SHA-1 of the certificate that signs the app, once for debug builds and once for releases. It is read from
an APK, so neither a keystore nor a password is involved, and it is not a secret.

```bash
APKSIGNER="$(ls -d ~/Library/Android/sdk/build-tools/* | tail -1)/apksigner"
sha1() { "$APKSIGNER" verify --print-certs "$1" | awk '/SHA-1/ {print toupper($NF)}' | sed 's/../&:/g; s/:$//'; }

# Debug (also the benchmark build)
./gradlew :androidApp:assembleDebug
sha1 androidApp/build/outputs/apk/debug/androidApp-debug.apk

# Release: any published APK
gh release download --repo GvHarish9894/Stash --pattern '*.apk' --dir /tmp/stash-release
sha1 /tmp/stash-release/Stash-*.apk
```

Each prints 20 pairs like `AB:CD:…`. A debug build made on another machine has another certificate and needs a client of its
own (step 5). So does Google Play, if the app is ever published there with Play App Signing: that SHA-1 is in the Play Console
under App integrity.

## 2. Project and API

1. Create a project, or pick one: <https://console.cloud.google.com/projectcreate>
2. Enable the **Google Drive API** in it: <https://console.cloud.google.com/apis/library/drive.googleapis.com>

## 3. Consent screen

Under **Google Auth Platform** (<https://console.cloud.google.com/auth/overview>):

1. **Branding**: app name "Stash", your support e-mail, your contact e-mail. No logo: a logo makes Google review the app first.
2. **Audience**: user type **External**. Then **Publish app**, so that its status is "In production". While it is "Testing",
   only the test users listed there can connect, and Google takes their permission back after 7 days: the backup would stop
   every week with "Backup is paused".

## 4. The permission

**Data Access** → Add or remove scopes → add exactly this one, by hand if the list does not show it:

```
https://www.googleapis.com/auth/drive.appdata
```

It covers only the app's own hidden folder. Google lists it as non-sensitive; such scopes "only require basic OAuth
App Verification". The console says under **Verification Center** whether anything is left to do.

## 5. Two Android clients

**Clients** → Create client → Application type **Android**, twice:

| Name | Package name | SHA-1 |
|---|---|---|
| Stash debug | `com.techgv.stash` | the debug one from step 1 |
| Stash release | `com.techgv.stash` | the release one from step 1 |

Nothing has to be downloaded or copied from there. A new client can take from five minutes to a few hours to work.

## 6. Check it once with a real account

Nothing behind Google's dialog could be tested before this setup, so go through it before the first release that has the
backup. Use a phone or emulator with Google Play services, best with two Google accounts.

| # | Do | Expect |
|---|---|---|
| 1 | Save two links, switch the backup on, pick an account and agree | "Connected as …" with the right e-mail; on Wi-Fi "Last backup: just now · 2 links" within a minute |
| 2 | Leave Google's dialog with Back instead | A message, and the switch is off |
| 3 | Switch it off and on again | On at once, without a dialog |
| 4 | Disconnect, then switch it on again | Google asks which account, although it still knows the first. With the other one: its e-mail, and a backup of its own |
| 5 | Disconnect, connect the first account again, open "Restore from a backup" | The earlier backups are still listed |
| 6 | Clear the app's data, connect again | "Restore 2 links from …?" before anything else; Restore brings both back |
| 7 | "Back up now" twice | "Backed up 2 links", then "Nothing new since the last backup" |
| 8 | On a second phone: save another link, back up, look at the list on the first | Both phones are listed, each with its name |
| 9 | Leave the phone overnight on Wi-Fi after saving a link | A backup from the night |
| 10 | Steps 1 and 7 with the release APK | The same |
| 11 | Last: remove Stash at <https://myaccount.google.com/connections>, then "Back up now" | "Backup is paused … Tap to connect again", and connecting again works. **Are the earlier backups still listed? Write the answer down** |

**Step 11 answers a question for a later version.** Google says of the hidden folder: "The application data folder is deleted
when a user uninstalls your app from their My Drive." It does not say whether taking away the app's access counts as that. So
Disconnect does not give the permission back: it forgets the account on this phone, and tells the user that they can remove the
access in their Google account, which may delete the backups. If the backups survive step 11, a later version can give the
permission back by itself.
