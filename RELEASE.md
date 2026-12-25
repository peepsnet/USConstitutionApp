# Building a signed release

The app builds as a debug APK with no setup (`gradlew assembleDebug`). A release build that you can
install on other phones, attach to a GitHub Release, or upload to Google Play must be signed with a
key that only you hold.

## On GitHub: the Release workflow

Open [Actions > Release](https://github.com/peepsnet/USConstitutionApp/actions/workflows/release.yml),
press **Run workflow**, choose the kind of release and, if you like, type what changed.

| Kind  | Use it for                    | Example        |
|-------|-------------------------------|----------------|
| patch | fixes and small text changes  | 3.0.0 to 3.0.1 |
| minor | new features or documents     | 3.0.1 to 3.1.0 |
| major | a big change to the app       | 3.1.0 to 4.0.0 |

It counts up from the last release, builds and signs the APK, checks that it is signed with the same key
as earlier releases, saves the new version on `main`, and publishes a GitHub Release (for example
`v3.0.1` with `US-Constitution-3.0.1.apk` attached).

To check that the app builds without releasing it, run
[Actions > Build](https://github.com/peepsnet/USConstitutionApp/actions/workflows/build.yml) the same
way. It runs only when you start it, on the branch you pick, and keeps the debug APK for 14 days as a
download on the run's page. You do not need it before a release: the Release workflow does its own build.

### One-time setup

The Release workflow needs your signing key, as two
[repository secrets](https://github.com/peepsnet/USConstitutionApp/settings/secrets/actions).
GitHub encrypts them and never shows them again.

* `KEYSTORE_BASE64`: the key file as text. This PowerShell command copies it to the clipboard:

      [Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\keys\us-constitution-release.jks")) | Set-Clipboard

* `KEYSTORE_PASSWORD`: the password you chose when the key was created.

## On your computer: `build-release.ps1`

Run it in a PowerShell window, from the project folder:

    powershell -ExecutionPolicy Bypass -File .\build-release.ps1

* **First run:** it creates your signing key at `%USERPROFILE%\keys\us-constitution-release.jks`
  (keytool asks for a password and some details; the details are stored in the certificate and are
  visible to anyone who inspects the APK).
* **Every run:** it asks for the keystore password, passes it to Gradle through the environment for that
  one run (nothing is written to a file), builds the minified release, checks the signature and copies
  the APK to `US-Constitution-3.0.0.apk` in the folder above the project.

**Back up the `.jks` file and its password.** If you lose either you cannot publish updates to the
app: Android only installs an update that is signed with the same key as the installed version.

The key was replaced after 3.0.0, so 3.0.0 has to be uninstalled before a later version can be installed.
If the key ever changes again, put the new certificate's SHA-256 in `SIGNING_CERT_SHA256` in
`.github/workflows/release.yml`; the Release workflow refuses to publish with any other key.

## Other ways to give Gradle the key

* `keystore.properties` in the project root (copy `keystore.properties.example`; it is git-ignored), or
* the environment variables `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

Then `gradlew assembleRelease` signs automatically. Without signing details it produces an unsigned
APK that will not install. `gradlew bundleRelease` builds the `.aab` bundle that Google Play expects.

## Before each new version

* With the Release workflow there is nothing to prepare: it sets the version.
* If you build on your computer instead, raise `appVersion` in `app/build.gradle.kts` (`versionName` and
  `versionCode` both come from it; use three numbers and keep the last two below 100), tag the commit (for
  example `v3.0.1`) and attach the APK to a GitHub Release as `US-Constitution-3.0.1.apk`.

## Before publishing on Google Play

* Remove the update check (`Update.kt`, its uses in `MainActivity.kt`, and its permissions and provider in
  the manifest). Google Play does not allow apps to update themselves; it updates them for you.
* Change `applicationId` in `app/build.gradle.kts` (currently `com.example.usconstitution`). Google Play
  rejects `com.example` ids. Pick a reverse-domain id you control and keep it forever.
* Use Play App Signing (the default for new apps): Google holds the final signing key and your key
  becomes an upload key that can be reset.

## Check a signature

    & "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.1.0\apksigner.bat" verify --verbose --print-certs US-Constitution-3.0.0.apk
