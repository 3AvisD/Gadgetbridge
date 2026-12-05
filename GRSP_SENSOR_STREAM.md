# Zepp OS sensor streaming (developer tool)

This branch adds a log-only **Sensor streaming** screen for Zepp OS devices. It is
the UI companion to the Bluetooth terminal: it starts the GRSP sensor stream and
keeps a CSV copy of everything received.

> **Status: experimental.** The GRSP command numbers and payload layouts are
> inferred from the watch firmware. Raw samples are diagnostic data, not a health
> metric. Keep the watch connected and do not use this instead of the normal
> activity/sensor sync.

## How to open it

1. Connect the watch.
2. Device settings → **Developer** → **Sensor streaming**.
3. Select one or more sensors, set the ODR and tap **Start**.
4. Tap **Stop** when finished.
5. Tap **Export CSV** and choose where to save/share the file.

## Sensors

The screen exposes the sensors used during the GRSP research:

- accelerometer (`gsensor`)
- gyroscope (`gyroscope`)
- magnetometer (`magnetic`)
- barometer (`barometer`)
- PPG (`ppg_2pd`)
- SpO2 (`spo2_2pd`)

Additional sensor types can still be started from the Bluetooth terminal with
`grsp_start=<name>`.

## CSV format

The CSV has two columns:

```text
captured_at,line
"2026-12-05T18:00:00.000-06:00","RX 0025  cmd=0x00 len=... | ..."
```

`captured_at` is the phone time when the line was received. `line` is the raw
terminal line, including the TX/RX prefix and the decoded GRSP summary. Keeping the
raw line means the capture can be re-parsed later if the field layout changes.

## Relationship to the other PRs

- The terminal and the preset scripts are in the companion console PR.
- The GRSP protocol notes and the 21-sensor map are in the documentation PR.
- This screen only adds logging and CSV export; it does not create new protocol
  commands or write anything to the watch.

## Build

```bash
./gradlew :app:assembleMainlineDebug
```
