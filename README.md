# Alfynix Music

**Created and developed by [Alfaaz Ahad](https://www.instagram.com/alfaazahad/) · Instagram: [@alfaazahad](https://www.instagram.com/alfaazahad/)**

Alfynix Music is an **ad-free** music player. Start a song, put another one next in the queue, and keep the albums you come back to. This is the **Open Edition**: the native Android and web player source with a small, playable catalog you can change yourself. No account, API key or paid service is needed to run the demo.

**[Listen to the official app](https://music.alfynix.in/app/)** · **[Download the Open Edition APK](https://github.com/alfynix-music/alfynix-music-open/releases/latest)** · **[Download source ZIP](https://github.com/alfynix-music/alfynix-music-open/archive/refs/heads/main.zip)** · **[MIT license](LICENSE)**

## Where you can listen

| Device | How to use it |
| --- | --- |
| **Android phone/tablet** | Install the signed Open Edition APK from Releases, or build it below. This is a Kotlin app with native screens, background playback and media controls. The 24 demo recordings are included in the APK. |
| **iPhone/iPad** | Open the [official player](https://music.alfynix.in/app/) or your own HTTPS deployment in Safari. **Share → Add to Home Screen → Add** installs the web app. No IPA or certificate required. |
| **Laptop/desktop** | Open the web player in a modern browser. The same code runs locally with Vite. |
| **TV** | You can try the web player in a compatible TV browser. Browser audio and remote navigation vary; there is no separately tested Android TV, Apple TV or smart-TV release. |

The **official listening app** and the **open-source demo** use different catalogs. The Open Edition installs alongside the official Android app, uses its own local library, and does not connect to the official app’s database. The sample audio and artwork were generated for this edition; no commercial recordings are included.

## Run your own copy

### Web player and iPhone PWA

Use Node.js 24 and pnpm 12.22.0. If pnpm isn't installed, run `npm install --global pnpm@12.22.0`.

```sh
git clone https://github.com/alfynix-music/alfynix-music-open.git
cd alfynix-music-open
pnpm install --frozen-lockfile
pnpm dev
```

Open the local address printed by Vite and select **Listen to the demo**. Try searching **Daybreak**, playing **Daybreak Prelude**, tapping the heart, and finding it in **Library → Liked Songs**. For a production build:

```sh
pnpm test
pnpm build
pnpm preview
```

To publish your copy, import **your fork** into Vercel (Vite preset, repository root, `pnpm build`, output `dist`). A static HTTPS host works too. Serve `/app/` and the assets from the site root; the production build includes the PWA manifest and a service worker for the player shell. To try the PWA on a phone, use the HTTPS site, not your laptop’s `localhost`.

### Native Android app

Open `android/` in Android Studio, install Android SDK Platform **35** and Build Tools **35.0.0**, and use a **JDK 17 or 21**. Sync Gradle, choose an Android 8+ device/emulator, and press **Run**. No Android signing credentials are needed for a debug build.

```sh
cd android
./gradlew assembleDebug testDebugUnitTest
```

On Windows, use `gradlew.bat`. Find the debug APK in `android/build/outputs/apk/debug/`. The wrapper pins Gradle **8.11.1**; you don't need a separate Gradle installation. The demo catalog is read from `../public/demo` during the Android build, so download the **whole repo**, not just `android/`.

**Signing your own release:** use Android Studio’s **Build → Generate Signed App Bundle or APK**, or generate your own key with alias `alfynix`, set `KEYSTORE` to its absolute path and `KS_PASS` to its password in your local shell, then run `bash android/build.sh` from the repo root. The script prints the output path. Never commit the keystore, password or a backend secret. Forks distributing their own app should choose a unique `applicationId` in `android/build.gradle` and their own app name. The sign-in callback scheme derives from the application ID.

## Bring your own music

Both clients understand the same JSON format. Start by editing [`public/demo/catalog.json`](public/demo/catalog.json) and adding audio and cover files alongside it. The checked-in samples already work; [`tools/make_demo.py`](tools/make_demo.py) is an optional generator, **not** a build prerequisite.

```json
{
  "songs": [{
    "id": "study-1-1",
    "name": "Daybreak Prelude",
    "artist": "Glass Keys",
    "artistId": "ensemble-1",
    "album": "First Light",
    "albumId": "volume-1",
    "art": "cover-1.png",
    "duration": 12,
    "language": "instrumental",
    "tags": ["Daybreak", "Instrumental", "Chill"],
    "links": [{"rate": 96, "url": "study-1-1.m4a"}]
  }]
}
```

- Keep stable IDs. `duration` is in seconds; `rate` describes an actual audio rendition in kbps. The player chooses the highest available rendition within the user's setting. Tags are browsable collections. Supply only recordings and artwork you have permission to distribute.
- For the bundled Android demo, use simple filenames (`.m4a` and `.png`, letters/digits/`-`/`_`). For a hosted catalog, use HTTPS media URLs or paths relative to the manifest. Serve accurate content types, byte ranges for seeking and appropriate CORS headers for web playback/downloads.
- To use your own backend, have it return this manifest. Set `VITE_CATALOG_URL` in the web `.env.local` and `CATALOG_URL` in your local Gradle properties or build environment. Leave them blank for the bundled demo. Both clients read the manifest into memory; a large production catalog should implement paginated lookup in `src/catalog.js` and Android’s `Catalog` rather than shipping the entire index.

### Optional: Google sign-in and synced libraries

Without cloud configuration, likes, listening history and playlists stay on the device. To enable sync:

1. Create **your own Supabase project**. Apply [`supabase/schema.sql`](supabase/schema.sql), [`supabase/discovery.sql`](supabase/discovery.sql), then [`supabase/catalog_library.sql`](supabase/catalog_library.sql) in its SQL Editor, once for a fresh database. The SQL includes row-level access policies.
2. Create a Google OAuth **Web application** client. Its authorized redirect URI is `https://YOUR-PROJECT.supabase.co/auth/v1/callback`. Enable Google in Supabase Auth and enter the Google client ID and secret **there**.
3. In Supabase Auth URL settings, allow your deployment’s `/app/` callback and `in.alfynix.music.open.auth://login/callback` (adjust for a different `applicationId`). For local web development, also allow `http://localhost:5173/app/`.
4. Copy `.env.example` to `.env.local` and set `VITE_SUPABASE_URL` and `VITE_SUPABASE_PUBLISHABLE_KEY`. For Android set `SUPABASE_URL` and `SUPABASE_PUBLISHABLE_KEY` in `~/.gradle/gradle.properties` or the build environment. Optionally set `WEB_PLAYER_URL` to the origin of **your** web deployment for Android share links. Restart Vite or rebuild the APK after changing configuration.

Only a **publishable** key belongs in a client. Never put an admin/service-role key or Google client secret in a `VITE_` variable, Gradle build field or mobile binary.

## Learn from the code

| Technology | What it does | Start here |
| --- | --- | --- |
| Kotlin, Jetpack Compose, Gradle | Android navigation, instant search, library and Now Playing screens | [`Screens.kt`](android/src/main/java/in/alfynix/music/Screens.kt) |
| AndroidX Media3 / ExoPlayer | Queue, background service, media session and audio focus | [`PlaybackService.kt`](android/src/main/java/in/alfynix/music/PlaybackService.kt) |
| Kotlin PCM processing | Stereo gain ramp and peak protection. Flat EQ + unity gain preserves samples. | [`BoostProcessor.kt`](android/src/main/java/in/alfynix/music/BoostProcessor.kt) |
| JavaScript, HTML, CSS, Vite | Browser player, iPhone PWA, offline shell and responsive UI | [`app/index.html`](app/index.html) · [`src/app.js`](src/app.js) · [`vite.config.js`](vite.config.js) |
| Web Audio, native `<audio>`, IndexedDB | EQ and booster, background-friendly iPhone playback, explicit offline saves | [`src/audio.js`](src/audio.js) · [`src/downloads.js`](src/downloads.js) |
| JavaScript recommendation logic | Ranking, recording deduplication and selection across home and radio | [`src/discovery.js`](src/discovery.js) · [`tests/`](tests/) |
| PostgreSQL, Supabase Auth | Optional private libraries and Google sign-in | [`supabase/`](supabase/) · [`src/library.js`](src/library.js) |
| Python, FFmpeg | Recreate the original stereo demo melodies and cover art | [`tools/make_demo.py`](tools/make_demo.py) |

## Downloads, integrity and contributions

There are no ad placements or advertising SDKs. Use the **Open Edition APK and `SHA256SUMS` from the same [GitHub Release](https://github.com/alfynix-music/alfynix-music-open/releases/latest)**. Verify them in the download folder with `sha256sum -c SHA256SUMS` (on macOS: `shasum -a 256 -c SHA256SUMS`). Android SDK Build Tools can also inspect the signature with `apksigner verify --print-certs Alfynix-Music-Open.apk`. These checks verify the file and signer, not an absolute guarantee against malware. You can review the source and build your own APK.

Maintainer signing certificate (SHA-256): `f34bcb4d3ffa4c11051c4e51fcc8d0127a916dbfb1e71b743cae9b2083f6d833`. Your locally signed build should have **your own** certificate.

**Want to experiment?** Use **Fork** to get a repo on your account, clone **your fork**, and push your changes there. A ZIP is enough if you just want to build. A pull request proposes changes here; opening or editing your fork does not modify this repository. The upstream code owner is `@alfynix-music`. You control the review settings on your own fork.

## Credit and license

**Developed by Alfaaz Ahad · [@alfaazahad](https://www.instagram.com/alfaazahad/).** The project source is available under the [MIT License](LICENSE). Keep the copyright and license notice with copies or substantial portions of the software. Dependencies retain their own licenses (including the Gradle wrapper under Apache 2.0). The MIT grant does not grant rights to third-party music, artwork, or a claim that your fork is an official Alfynix release.
