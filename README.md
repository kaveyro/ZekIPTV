# ZekIPTV

A modern Android IPTV player built with Kotlin and Jetpack Compose, optimized for Fire TV and Android TV devices.

## Features

- **M3U Playlist Support**: Load and manage IPTV playlists in M3U format (incl. gzip,
  `#EXTGRP` and per-stream `#EXTVLCOPT` user agent / referrer)
- **Xtream Codes**: Movies, series, account info (expiry, connections) and catch-up for
  channels with a provider archive; Xtream login dialog; plain M3U playlists whose streams come
  from an Xtream server are detected and can be linked or converted
- **Timeshift**: Pause and rewind live TV (local recording, up to 30 min) — uses a single
  connection, so it also works with accounts limited to one stream
- **XMLTV EPG Integration**: Electronic Program Guide support for channel scheduling; guide
  addresses in the playlist header (`url-tvg`) are picked up automatically
- **TV-Guide**: EPG grid (channels × timeline) with D-pad navigation, swipe on phones and
  catch-up straight from the grid; programme descriptions and reminders
- **Series**: Seasons, watched marks and automatic next episode
- **First-start assistant**: M3U, Xtream login or backup import instead of an empty start screen
- **HLS Streaming**: Full support for HLS streams (.m3u8) via Media3/ExoPlayer
- **Player**: Aspect ratio modes, numeric channel input, audio/subtitle tracks, sleep timer,
  media session (remote media keys), picture-in-picture on phones, automatic frame rate
  matching on TVs (e.g. 50 Hz for 25/50 fps broadcasts)
- **Dolby/DTS audio**: FFmpeg audio decoder fallback (AC3, E-AC3, DTS, MP2) for devices without
  a hardware decoder
- **Search**: Channels, movies, series and current/upcoming TV programmes, with reminders
- **Continue watching**: Resume, restart, remove or mark as watched; offers the next episode
- **Channel Favorites**: Mark and quickly access your favorite channels
- **Parental PIN**: Lock hidden categories and backup import
- **Category management**: Hide live, movie and series categories (with search and
  show/hide all)
- **TV-Optimized UI**: Designed for 10-foot interface with D-pad navigation
- **Background Refresh**: Automatic playlist and EPG updates via WorkManager
- **Channel Logos**: Automatic logo loading and caching with Coil
- **Multi-Device Support**: Works on phones, tablets, Fire TV, and Android TV
- **In-app updates**: Checks GitHub releases and installs new versions (sideload builds)

## Technical Stack

- **Language**: Kotlin
- **UI Framework**: Jetpack Compose with Material 3
- **Video Playback**: Media3 (ExoPlayer) with HLS support
- **Persistence**: DataStore Preferences (settings), SQLite (channel list, EPG cache)
- **Background Tasks**: WorkManager for periodic updates
- **Image Loading**: Coil Compose for channel logos
- **Min SDK**: 24 (Android 7.0)
- **Target SDK**: 37 (Android 17)

## Building the App

### Prerequisites

- A recent Android Studio with Android Gradle Plugin 9.4 support
- JDK 17 or newer
- Gradle 9.8 (included via wrapper), Kotlin 2.4 (built-in Kotlin of AGP 9)

### Build Steps

1. Clone the repository:
   ```bash
   git clone https://github.com/kaveyro/ZekIPTV.git
   cd ZekIPTV
   ```

2. Build the project:
   ```bash
   ./gradlew assembleRelease
   ```

3. The APK will be generated in `app/build/outputs/apk/release/`

### Signing

For release builds, create a `keystore/keystore.properties` file (gitignored) with:
```properties
storeFile=your-keystore.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

### Baseline Profile

The startup profile in `app/src/release/generated/baselineProfiles/` is generated on a
device/emulator with API 33+:
```bash
./gradlew :app:generateReleaseBaselineProfile
```
Cold start can be measured with `./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest`.

### CI and releases

- `.github/workflows/ci.yml` runs unit tests, lint and a debug build on every push / pull request.
- `.github/workflows/release.yml` builds the signed release APK when a tag `v*` is pushed and
  attaches it to the GitHub release (the in-app update check reads it from there). It needs the
  repository secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` —
  use the same keystore as before, otherwise updates cannot be installed over existing versions.

## Installation

