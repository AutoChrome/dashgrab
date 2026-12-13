# DashGrab

A personal Android app for getting footage off a Road Angel Halo Pro dash cam
over its Wi-Fi, without scrubbing through a timeline.

The Halo Pro is a DDPai X2S Pro inside. It serves a small read-only HTTP API on
`193.168.0.1` (clip lists via `/vcam/cmd.cgi?cmd=APP_PlaybackListReq` and
friends) and the recordings as plain files at `/<name>`.

## What it does

- Lists footage as **drives** (continuous runs of recording) and **events**
- Streams any drive as one continuous video, front or rear
- Downloads whole drives or ticked clips in the background, resuming after drop-outs
- Optionally joins each camera's clips into one video, losslessly, on the phone
- Uses the camera's Wi-Fi for camera traffic only, so mobile data can stay on
- Updates itself from this repo's GitHub releases

It never changes camera settings or deletes anything on the camera.

## Layout

- `android/` – the app (Kotlin, Jetpack Compose, Media3)
- `probe.py`, `explore.py` – read-only scripts used to work out the camera's API
- `mute_scan.py` – checks whether pressing mute leaves a mark we can find

## Releases

Every push to `main` that touches `android/` runs the tests, builds a signed APK,
tags it `v1.<build>` and publishes a GitHub release. The app checks for the latest
release when opened and offers to install it.

Signing needs two repository secrets: `DASHGRAB_KEYSTORE_BASE64` (the keystore,
base64-encoded) and `DASHGRAB_KEYSTORE_PASSWORD`. Locally the same key is read from
`android/keystore.properties`, which is never committed.

## Building locally

```powershell
cd android; .\gradlew.bat :app:assembleRelease
```
