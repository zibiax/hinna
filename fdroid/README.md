# Publishing Hinna

The store listing (title, descriptions, icon, screenshots, changelogs) lives in
`fastlane/metadata/android/`. F-Droid, IzzyOnDroid and Google Play all read that layout.

## A release

1. Bump `versionCode` and `versionName` in `android/app/build.gradle.kts`
   (versionCode = major * 10000 + minor * 100 + patch).
2. Add `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` (500 characters at most).
3. Commit, then `git tag v<versionName> && git push origin v<versionName>`.

The Android workflow builds the signed APK and AAB and attaches them to a GitHub Release.
F-Droid notices the tag by itself (`UpdateCheckMode: Tags`) and builds it within a few days.
IzzyOnDroid and Obtainium pick up the APK from the GitHub Release.

## F-Droid (first time)

1. Fork https://gitlab.com/fdroid/fdroiddata and add `se.evenbom.hinna.yml` from this folder
   as `metadata/se.evenbom.hinna.yml`.
2. Open a merge request using the "App inclusion" template. Reviewers may ask for the
   NonFreeNet anti-feature, since the default server uses Trafiklab's keyed APIs.

F-Droid builds the app itself and signs it with its own key, so the F-Droid version and the
GitHub/IzzyOnDroid version can't update each other: users pick one.

## IzzyOnDroid (first time)

Open an issue at https://gitlab.com/IzzyOnDroid/repo/-/issues with the "Request for
inclusion" template, pointing at https://github.com/zibiax/hinna. It takes the APK from the
latest GitHub Release.

## Google Play

Upload the `.aab` from the GitHub Release in Play Console. Play App Signing keeps the release
key as the upload key. Privacy policy: https://hinna.evenbom.se/privacy/