1. Enable "Unknown Sources" or "Install Unknown Apps" in your Android/Fire TV settings
2. Transfer the APK to your device
3. Install the APK using a file manager or ADB:
   ```bash
   adb install app-release.apk
   ```

## Configuration

On first launch, configure your IPTV playlist:
- Enter your M3U playlist URL
- Optionally add an XMLTV EPG URL for program guide
- The app will automatically fetch and parse the channels

## Performance Optimizations

- R8 code shrinking and resource minification for smaller APK size
- Optimized for Fire TV's limited hardware resources
- Channel list and EPG cache in SQLite (streamed via cursor instead of parsing 15+ MB JSON)
- Baseline Profile for a faster cold start
- Streaming XMLTV parser that only keeps programmes of the playlist's channels
- Efficient logo caching to minimize network usage
- Leanback support for Android TV launcher integration

## Screenshots

*(Add screenshots of your app here)*

## Contributing

Contributions are welcome! Please feel free to submit issues and pull requests.

## License

ZekIPTV is licensed under the [GNU General Public License v3.0](LICENSE).

It bundles the [Jellyfin Media3 FFmpeg decoder](https://github.com/jellyfin/jellyfin-androidx-media)
(GPL-3.0), which contains [FFmpeg](https://ffmpeg.org/).

## Version History

- **1.12.1**: Timeshift no longer reconnects without a pause when the provider ends the stream
  right away
- **1.12.0**: Guide and channel list stay current while the app is left open, no duplicate
  programmes with several EPG sources, maintenance pages no longer wipe the guide, a failed reload
  keeps the channel list and is retried once, readable error messages, parental lock also covers
  "continue watching" and autostart and locks again after leaving the settings, no playback started
  in the background; search finds TV programmes, "continue watching" entries can be removed,
  restarted or marked as watched and offer the next episode of a series
- **1.11.0**: Live streams reconnect when the server closes them, live connection is released in
  the background, failed EPG downloads no longer wipe the guide, last guide shown instantly at
  start; favourites, history and positions survive new Xtream credentials; stored movie/series
  catalog, faster search without a result limit, EPG address and channel numbers from the
  playlist, series with seasons / watched marks / automatic next episode, movie seeking with
  left/right on TV, optional zapping with up/down, guide with descriptions, reminders and a 20:15
  button, sorting of movies/series, touch gestures in the player, sleep timer warning, backup
  includes positions and rejects foreign files, parental lock also covers favourites
- **1.10.1**: UI/UX pass — scroll position kept in movie/series grids and search after the
  detail page, Back on Home no longer exits immediately (TV: focus to the rail, phone: press
  twice), Back in the player hides the controls first, pull-to-refresh keeps the category,
  initials for broken logos/posters, info bar with programme times and remaining time (VOD: end
  time), channel name while typing a number, channel numbers in the lists, category manager for
  live/movie/series categories, switch rows and EPG status in settings, feedback as snackbars,
  update progress in the update dialog, confirmation before backup import, visible focus ring in
  the light theme, screen stays on only while playing
- **1.10.0**: TV-Guide (EPG grid with catch-up) and first-start assistant
- **1.9.1**: Usability and design pass — catalog loading errors with retry instead of endless
  placeholders, confirmation before deleting playlists/EPG sources, validated input dialogs,
  PIN errors shown in the dialog, touch ripple and ⋮ channel actions on phones, readable playback
  errors with retry / next channel, timeshift start indicator, fixed channel numbers and zapping
  within the list playback was started from, TV focus fixes, clearer audio track names
- **1.9.0**: Timeshift (pause/rewind live TV), automatic frame rate matching, FFmpeg audio
  decoder (AC3/E-AC3/DTS), M3U → Xtream detection and Xtream login, SQLite storage for large
  playlists, Baseline Profile, in-app update check, targetSdk 37 (local network permission),
  CI workflows; license changed to GPL-3.0
- **1.8.0**: Catch-up, account info, parental PIN, aspect ratio / numeric channel input,
  picture-in-picture, media session, backup via file picker, performance and stability fixes,
  targetSdk 36 and updated dependencies
- **1.7.1**: Optimized Fire TV support
- Previous versions available in releases

---

**Note**: This app requires an active IPTV subscription or playlist from a legitimate provider. The developers are not responsible for the content accessed through this application.