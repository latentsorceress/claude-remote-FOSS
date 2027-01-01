# Code Remote (Unofficial)

A minimal, original, free-and-open-source Android wrapper around
[claude.ai/code](https://claude.ai/code) — Anthropic's own web client for
Claude Code's **Remote Control** feature.

**This project is not made, endorsed, or supported by Anthropic.** It does
not contain any of Anthropic's code, logos, or assets. "Claude" is a
trademark of Anthropic, PBC, used here only to describe what the app
connects to.

## What it is

A single `Activity` with a `WebView` pointed at `https://claude.ai/code`.
That's it. All actual functionality — chat, session list, Remote Control,
tool execution — belongs entirely to the web app Anthropic serves at that
URL. This project adds only what a plain browser tab doesn't give you on a
phone:

- Persistent login across app restarts (cookies survive).
- File upload through Android's file picker, and downloads (including images
  the page builds in memory) saved wherever you choose, with a notification
  for progress and one that opens the finished file.
- Native voice dictation (the page's own mic can't work in WebView; see
  [Known limitations](#known-limitations)).
- Camera permission forwarding, gated behind Android's own runtime permission
  dialog, for both the main view and any popup window (e.g. a Code session
  opened via `window.open`).
- Edge-to-edge inset handling: content stays clear of the status bar, and
  the keyboard pushes content up correctly, on Android 15+'s forced
  edge-to-edge drawing.
- A user agent with the WebView-only `; wv)` marker removed, so the site
  treats this as an ordinary mobile browser rather than a generic embedded
  WebView.
- Console errors that are logged as an `Error`/plain object (which a WebView
  otherwise flattens to the useless string `"[object Object]"`) are
  unwrapped to their real name/message/stack before being logged.
- Any link to a domain other than `claude.ai` opens in your normal browser
  instead of inside the app, so this never becomes a general-purpose
  browser.
- An app icon and launcher entry, so it behaves like an installed app
  instead of a bookmark.

Deliberately **not** included: pull-to-refresh. `SwipeRefreshLayout`
decides whether to intercept a touch as a refresh gesture by checking the
WebView's own top-level document scroll position — but claude.ai's chat
scrolls its transcript inside an internal element, not the document itself,
so the page always looks "already at the top" to Android and every scroll
inside chat was being misread as pull-to-refresh. There's no tunable middle
ground (an inner scroll container's state isn't exposed to the native
view), so it's removed outright. The error screen's retry button still
covers manual reload.

## What it deliberately has none of

- No Google Play Services, Firebase, Play Billing, Play Integrity, or Play
  Core dependency, anywhere.
- No analytics, crash reporting, or telemetry SDK of any kind.
- No reverse-engineered or decompiled code from the official Claude Android
  app. The web app this wraps is the same public, documented surface
  anyone can open in a browser.

## Why not a "real" native client?

Anthropic's actual Remote Control wire protocol (how the official iOS/
Android app and claude.ai/code talk to a running `claude` process) isn't
public. Reimplementing it natively would mean reverse-engineering
Anthropic's proprietary client again, which defeats the point of a clean
FOSS project. Wrapping their own public web client is the legitimate way
to get a native, installable, Google-free app around that feature today.

## Known limitations

- **"Continue with Google"** on the sign-in page will not complete inside
  this (or any) embedded WebView — Google blocks OAuth sign-in from
  embedded user agents. Use **email sign-in** (the magic-link flow)
  instead, which works normally.
- **The page's own mic can't work in WebView, so dictation is native.**
  OS-level mic permission grants correctly, but the actual audio device
  open fails (`NotReadableError`) because WebView's sandboxed renderer
  process can't reach the audio HAL on some builds (confirmed on a
  de-Googled LineageOS build, where a plain recorder app works fine). That
  is outside this app's control, so `RECORD_AUDIO` is not requested.
  Instead, `assets/crmic.js` is injected into claude.ai pages: on the Code
  page a mic button takes the send button's place while the message box
  is empty (and gives it back once you type), and on regular chat it
  redirects the page's own "Dictate" button. Both open Android's
  speech-recognizer UI (`RecognizerIntent`) and type the result into the
  message box. This needs a speech recognizer installed on the device.
  The page's "voice mode" still needs the in-page mic and won't work.

## Project layout

```
app/src/main/
  java/com/claudefoss/coderemote/
    MainActivity.kt   WebView host, permissions, file picker, speech bridge
    FileSaver.kt      asks where to save downloads and writes them
    DownloadNotifier.kt  progress and finished-download notifications
    DownloadService.kt   keeps downloads running in the background
    OpenFileActivity.kt  opens a finished file from its notification
    DebugLogger.kt    debug-build logger (logcat; optional file output)
  assets/crmic.js     script injected into claude.ai: dictation button
  assets/crsave.js    script injected into pages: hands downloads to the app
  res/                layout, theme, strings, icons
```

## Install

Signed APKs are on the
[releases page](https://github.com/latentsorceress/claude-remote-FOSS/releases).

## Building

Requires a JDK 17+ and the Android SDK (platform 37, build-tools).

```bash
./gradlew :app:assembleDebug      # app/build/outputs/apk/debug/
./gradlew :app:assembleRelease    # app/build/outputs/apk/release/
./gradlew :app:lint               # Android lint
```

Gradle downloads its dependencies from Google's and Maven Central's public
repositories at build time. Nothing from Google Play Services ends up in the
app.

### Signing

Without any configuration, builds are signed with Android's default debug
key, so a fresh clone builds and installs. To sign with your own key, copy
[`keystore.properties.example`](keystore.properties.example) to
`keystore.properties` (gitignored) and fill it in, or set `KEYSTORE_FILE`,
`KEYSTORE_PASSWORD`, `KEYSTORE_KEY_ALIAS` and `KEYSTORE_KEY_PASSWORD` in the
environment. When a key is configured, debug builds use it too, so a debug
build installs as an update over a release build and keeps your login.

Never commit keystores or `keystore.properties`; `.gitignore` excludes them.

## Debugging

- `WebView.setWebContentsDebuggingEnabled` is on in **debug builds only**.
  With USB debugging enabled, `chrome://inspect/#devices` on a computer
  gives full DevTools into the running WebView.
- `DebugLogger` sends WebView console output, permission decisions and
  page-load errors to logcat in debug builds. Set `WRITE_FILE = true` in
  `DebugLogger.kt` to also write them to a timestamped `.txt` in the
  device's `Downloads` folder; it is off by default and never active in
  release builds.

## Privacy and security

- The app itself only navigates to `claude.ai`; links to any other domain
  open in your default browser. (Resources the claude.ai page loads on its
  own are up to that web app.)
- Auto-backup is disabled (`allowBackup="false"`), so session cookies are not
  copied into device backups.
- No analytics, telemetry or crash reporting.
- The speech bridge exposed to the page only starts Android's speech
  recognizer (and only while the top-level page is claude.ai) and writes
  debug-log lines; it cannot read files or data.
- Release builds write nothing to Logcat: `DebugLogger` is a no-op there.

## License

MIT — see [LICENSE](LICENSE).
