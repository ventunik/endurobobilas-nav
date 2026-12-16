# Endurobobilas Nav — project status

Android navigation app for enduro/rally riding (GPX track following, rally tripmeter, ELM327 OBD2).
Package `com.endurobobilas.nav`, minSdk 26, targetSdk 35. Kotlin, osmdroid 6.1.20 + Mapsforge 0.21.

## Current version: 0.3.0 (2026-12-16) — waiting for on-bike testing

| Phase | Status |
|---|---|
| 1. Map (online + offline Mapsforge), GPX import, track following, off-track alarm, tripmeter, dashboard, remote buttons | Built, not yet tested on a tablet |
| 2. OBD2 ELM327 (Bluetooth Classic / BLE / Wi-Fi), 10 engine widgets, fault codes read/clear | Built, unit-tested with simulated adapter, not yet tested on a bike |
| 2b. Android Auto (`car/` package, Car App Library 1.4.0): map + GPX tracks + rider arrow on the head unit, info card (next waypoint, remaining, off-track), zoom, heading/north-up | Built (v0.3.0), not yet tested on a phone + Android Auto screen |
| 3. Background tracking (foreground service), ride recording → GPX | Not started |
| 4. Roadbook viewer, turn-by-turn routing | Not started |

## Field test checklist (Kove 450 Rally, KTM 690 Enduro, Galaxy Tab)

Note results here, then bring them back to Claude.

- [ ] APK installs; location permission prompt appears
- [ ] GPS fix, speed and CAP plausible; trip counts correctly vs bike odometer
- [ ] GPX import (button and "Open with"), track drawn, waypoints named
- [ ] Track following: distance to end, next waypoint, off-track alarm + beep + arrow
- [ ] Offline .map import and display
- [ ] Remote controller buttons work / learning works
- [ ] Landscape and portrait layouts readable in sunlight
- [ ] OBD: adapter type (Classic / BLE / Wi-Fi): ______
- [ ] OBD status line text on each bike: ______
- [ ] "Values this bike supports" list — Kove: ______  KTM: ______
- [ ] Coolant / RPM / voltage values plausible
- [ ] Fault code read (and clear, if needed)
- [ ] WhatsApp: tapping/sharing a .gpx offers Endurobobilas Nav and imports it
- [ ] Android Auto (phone only, not tablets): after enabling Android Auto developer mode → "Unknown sources",
      the app appears on the car/bike screen; map, track, arrow, info card, zoom and off-track toast work

## Building

```powershell
.\build-apk.ps1
```

Output: `..\EndurobobilasNav-<version>.apk`. Toolchain lives in `C:\Android` (JDK 17, Gradle 8.11.1, Android SDK 35).
Java on this PC needs `JAVA_TOOL_OPTIONS=-Djdk.net.unixdomain.tmpdir=C:\Android\tmp` (set by the script),
otherwise Gradle fails with "Unable to establish loopback connection".

Bump `versionCode`/`versionName` in `app/build.gradle.kts` for each release.

## Signing key — do not lose

`app/endurobobilas.keystore` (password `endurobobilas`) signs every build. Tablets only accept updates
signed with the same key; if it is lost, everyone must uninstall (losing trips/tracks) and reinstall.
Keep a backup copy outside this PC.
