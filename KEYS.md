# Getting your keys

Nuvio KE comes without keys, so TMDB, MDBList, Simkl and WeTrakr each run on your own. All of them are optional and free
to get. **If you only do one, do TMDB.**

| Service | What it adds | Where it goes on the TV |
|---|---|---|
| [TMDB](#tmdb) | Cast and studio pages, trailers, More like this, Picked for you | Settings › Integrations › TMDB API key |
| [MDBList](#mdblist) | Ratings, your lists and watchlist, sync | Settings › Trackers › MDBList |
| [Simkl](#simkl) | Sync, scrobbling, your Simkl library | Settings › Trackers › Simkl |
| [WeTrakr](#wetrakr) | Sync, scrobbling, ratings, your lists | Settings › Trackers › WeTrakr |

## How it works

1. Get the key on the service's website, on a computer or your phone.
2. On the TV, open that service in Settings. It shows a QR code.
3. Scan it with your phone, paste the key and press **Send to TV**. The TV checks the key and saves it.

- Your phone has to be on the **same Wi-Fi** as the TV, with any VPN off.
- **Get the key first, then open the QR code.** It works for 10 minutes and stops when you leave that screen on the TV.
- Made the key on a computer? Open the same website on your phone, sign in, and copy it from there.

## TMDB

1. Create a free account at [themoviedb.org](https://www.themoviedb.org/signup). TMDB's key pages aren't made for
   phones, so use a computer if you can.
2. Open [themoviedb.org/settings/api](https://www.themoviedb.org/settings/api), ask for a key and accept the terms.
3. Copy the **API Key**: 32 letters and numbers. The much longer *API Read Access Token* won't work.
4. On the TV, open **Settings › Integrations › TMDB API key**, scan the code and paste the key. You can also type it with
   the remote.

<img src="assets/screenshots/keys-integrations.jpg" width="560" alt="Settings, Integrations, with TMDB API key not set">

<img src="assets/screenshots/keys-tmdb.jpg" width="360" alt="The TMDB API key panel: a box to type the key and a place for the QR code">

The TMDB settings below it are greyed out until a key is saved. One key covers every profile on the TV.

## MDBList

1. Create a free account at [mdblist.com](https://mdblist.com).
2. Open [Preferences](https://mdblist.com/preferences/#api), find **API** and copy your key.
3. On the TV, open **Settings › Trackers › MDBList**, scan the code and paste the key.

<img src="assets/screenshots/keys-trackers.jpg" width="560" alt="Settings, Trackers: MDBList, Simkl and WeTrakr">

<img src="assets/screenshots/keys-mdblist.jpg" width="360" alt="The Connect MDBList panel">

That profile is connected straight away. Each profile adds its own MDBList key.

## Simkl

Simkl has two parts: an app ID for the TV, then a sign-in for each profile.

1. Create a free account at [simkl.com](https://simkl.com).
2. Open [simkl.com/settings/developer](https://simkl.com/settings/developer/) and create a new app. Any name works, such
   as "Nuvio on my TV". For the type, choose **TV, devices & command line**.
3. Copy its **Client ID**.
4. On the TV, open **Settings › Trackers › Simkl**, scan the code and paste the Client ID.
5. Choose **Connect**, scan the new code and approve Nuvio KE on Simkl.

<img src="assets/screenshots/keys-simkl.jpg" width="360" alt="The Set up Simkl panel with its three steps">

Other profiles on the same TV only need step 5.

## WeTrakr

WeTrakr is new in KE and not yet tested with a real account.

1. Create an account at [wetrakr.com](https://wetrakr.com).
2. Open [wetrakr.com/profile/settings/api](https://wetrakr.com/profile/settings/api). If you can create an app there, do
   that. If not, ask for one on [WeTrakr's Discord](https://discord.gg/XedDZYpFdh): their documentation says apps are
   added on request while the service is being tested.
3. Copy the **Client ID**. Never share the client secret; KE doesn't ask for it.
4. On the TV, open **Settings › Trackers › WeTrakr**, scan the code and paste the Client ID.
5. Choose **Connect** and approve it on WeTrakr. Other profiles only need this step.

## If something goes wrong

| What you see | What to do |
|---|---|
| The phone page doesn't open | Put the phone on the same Wi-Fi as the TV and turn off mobile data and any VPN. Guest Wi-Fi often blocks this. |
| "This code has expired" | Leave the screen on the TV, open it again and scan the new code. |
| TMDB didn't accept the key | Copy the 32-character API Key, not the Read Access Token. |
| Simkl doesn't know the ID | Copy the Client ID, not the app's name, and check the app type is "TV, devices & command line". |
| No QR code on the TV | Check that the TV is connected to your network. |

**Setting up a second TV?** A backup made with a PIN (Settings › Backup) carries your TMDB and MDBList keys. Simkl and
WeTrakr need setting up again there, and you can paste the same Client ID.

**Keep your keys private.** Don't post them, or a screenshot that shows them, in an issue or discussion.

Still stuck? Ask in [Discussions](https://github.com/Arshad-Kamal/Nuvio-KE/discussions).
