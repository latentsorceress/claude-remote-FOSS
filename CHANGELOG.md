# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [1.0.22] - 2026-12-29

### Added
- A notification shows the progress of downloads, and another one when a file
  is saved: tap it to open the file. Android asks for permission to show
  notifications with the first download.
- Downloads continue when you switch to another app.

### Fixed
- A download cut off by leaving or reloading the page now says so.

## [1.0.21] - 2026-12-27

### Fixed
- The save screen opens as soon as the file's name is known, while the file
  is still downloading, instead of after all of it has arrived.
- Tapping a download several times no longer opens the save screen once per
  tap, which looked like a screen that wouldn't close.

## [1.0.20] - 2026-12-27

### Fixed
- APKs and other files the server labels as text keep their real name and
  extension instead of being saved as .txt.

## [1.0.19] - 2026-12-27

### Changed
- Each download asks where to save it, using Android's file picker, instead
  of always going to the Downloads folder.

## [1.0.18] - 2026-12-27

### Fixed
- Downloading images and other files works: they are saved to the Downloads
  folder. Before, the app passed the page's in-memory (`blob:`) links to
  other apps, which can't open them, and nothing happened.
- A download that fails now says so.

## [1.0.17] - 2026-12-20

### Fixed
- The app no longer comes back blank after being in the background for a
  while: when Android recreates the screen (renderer killed, process
  restarted) the page is restored, or the home page is loaded if there is
  nothing to restore.

## [1.0.16] - 2026-12-16

### Added
- Native voice dictation: on the Code page a mic button takes the send
  button's place while the message box is empty (the send button returns
  once there is text or an attachment), and regular chat's own Dictate
  button opens Android's speech recognizer.
- Themed (monochrome) launcher icon.

### Changed
- Release signing is read from an untracked `keystore.properties` or
  environment variables; builds fall back to the default debug key.
- WebView remote debugging and all logging are debug-build only; file
  logging is off by default.
- Auto-backup is disabled so session cookies are not backed up.
- The speech bridge only responds while the top-level page is claude.ai.

### Fixed
- No crash if the WebView renderer process is killed; the screen is
  recreated.
- Popup windows are destroyed when the page closes them.
- Lint is clean.

## [1.0.6] - 2026-12-14

### Fixed
- Removed `SwipeRefreshLayout`, which treated chat scrolling as
  pull-to-refresh.
