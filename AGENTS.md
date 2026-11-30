# KawaNav: notes for contributors and AI coding agents

Android app that shows Google Maps directions and upcoming curves on the TFT dash of Kawasaki
motorcycles over Bluetooth LE, and reads, records and shows the bike's data like Rideology. User
documentation: [README.md](README.md); dash protocol: [docs/PROTOCOL.md](docs/PROTOCOL.md);
release details: [docs/RELEASING.md](docs/RELEASING.md).

## Releasing a new version

Releases are published by GitHub Actions ([release.yml](.github/workflows/release.yml)) when a
commit on `main` carries a `versionName` that has no tag yet. A release needs, in the same commit
or pull request:

1. `app/build.gradle`: `versionCode` raised by 1 and the new `versionName` (e.g. `'1.1'`).
2. `changelog.json`: a new entry **on top** with `version` = the new versionName and its
   `changes`: short sentences for riders, not developers (the app shows them in the update
   dialog, the release notes list them).

Optional longer notes go in `docs/releases/v<versionName>.md`. The workflow then builds and signs
the APKs, tags `v<versionName>` and creates the GitHub release.
The in-app updater ([Updater.java](app/src/main/java/io/github/darthbob/kawanav/Updater.java))
offers the newest release to installed apps and reads the changes from `changelog.json` on `main`.
Pull requests fail when `changelog.json` has no entry for the current versionName.

### Two builds: GitHub and Google Play

The same code makes both. The GitHub APKs (CI, release workflow) are the normal build. The Play
bundle is built by hand with `gradle bundleRelease -Pplay` and uploaded in the Play Console
(see [RELEASING.md](docs/RELEASING.md#google-play)). `-Pplay` sets `BuildConfig.PLAY`, and
`app/src/play/AndroidManifest.xml` changes the merged manifest: the Play build has no in-app
updater and no `REQUEST_INSTALL_PACKAGES` (Play allows updates only through Play). Everything else
is the same in both. Play takes each `versionCode` only once: a bundle uploaded and then replaced
needs the next one.

KawaNav sends nothing off the phone unless the rider asks for it, in both builds: the Play listing
declares that the app collects and shares no data. A feature that sends data somewhere (a server,
an online service) stays off until the rider accepts it where it is used, as the OpenStreetMap map
does (`KawaActivity.mapConsent`), and is listed in the privacy text (`settings_privacy_text`).

User-visible changes that are not released yet can already be added to the top entry of a new,
higher version in `changelog.json`; the version in `app/build.gradle` decides when it is released.

A changelog line says only what differs from the last released version, as a rider of that version
will notice it, in one plain sentence. It is not a record of the work: when a later change reworks
something still unreleased, rewrite its line to the end result instead of adding a line about the
change, and leave out the reasons and steps in between.

## Code

- Java 17, minSdk 33, Android framework only: no AndroidX, no third-party libraries in the app
  (JUnit for the JVM tests in `app/src/test` only).
- The UI is built in code (no XML layouts): screens extend `KawaActivity`, shared styling is in
  `Ui`.
- Every text the rider sees is a string resource, looked up with `Lang.t(R.string.…)` or
  `Lang.plural(R.plurals.…)` (plain Java classes too), never a literal in code; logs and the debug
  tools stay English literals. A new or changed text goes into `res/values/strings.xml` (English)
  **and into every language** in `Lang.CODES` (`res/values-de`, `-it`, `-fr`, `-es`, `-nl`, `-pt`,
  `-pl`, `-sv`), translated, never copied in English; plurals with the forms each language needs
  (Polish: one, few, many). Keep the values (`%1$s`, `%2$d`…) the same in every language and escape
  `'` and `"` with a backslash. `StringsTest` and lint (`MissingTranslation`) fail the build when a
  language misses a text, and an AI agent checks every language whenever it touches a text. Don't
  keep a looked-up text in a static field: the language can change while the app runs. The spoken
  phrases are in `NavText` (every phrase takes all nine languages); a new app language needs both,
  plus `res/xml/locales_config.xml`.
- Shared state between services and UI and the setting keys are in `Hub`; log with `Logger`
  (`KawaApp` sets it up and sends crashes into it).
- What the dash shows each second is decided in `DashArbiter` (plain Java, tested in
  `DashArbiterTest`); `BridgeService` only gathers its inputs and sends the frame. Keep rules about
  precedence, distances and windows there, not in the service.
- When behaviour users notice changes, update README.md too.
- Build and test: `gradle assembleDebug testDebugUnitTest lintDebug` (Gradle 9.6.x as in CI,
  JDK 17+; there is no Gradle wrapper). Lint warnings fail the build; the ones from before that rule
  are listed in `app/lint-baseline.xml` — fix them when you touch that code and remove the entry,
  never add to the baseline.

## Never commit

- `research/` (decompiled Rideology app: personal research only, never commit or distribute)
- `tools/` (local test tools)
- exported rides and reports made from them (`Ride_*.csv`, `Ride_*.gpx`, `Ride_*.tsv`, `*_report.html`): personal GPS
  tracks
- `keystore.properties`, `*.jks`, `*.keystore` (release signing; CI gets the key from the secrets
  of the `release` environment)
- exported logs and notification captures (`*-kawanav.log*.txt`, `*-notif-*.txt`, `*-icons-*.png`):
  they hold the bike's Bluetooth address, the helmet's name, street names and other apps'
  notification text. Keep them outside the checkout (they are git-ignored, but `git add -f` is not)
