# U Audio Recorder

An Android prototype for capturing playback from one user-selected app, when that source app and Android allow playback capture.

## Build

The GitHub Actions workflow builds a debug APK on pushes to `main` and on manual runs. Download the APK from the workflow run's Artifacts section.

## Requirements

- Android 10 (API 29) or later.
- Microphone/audio permission and Android screen-capture consent.
- The source app must allow playback capture. This app does not bypass source-app capture policies or DRM.

## Current prototype

- Lists launchable installed apps.
- Selects one app and filters playback capture by its UID.
- Saves captured PCM audio as a WAV file in Music/UAudioRecorder.
- Recording runs only while this activity remains open.

This prototype is not affiliated with U Campus. Use it only for audio you are authorized to record.
