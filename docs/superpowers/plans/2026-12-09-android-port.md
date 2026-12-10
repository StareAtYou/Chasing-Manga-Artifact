# Android native port implementation plan

User selected Kotlin native Android and requested continuation toward an installable APK with iOS feature and UI parity.

Goal: signed installable Android APK matching current iOS 0.3.11 behavior.
Architecture: standalone Android module using Kotlin and custom Compose layouts, local data, source adapters, bounded download workers and a continuous reader. Existing Swift targets remain independently buildable.
Stack: Android 8+ (API26), compile/target35, JDK17, Kotlin2.0.21, Compose, OkHttp, Jsoup.

- [x] Establish Android build toolchain, native app project, icon and private release signing.
- [x] Port model identities and all built-in adapters, HTML/JSON custom-source detection and binding, browser session verification.
- [x] Persist shelf, associations, progress, history, settings and source configuration locally. Implement concurrent work downloads, pause/resume/retry, offline reading and quick shelf removal cleanup.
- [x] Match iOS four tabs, theme, teal accent, card/grid layout and dialogs. Recommendations use source charts and collapsible normalized genres. Search supports all/single/multiple source scopes. Clicking source card opens reading. Preserve manual source association and choice.
- [x] Support scroll and paged reading, both reading directions, zoom, progress restoration, smooth previous/next chapter insertion with current chapter title. Long images have bounded decoding.
- [x] Port update checks and notification permission, cache clearing independent of offline content.
- [x] Verify adapter fixtures, persistence/concurrency regressions, compile release APK, signature and ZIP integrity. Install/start on available Android device or emulator and inspect UI. Record remaining verification gaps explicitly.

Review focus: cancellation during removal/download, restarts with pending tasks, source redirects/challenges, offline-only reads, scroll anchors when prepending chapters.
Deliverable: Deliverables/ChasingManga-Android.apk, SHA256, reproducible project and private signing key outside tracked files.

Validated 2026-12-10 with 31 JVM tests, 10 functional Android15 emulator tests (plus opt-in live diagnostic skipped in default suite), Release lint with zero errors, signed APK integrity checks. Live site availability remains source-specific; refer to Android/README.md. Android phone hardware acceptance remains unverified.
