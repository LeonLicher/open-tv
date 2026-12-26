# Fred TV Smart for Android TV

A standalone, landscape Android app for live TV. It runs without a PC and uses its own app ID, `tv.fred.smart`. The app works with a D-pad and requires Android 8.0 or later. No channels, accounts or Windows library files are bundled.

## Install on the GloriaForce SpaceX

1. Copy the signed `dist/Fred-TV-Smart.apk` to a USB stick.
2. Open the APK with the box's file manager. If prompted and supported, allow that file manager to install apps, then turn the permission off after installation.
3. Launch **Fred TV Smart** and choose **+ Source**. Use **Xtream Codes** for a server address including its scheme and port, username and password. Use **M3U playlist URL** for an HTTP(S) playlist with an optional XMLTV address.
4. Open **Live TV** to check playback. Wait for the guide to finish loading before trying the sports shortcuts. Sources appear at the bottom of **Settings** for editing, refreshing, disabling or removing them.

### Updating and editing a source

Install the new APK over the existing app and choose **Update**. Uninstalling first deletes your saved data. In **Settings**, scroll down to the source name and choose **Edit**. Change the fields, then press **Save**. The app preserves the source ID and enabled state. Favorites and history remain linked where stream IDs or M3U stream URLs stay the same.

### Keyboard

Press **OK** on a text field to open the built-in German QWERTZ keyboard. Use **⇧** for a capital letter, **#+=** for symbols, and **Fertig** to apply the text to that field. **Back** discards the current keyboard draft. Use **Save** in the source form to commit changes. Passwords and playlist URLs are masked unless you press **Anzeigen** in the keyboard.

Choose **Settings → Keyboard → Android keyboard** to use the box’s keyboard instead. **Android keyboard settings** opens the system input settings on supported devices. The built-in German layout only affects Fred TV Smart.

Use HTTPS where your provider supports it. The app allows HTTP for legacy feeds. HTTP sends playlist data and logins in clear text. Login data is saved in app-private preferences on the box. Removing a source deletes its saved login. App backups are disabled. Football requests to ESPN include the competition and date. Team images come from ESPN's image service.

## Remote controls

- Move with the arrows and select with **OK**. **Back** closes playback, returns to the top tabs or takes you back to Sports.
- Press **Right** or hold **OK** on a channel to favorite, hide, select one stream or remove it from history. Favorites and history refer to individual streams. History remembers up to 100 successful plays.
- Choose **Search** for channels and current guide titles, subtitles and descriptions. Programme search starts at two characters. Focus on an Xtream channel without listings to check its individual guide.
- **Sports** lists live events first, hides scores, and shows fixtures for today and the next two days. The filter includes Bundesliga, 2. Bundesliga, Champions League, DFB-Pokal, Premier League and Darts. Football listings use ESPN's unofficial scoreboard. Darts depends on your XMLTV listings. Times use the box's timezone.
- **DE only** starts enabled and remembers your choice. Turn it off to see international streams in Sports. Live TV and Search are unaffected.
- **Matchday** checks guide listings up to 24 hours before kickoff. **Coverage from** shows the earliest matching broadcast; press **OK** and choose **Tune in** to switch to that channel early. Generic slots such as "Bundesliga 26/27" match only when they span exactly one kickoff, and later same-day slots are treated as replays. Overlapping darts listings from different countries form one row. **Vorberichte** means coverage is already on air. **Konferenz** has its own row for each competition and kickoff time. Matching uses the teams, competition, TV guide descriptions and venue clues. Premier League listings marked "PL" can match by stadium. When several games kick off together, **Browse channels** lets you try listings that identify only the league. Auto skips those channels. It can miss or misidentify broadcasts when listings are incomplete.
- Press **OK** on a playable event to choose **Auto** for ranked playback with retries, or select a specific stream for a single attempt. The picker includes unfamiliar quality labels. Numbered Sky Bundesliga feeds share a match only when the number, provider and broadcast agree. **Find channel** searches for the home team, Konferenz or darts if no stream matches.
- Channels and the TV guide are cached on the box. After a restart Matchday appears immediately and refreshes in the background: the guide hourly, the channel list every 12 hours or on **Refresh**. If the saved guide is older than 6 hours, the German sports channels' own schedules (Sky, DAZN and others) are fetched first, usually within 1–2 seconds, so today's games become playable before the full guide finishes. Every full refresh also stores these schedules up to 5+ days ahead.
- **Auto quality** ranks channel names by advertised resolution. Playback tries alternatives on errors or sustained buffering. Sports prefers DE channels first. Actual decoding, including UHD and HDR, depends on the device and stream.
- **Settings → Start screen** chooses the initial tab. The separate **Start with TV** option makes the app available as a Home app on compatible firmware. It is off by default. Choosing it as the default changes the Home button. Restore the original Home app in Android settings. Some boxes lock that setting or resume the last app after standby.

## Scope

This build covers the desktop fork's custom live TV and sports features. The Android app uses Java views and Media3, with separate implementations of the matching rules. Desktop-only tools such as recording and re-streaming, file-based imports, video-on-demand and series browsing are outside this build. No Windows settings, favorites or provider credentials sync to the box.

## Rebuild on Windows

Install a Java 17 or 21 JDK, Android SDK platform 36 and build tools 35.0.0. Set `JAVA_HOME` and `ANDROID_HOME` if they are installed in custom locations. From the repository root in PowerShell, run

```powershell
.\android-tv\Build-TV.ps1
```

This runs the unit tests, builds the release APK and verifies its signature before copying it into `dist`. The first run creates a signing key and a Windows user-protected password under `%LOCALAPPDATA%\FredTVSmart\Signing`. Keep that signing identity for updates. Losing it requires uninstalling the old app and re-entering the library. Never commit signing material. Increase the version code in `build.gradle` for new releases.

For development, run `.\gradlew.bat testDebugUnitTest lintDebug assembleDebug` inside `android-tv`. Debug and release APKs use different signing identities. Use a separate emulator for debug builds.

For a playback smoke test, use a test account or playlist with two streams named **Test UHD** and **Test HD**. Have the first URL return an error and the second play a short test clip. With Auto quality on, check that only one row appears, playback falls back to HD and History lists the HD stream. Verify that Back ends playback without retrying.
