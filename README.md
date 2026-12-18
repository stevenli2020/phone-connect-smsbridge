# Phone Connect SMS Companion APK (smsbridge)

Minimal Android app (`com.phoneconnect.smsbridge`, v1.0.0) for a Xiaomi Mi Note 3
(Android 9 / API 28 / MIUI, non-root). It holds `READ_SMS` and exposes **read-only** inbox data
over a loopback HTTP server (`127.0.0.1:8088`) inside a foreground service. The Raspberry Pi reaches
it with `adb forward tcp:18088 tcp:8088`, so no phone WiFi IP is needed.

> **Local build was intentionally skipped** when this project was generated (the generating
> sandbox has restricted network access and no Android SDK). The project has therefore not been
> compiled by the generator. Build it with the included GitHub Actions workflow or on an x86_64 machine.

## Toolchain (kept consistent everywhere)

| Component     | Version |
|---------------|---------|
| Android Gradle Plugin | 7.4.2 |
| Gradle (wrapper)      | 7.5 |
| JDK for the build     | 11 (Temurin) |
| compileSdk / targetSdk / minSdk | 28 / 28 / 28 |
| build-tools           | 30.0.3 |
| Dependency            | `org.nanohttpd:nanohttpd:2.3.1` (app module only) |

The CI workflow briefly uses JDK 17 only to run `sdkmanager` (current Android cmdline-tools need
it), then switches to JDK 11 for Gradle/AGP.

## Build with GitHub Actions (recommended)

1. Create an empty GitHub repository (private is fine).
2. From this project's root directory:
   ```bash
   git init -b main
   git add .
   git commit -m "Initial commit: smsbridge APK"
   git remote add origin git@github.com:<you>/<repo>.git   # or the https URL
   git push -u origin main
   ```
   Pushing to `main` triggers the workflow automatically.
3. To run it manually: open the repo's **Actions** tab, choose **Build debug APK** in the left
   list, click **Run workflow**, pick `main`, and confirm.
4. When the run finishes (about 3-6 minutes), open the run page. Under **Artifacts** at the bottom,
   download **app-debug** (a zip containing `app-debug.apk`) and unzip it.

No secrets are required. The workflow has `permissions: contents: read` and builds a debug APK only.

## Build locally (x86_64 Linux/macOS/Windows; not the Pi, which is arm64)

Needs JDK 11 and Android SDK with `platforms;android-28` and `build-tools;30.0.3`
(set `ANDROID_HOME` or `local.properties` `sdk.dir=`).

```bash
./gradlew assembleDebug
# -> app/build/outputs/apk/debug/app-debug.apk
```

## Install, grant, start, forward (from the Pi)

```bash
cd /root/phone_connect
docker compose exec -T phone_connect adb install -r /path/to/app-debug.apk
docker compose exec -T phone_connect adb shell pm grant com.phoneconnect.smsbridge android.permission.READ_SMS
docker compose exec -T phone_connect adb shell am start -n com.phoneconnect.smsbridge/.MainActivity
docker compose exec -T phone_connect adb forward tcp:18088 tcp:8088
```

Opening the activity starts the foreground service automatically.

## API (via the forwarded port)

```bash
docker compose exec -T phone_connect curl -s http://127.0.0.1:18088/health
docker compose exec -T phone_connect curl -s http://127.0.0.1:18088/summary
docker compose exec -T phone_connect curl -s "http://127.0.0.1:18088/messages?page=1&page_size=20"
docker compose exec -T phone_connect curl -s "http://127.0.0.1:18088/messages?page=1&page_size=20&unread_only=1"
docker compose exec -T phone_connect curl -s "http://127.0.0.1:18088/message/<id>"
docker compose exec -T phone_connect curl -s -X POST http://127.0.0.1:18088/refresh
```

| Route | Notes |
|-------|-------|
| `GET /health` | always 200; `permission_granted` reflects READ_SMS |
| `GET /summary` | `total`, `unread`, `last_refresh_ms`, `generated_at_ms`, `sims[]` |
| `GET /messages` | `page` (>=1, else 400), `page_size` (default 20, clamped 1..100, non-numeric -> 400), `unread_only` (`1`/`true`); `total` is the count under the filter; 120-char `body_snippet` |
| `GET /message/{id}` | full `body`; 404 if missing, 400 if id is not a number |
| `POST /refresh` | forces a re-query; returns the `/summary` JSON |

Errors: `{"error":"...","code":"BAD_REQUEST|PERMISSION_DENIED|NOT_FOUND|METHOD_NOT_ALLOWED|INTERNAL"}`
with HTTP 400 / 403 / 404 / 405 / 500. Without READ_SMS every endpoint except `/health` returns 403.
Metadata is cached for 5 s; timestamps are epoch milliseconds.

## SIM info notes

`sim_display_name` / `sim_number` come from `content://telephony/siminfo`, which Android 9 often
restricts for normal apps, and `number` is frequently empty. Expect nulls; the Pi applies the
fallback `number -> display_name -> SIM<sub_id>`. If a message's `sub_id` has no matching siminfo
row, the app falls back to the single active-slot row (`sim_id >= 0`) only when exactly one exists.

## MIUI settings (manual, once)

Settings -> Apps -> Manage apps -> Phone Connect SMS:
- **Autostart**: on
- **Battery saver**: **No restrictions**
- Background running / lock the app in the Recents screen if MIUI still kills it

The app does not use keep-alive hacks, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, or
`RECEIVE_BOOT_COMPLETED`. After a phone reboot, the Pi restarts it with the `am start` command above.

## Security and privacy

- The server binds `127.0.0.1` only, never `0.0.0.0`.
- There is **no token authentication**: any app on the phone that holds the INTERNET permission can
  call `127.0.0.1:8088` and read SMS. Access control relies on the adb channel; the Pi must not
  expose its forwarded port 18088 on Tailscale or any other interface.
- SMS bodies and numbers are never written to logcat, files, or the network (beyond the loopback
  response). Only exception class names are logged. Nothing is persisted.
- Permissions: `READ_SMS`, `INTERNET`, `FOREGROUND_SERVICE` only.

## Sanity check before relying on it (MIUI)

MIUI's Messaging app can separate service/verification messages from the normal inbox. Confirm
they are present in `content://sms/inbox`:

```bash
docker compose exec -T phone_connect adb shell content query --uri content://sms/inbox --projection _id,read --sort "date DESC"
```

## Project layout

```
.github/workflows/build-apk.yml
app/build.gradle
app/src/main/AndroidManifest.xml
app/src/main/java/com/phoneconnect/smsbridge/{MainActivity,SmsService,SmsRepository,SmsHttpServer}.java
build.gradle  settings.gradle  gradle.properties
gradlew  gradlew.bat  gradle/wrapper/{gradle-wrapper.jar,gradle-wrapper.properties}
```
