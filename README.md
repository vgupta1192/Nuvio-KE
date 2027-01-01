# Nuvio KE

The household media centre for Android TV, done properly. An unofficial fork of
[NuvioMedia's Nuvio](https://github.com/NuvioMedia/NuvioTV) with profiles that limit what kids see, a calendar,
trackers, Live TV and backups, tuned underneath so a 4K remux with lossless audio just plays and the player tells you
what it's doing.

NuvioMedia doesn't make, endorse or support KE, so bring KE problems here, not to them.

![Nuvio KE on a TV: Home, a show's page, picking a source, and Live TV](assets/screenshots/hero.jpg)


https://github.com/user-attachments/assets/de75164a-e5c4-408c-b980-94ef0a529095


## Install

- **APK:** [Releases](https://github.com/Arshad-Kamal/Nuvio-KE/releases). Take `armeabi-v7a` (most TV boxes, the
  Shield included); if Android says it isn't compatible, take `arm64-v8a`. It installs next to the official app
  (`com.nuvio.tv.ke`), so you can keep both.
- **Account:** sign-in and sync use your Nuvio account. On the same account, KE and the official app share addons,
  library, watch progress and settings both ways; use a separate account to keep them apart.
- **TMDB key:** bring your own, free from themoviedb.org (the API Key, not the Read Access Token). Add it in
  Settings › Integrations › TMDB API key, typed on the TV or sent from your phone by QR code. Until then TMDB
  settings are dimmed.
- **All keys, step by step:** [KEYS.md](KEYS.md) covers TMDB, MDBList, Simkl and WeTrakr, with pictures.
- **Updates:** once a day the app checks this repo's Releases and shows an Update pill; nothing installs without you.
  Turn it off in Settings › About.

## Why KE

- **You own the keys.** TMDB, MDBList, Simkl, WeTrakr and your Usenet servers all run on your own key or login. The APK
  carries no TMDB or tracker key, and has no analytics or crash reporting. Nothing reaches me unless you press Send on a
  report.
- **Nothing hidden.** A setting that can't apply right now is dimmed with the reason, a source that fails says why,
  and the player names the resolution, HDR and audio path it's using.
- **Measured, not guessed.** Defaults come from tests on real remuxes and a real Shield. 1.4.0's start-up work, for
  one, was timed there: big 4K remuxes start 0.3 to 1.4 s sooner.

## What you get

### For the household

- **Profiles:** PIN unlock by a D-pad button combination, asked again after time away, settings locked to the main
  profile, Live TV on or off per profile, and 40 offline avatars.
- **Kids limits:** a rating limit per profile on Home, Search, Discover, Continue watching and a title's page;
  content filter packs and your own blocked words; Hide a title from the profiles you tick; and Preview filters to see
  another profile's view.
- **Calendar:** a tab with the next episodes of every show in your library or that you've started, a week back to
  about a month ahead, and a Continue watching card in the week before a saved show premieres (with Show Unaired Next
  Up Episodes on). Turn it off in Settings › Layout.
- **Picked for you:** a Home row built on the TV once a day from what that profile watched, through your own TMDB key,
  and each pick says why. Rate a title Love, Like or Not for me to steer it.
- **Live TV:** M3U playlists, Xtream logins, XMLTV guides and Stremio TV catalogs in one channel list, with a live
  preview, full-screen zapping, now and next, favourites, channel search, and Country, Category and Language filters.
- **Library:** a History tab and shelves like "Not watched yet". Continue watching and Library can each come from
  Nuvio or a tracker.
- **Backup and restore:** every profile's settings, addons, library and history in one file, kept on the TV or saved
  to your phone. Passwords and keys go in only behind a backup PIN.
- **Design:** full-screen artwork, a top bar instead of the sidebar, and each title's own colours tinting the focus
  glow. Settings get a category rail. A title's page has a "Ready" line with the best source's resolution, HDR and
  audio, and an About sheet with release dates, age rating, scores, people, studios and the collection.

### For the picture and sound

- **Player badges:** resolution, HDR or Dolby Vision, and how the audio leaves the box (bitstream, MAT or PCM).
- **Set up for your TV:** on first start KE reads the box and display and sets buffer, frame-rate and network
  settings; undo them in Settings, or run Set up this TV again. Each film gets the cheapest connection setting that
  delivers twice its bitrate, and a file more than 10% longer or shorter than its title stops and asks before playing.
- **Audio, from the [ysosrs fork](https://github.com/ysosrs123/NuvioTV-Fork):** bitstreaming off per format (for
  receivers that claim a format, then play silence), audio diagnostics, and MAT packing for TrueHD (experimental).
  Release groups ranked by TRaSH Guides tiers, and a stream speed test.
- **Failures that explain themselves:** the error box says what went wrong (a web page instead of video, a sign-in
  page, too slow) and auto-play moves to the next source saying why. A source you pick by hand stops at the error box
  instead, with Retry first when it's only slow or not cached yet.
- **Controls:** one row, a Centred or Minimal layout, the title's logo, Previous episode across seasons, and a second
  Back to leave (you can turn that off).
- **Subtitles:** addon subtitles auto-synced to the ones in the video, a Manual sync timeline, presets (Standard,
  Large, High contrast, Soft), three built-in fonts plus your own, and an outline width.

### Your services

- **Stremio addons:** KE plays what your addons return, as Nuvio does.
- **MDBList:** your own API key, sent from your phone. Syncs what you watch, resumes across devices, uses your
  watchlist as the Library, adds titles to your lists, shows your lists as Home rows, and shows up to eight ratings on a title's page.
- **Simkl:** your own app id; each profile signs in with a code, playback scrobbles, and Simkl can be the Continue
  watching and Library source.
- **WeTrakr:** your own app id; each profile signs in with a code, and WeTrakr can be the Continue watching and
  Library source, with scrobbles, ratings, your lists on Home and in the Lists panel, and "More like this". New in 1.4.0 and not yet tested
  against a live account.
- **Usenet, built in:** your own news servers and Newznab indexers (NZBHydra2 and Prowlarr work), off until you turn
  it on per profile. Results get their own group in the sources list. Not yet tested here with a live provider.
- **P2P:** torrent sources are marked P2P and play through the built-in engine only with P2P Streaming on. A start
  waits up to 3 minutes while data keeps arriving, and auto-play skips them while P2P is off.
- **Rating posters and badges:** Posters+, RPDB and similar posters on cards, and Fusion badge packs.

## What KE leaves out

- **Plugins and scrapers, in-app debrid and Trakt.** Your addons already do all three. Trakt lists still arrive as
  addon catalogs, and KE syncs with MDBList, Simkl and WeTrakr instead.
- **Debrid stays in your addons.** KE plays the links your addons return; it never sends a torrent to a debrid
  account itself. To use a debrid service, set it up inside your addon. Usenet is built in, on your own servers,
  with no debrid in between.
- Also cut: layout presets, watch party, ambient mode, Jellyfin and Emby, post-play recommendations, Anime Skip, crash
  reporting, and the IAMF and MPEG-H decoders.

## Screenshots

<table>
<tr>
<td><a href="assets/screenshots/profiles.jpg"><img src="assets/screenshots/profiles.jpg" width="420" alt="Who's watching: profile picker"></a><br>Who's watching</td>
<td><a href="assets/screenshots/detail-episodes.jpg"><img src="assets/screenshots/detail-episodes.jpg" width="420" alt="A show's episodes on its detail page"></a><br>Episodes on a show's page</td>
</tr>
<tr>
<td><a href="assets/screenshots/player.jpg"><img src="assets/screenshots/player.jpg" width="420" alt="Player controls, paused"></a><br>Player controls</td>
<td><a href="assets/screenshots/player-subtitles.jpg"><img src="assets/screenshots/player-subtitles.jpg" width="420" alt="Subtitles panel in the player"></a><br>Subtitles panel</td>
</tr>
<tr>
<td><a href="assets/screenshots/library.jpg"><img src="assets/screenshots/library.jpg" width="420" alt="Library, All tab"></a><br>Library</td>
<td><a href="assets/screenshots/search-discover.jpg"><img src="assets/screenshots/search-discover.jpg" width="420" alt="Search and Discover: family movies from the TMDB Popular catalog"></a><br>Search and Discover</td>
</tr>
<tr>
<td><a href="assets/screenshots/settings-account.jpg"><img src="assets/screenshots/settings-account.jpg" width="420" alt="Settings, Account page"></a><br>Settings: Account and sync</td>
<td><a href="assets/screenshots/settings-audio-video.jpg"><img src="assets/screenshots/settings-audio-video.jpg" width="420" alt="Settings, Playback, Audio and video tab"></a><br>Settings: frame rate, resolution and Dolby Vision</td>
</tr>
</table>

## Credits and licence

Built on [NuvioMedia/NuvioTV](https://github.com/NuvioMedia/NuvioTV) by Tapframe and the Nuvio contributors, through
[ysosrs123/NuvioTV-Fork](https://github.com/ysosrs123/NuvioTV-Fork). Please support the official project.

GPL-3.0, like the original, with upstream copyright notices kept. Third-party components and their licences are in
[THIRD_PARTY_NOTICES.md](app/src/main/assets/licenses/THIRD_PARTY_NOTICES.md), which also ships inside the APK. Each
release attaches the source for the GPL and LGPL libraries the APK carries.

Questions, setup help and ideas: [GitHub Discussions](https://github.com/Arshad-Kamal/Nuvio-KE/discussions).

Found a bug? Use the [bug report form](https://github.com/Arshad-Kamal/Nuvio-KE/issues/new/choose);
[CONTRIBUTING.md](CONTRIBUTING.md) covers what to include and which pull requests I take.
