# Zepp OS Bluetooth terminal (developer console)

This branch adds a small **developer terminal** to Gadgetbridge. It provides
predefined scripts for the Zepp OS `GRSP` sensor module (`0x25`) and read-only
commands for the watch filesystem (`0x30`), without recompiling for every attempt.

> **Status: research / experimental.** The GRSP command numbers and payload layouts are
> inferred from the watch firmware. They must be validated with a real BLE capture before
> being used in a production feature. This build exists to make that validation fast.

The protocol notes, command/response examples and the sensor table are documented in the
companion documentation PR **#7533** (`docs/zepp-os-grsp-sensor-streaming.md`).

## How to open it

1. Install the debug APK (`app-mainline-debug.apk`).
2. Connect the watch.
3. Device settings → **Developer** → **Bluetooth terminal (Zepp OS)**.
4. Choose a preset and tap **Load preset**, or edit the script directly, then press **Run**.
   Responses appear in the log below. The script stays in the editor, so you can change
   one line and run again without rebuilding the APK.

## Script syntax

One directive per line:

```text
# channel/module id, hex
endpoint=0025
# try true if the watch does not answer
encrypted=false
# ms between sends
delay=500
# pretty-print module 0x25 responses
interpret=grsp
# sleep before the next line
wait=1000
# raw hex payload
send=00
# raw UTF-8 payload
text=hm:fs+list=/mnt/data
# cmd 0x01 + all-sensor mask: returns the sensor table
grsp_desc
# cmd 0x01 + sensor mask: returns the description for that mask
grsp_set=barometer
# cmd 0x01 + mask, then cmd 0x03 (start sequence not confirmed)
grsp_start=barometer
# cmd 0x04 (stop, not confirmed)
grsp_stop
# cmd 0x02 with a sensor command byte
grsp_sensor_cmd=1
```

`grsp_start` accepts a comma-separated list of sensor names, and an optional `odr=`:

```text
grsp_start=gsensor,gyroscope,magnetic,barometer,odr=1
```

The console automatically sets `endpoint=0025` for the `grsp_*` directives.

## GRSP sensor types

| Name | Type |
|---|---:|
| `gsensor` | 1 |
| `gyroscope` | 2 |
| `magnetic` | 3 |
| `barometer` | 4 |
| `spo2_3pd` | 6 |
| `ppg_2pd` | 8 |
| `ppg_3pd` | 10 |
| `spo2_2pd` | 11 |
| `ppg_8pd_2led` | 23 |
| `ppg_5pd_2led` | 29 |

The mask sent by `grsp_set`/`grsp_start` is `1 << sensor_type`, little-endian `u32`.

## GRSP commands (inferred)

| Command | Meaning |
|---:|---|
| `0x00` | no response on the tested firmware |
| `0x01` | sensor description (`u32 mask` + `u8 odr`) |
| `0x02` | sensor command (start/stop/poll?) — not confirmed |
| `0x03` | start transfer — not confirmed |
| `0x04` | stop transfer — not confirmed |
| `0x05` | heartbeat/status — no response |

## Presets

The preset spinner above the log fills the editor with:

- **GRSP desc** — sends `cmd 0x01` with the all-sensor mask (`01 ff ff ff ff 00`).
  Use this first: the response tells which sensors the watch exposes and the field sizes.
- **Barometer** — description, then `set_sensor(barometer)` + start, wait 10 s, stop.
- **Motion** — accelerometer + gyroscope + magnetometer.
- **PPG/SpO2** — `ppg_2pd` + `spo2_2pd` (try other types if these are rejected).
- **GRSP probe / raw / scan / sweep / stop** — the research presets used during
  protocol discovery.
- **Files: list /**, **Files: list /mnt/data**, **Files: list /mnt/data/map** — list
  directories through the terminal endpoint `0x30`.
- **Files: free space /mnt/data** — read-only free-space query.
- **Files: download BioCharge minutes / wake-up** — read-only `getfile` requests for
  the two BioCharge files.

You can change `wait=10000` to a larger value to stream for longer.

## Read-only file presets

The filesystem domain is the terminal endpoint `0x30`, and its syntax is
`hm:fs+<command>=<path>`. The verified read-only commands are:

```text
text=hm:fs+list=/mnt/data
text=hm:fs+space=/mnt/data
text=hm:fs+getfile=/mnt/data/health_biocharge_mins_data
```

There is no `cd` command. To move between directories, change the path in `list=`
(or load the root/data/map preset and edit it). Do not use `pushfile`, `del`, `mv`,
`mkdir` or `rmdir` from this terminal unless you have a backup; they modify the watch.

## What to record

For each attempt, note:

1. The exact script (endpoint, encrypted, mask, odr).
2. Whether the watch replied at all.
3. For `cmd 0x00`: the full hex response, and whether it looks like a sensor mask.
4. For data frames: the first bytes, the length, and whether the length matches the
   `sample_size` reported by `cmd 0x00`.
5. Which sensors produce data and which are silent.

A useful convention for the research issue:

```text
[OK]   endpoint=0025 cmd=00 -> 14 bytes: ...
[OK]   barometer start     -> data frames every ~1 s: ...
[FAIL] ppg_2pd start       -> no data / error ...
```

## Related tools

The **Sensor streaming** developer screen reuses the same script engine, starts a
GRSP stream from checkboxes and exports every received line as CSV. See
`GRSP_SENSOR_STREAM.md`.

## Next steps (the two follow-up PRs)

1. **Barometer**: a minimal `ZeppOsGrspService` that asks for the description, starts the
   barometer, parses the sample, and exposes it as a barometer/altitude sample (or at least
   logs it). Include the validated packet format and a test.
2. **Continuous sensors**: a generic experimental service that can start/stop a selected
   sensor mask and forward samples to a listener (CSV/log first, UI later). Include the
   validated sample framing and the list of sensors tested per device/firmware.

Both PRs should include the raw capture notes, the confirmed command/payload layout, and
the limitations (BLE only, battery, sensor arbitration, raw data is not a health metric).

## Build

```bash
./gradlew :app:assembleMainlineDebug
```

The APK is written to:

```text
app/build/outputs/apk/mainline/debug/app-mainline-debug.apk
```
