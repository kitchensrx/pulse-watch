# Pulse Watch

A heart-rate, HRV and symptom tracker for Whoop straps (4.0 / 5.0 / MG), built for spotting the quick changes that come with dysautonomia (POTS and similar). It runs in the browser and reads the strap's standard Bluetooth heart-rate signal, so it needs no Whoop subscription.

## Use it
1. Turn on **Heart Rate Broadcast** for your strap in the Whoop app (do this before your membership ends).
2. Open the site in **Chrome or Edge** (Android, Windows, Mac, ChromeOS). On iPhone/iPad use the **Bluefy** browser.
3. Tap **Connect strap**. Tap **Demo** to try it with simulated data.

## Features
- Live HR, 30-second change, HRV (RMSSD) and HR steadiness, with alerts for rapid rises/drops and sustained high/low HR
- One-tap symptom and context logging, stamped with your heart rate
- Guided active stand test (lie, then stand) with minute-by-minute results
- Daily history, multi-day trends, symptoms by time of day, contexts that tend to precede symptoms
- Early warning that learns the heart-rate pattern before your own logged symptoms
- CSV export, printable doctor report, full backup/restore

All data stays in the browser on your device. Nothing is uploaded.

Not a medical device. Share the reports with your clinician.

## Android app
The Android app records in the background all day (screen off), shows your heart rate and quick symptom buttons in a notification, and raises alerts and early-warning heads-ups even when the app is closed. It uses the same screens as the website.

Install the latest build: https://github.com/kitchensrx/pulse-watch/releases/latest/download/pulse-watch.apk

Every push to `main` builds a new APK with GitHub Actions and publishes it as a release. Builds are signed with the key in the `KEYSTORE_B64` / `KEYSTORE_PASSWORD` repository secrets so each update installs over the last one.
