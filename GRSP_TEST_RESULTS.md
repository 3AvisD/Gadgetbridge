# GRSP test results (Amazfit Active 2)

Date: 2026-12-04
Device: Amazfit Active 2 (Round), firmware 7.26.0.3, Zepp OS 5
Build: `feat/zeppos-grsp-console` (debug)
Connection: BLE (forced) and BT Classic, both tested

## What was tested

The debug console sends raw chunked-2021 payloads to module `0x0025` and logs every
`RX 0025` response and every raw-sensor notification.

## GRSP commands

| Payload | Response |
|---|---|
| `00` | none |
| `00 00` | none |
| `00 01` | none |
| `01 00 00 00 00 00` | `02 03` |
| `01 01 00 00 00 00` (gsensor) | `02 01 01 00 00 00 03 03 03 03` |
| `01 10 00 00 00 00` (barometer) | `02 01 10 00 00 00 03 03 03 03` |
| `01 10 00 00 00 01` | same as above |
| `01 10 00 00 00 03` | same as above |
| `01 FF FF FF FF 00` | `02 01 5F 81 F9 FF` + 108-byte table |
| `02`, `02 00`, `02 01`, `02 02`, `02 03` | none |
| `02 10 00 00 00 00`, `02 10 00 00 00 01` | none |
| `03`, `03 00`, `03 01`, `03 02`, `03 03` | none |
| `03 10 00 00 00`, `03 00 00 00 00`, `03 FF FF FF FF` | none |
| `04` | none |
| `05` | none |
| `06`..`0F` | none |

## Findings

1. **`0x01` is the command that responds**, not `0x00`. It looks like a
   `get_sensor_description` / configuration request:
   - With an empty mask (`00 00 00 00`) it answers `02 03` (status 3).
   - With a single-sensor mask it answers `02 01 <mask LE> 03 03 03 03`.
   - With `FF FF FF FF` it answers a 112-byte table:
     `02 01 5F 81 F9 FF` followed by 27 four-byte entries.
2. The command IDs in the firmware-derived spec appear to be **off by one** for the
   description command. The response opcode is `cmd + 1` (`0x01` -> `0x02`).
3. `0x02`, `0x03`, `0x04` and `0x05` did not answer with the payloads tested.
   The start-transfer sequence is still unknown.
4. **Legacy raw sensor streaming works over BLE**:
   - `raw_sensor=true` sends the legacy start commands and enables notifications on
     `00000002-0000-3512-2118-0009af100700`.
   - Notifications observed:
     - type `0x00`: accelerometer samples (many per packet)
     - type `0x01`: 4-byte values (probably PPG or another raw channel)
     - type `0x07`: timestamps
   - No raw-sensor notifications were observed over BT Classic in these tests.
5. Starting GRSP (`0x03`) did not produce `RX 0025` data frames on either BLE or
   BT Classic, and no additional raw-sensor types appeared.

## Next step

Capture the official Zepp app while it opens a sensor screen (barometer / SpO2) and
compare the exact `0x25` sequence. The missing piece is the command/payload that
actually starts the GRSP stream, or the notification characteristic where the samples
arrive.

The console presets in this branch can be edited directly from the app, so the next
capture can be tested without rebuilding.

## Scope found (2026-12-04)

- **GRSP description works**: `cmd 0x01` with a single-sensor mask returns
  `02 01 <mask> <count> <field sizes...>`. A full scan of all 32 bits found
  **21 supported sensors** and their field layouts. See `GRSP_SENSOR_MAP.md`.
- **Legacy raw streaming works over BLE**: types `0x00` (accelerometer),
  `0x01` (4-byte values, PPG-like) and `0x07` (timestamps).
- **Raw sweep**: changing the `0x19` byte in the legacy start sequence did not
  enable additional raw types; only the same three types appeared.
- **Still missing**: the GRSP start command/payload and the notification path
  used for GRSP samples. `0x02`–`0x05` did not respond with the tested payloads.

## Physical validation (watch off-wrist, on a table)

### Accelerometer (`type 0x00`)

Watch face up on a table, not moving:

- X mean ≈ -40 (≈ 0.10 m/s²)
- Y mean ≈ +82 (≈ -0.20 m/s²)
- Z typical ≈ -4050 (≈ 9.7 m/s²)

Gravity is on -Z, exactly as expected for a watch lying face up. This confirms that
`type 0x00` is the accelerometer and that the axes are consistent.

### PPG (`type 0x01`)

| Condition | Mean value | Behaviour |
|---|---:|---|
| Sensor uncovered | ≈ 8375 | flat, standard deviation ≈ 5-10 |
| Sensor covered with fingers | ≈ 120000-126000 | much higher and variable; first samples saturated (`0x7FFFF`) |

The green LEDs turn on when the raw stream starts, and covering the optical sensor
changes the values dramatically. This confirms that `type 0x01` is the optical/PPG
channel.

### Raw stream wake-up

When the watch is off-wrist and idle, the raw stream does not always start after the
legacy start commands. Sending a find-device vibration first (`find=on`) wakes the
watch and the stream starts. This is a practical limitation of testing off-wrist.

### Barometer

Opening the barometer/altitude app on the watch did not produce any additional raw
notification types and did not make GRSP `0x03` stream. The barometer start sequence
is still unknown and needs a capture of the official app talking to the watch.
