# Zepp OS GRSP sensor streaming notes

Research notes for the Zepp OS **GRSP** sensor-streaming module (`0x25`), obtained on an
Amazfit Active 2 (Round), firmware `7.26.0.3`, Zepp OS 5.

These notes are the documentation part of the work; the command console used to obtain
them is in the companion MVP pull request (#7532).

## How the data was obtained

- A debug build of Gadgetbridge with the **Zepp OS command console**.
- The console sends chunked-2021 payloads to module `0x0025` and prints every response.
- The watch was connected over BLE.
- All observations were made on the author's own device.

Example console script:

```text
endpoint=0025
encrypted=false
delay=500
interpret=grsp
grsp_desc
grsp_set=barometer
grsp_start=barometer
wait=10000
grsp_stop
```

## Commands tested

| Command | Payload used | Response | Interpretation |
|---:|---|---|---|
| `0x00` | none / `00` / `01` | none | no response on this firmware |
| `0x01` | `u32 sensor_mask` (LE) + `u8 odr` | `02 01 <mask> <count> <sizes...>` | returns the sensor description/configuration |
| `0x02` | `00`, `01`, `02`, `03`, or mask + value | none | not confirmed |
| `0x03` | none, `00`, `01`, `10 00 00 00`, mask + config | none | no data streamed |
| `0x04` | none | none | not confirmed |
| `0x05` | none | none | no response |

The only command that consistently answered was **`0x01`**. The command numbers in the
firmware-derived notes are therefore not fully confirmed; the description command is
`0x01`, not `0x00`.

## How to read the response table (simple)

A response to `0x01` looks like this:

```text
02 01 10 00 00 00 03 03 03 03
```

Read it as:

| Bytes | Meaning |
|---|---|
| `02` | response to command `0x01` |
| `01` | status (success) |
| `10 00 00 00` | returned sensor mask, little-endian (`0x00000010`) |
| `03` | number of fields in the sample |
| `03 03 03` | size in bytes of each field |

So `0x10` (sensor 4) returns **3 fields of 3 bytes**.

Other examples:

| Request | Response | Meaning |
|---|---|---|
| `01 00 00 00 00 00` | `02 03` | empty mask: status 3, no sensors |
| `01 01 00 00 00 00` | `02 01 01 00 00 00 03 03 03 03` | sensor 0: 3 × 3 bytes |
| `01 10 00 00 00 00` | `02 01 10 00 00 00 03 03 03 03` | sensor 4: 3 × 3 bytes |
| `01 FF FF FF FF 00` | `02 01 5F 81 F9 FF` + table | all-sensors request: returned mask + table |

> Note: the all-sensors response returns `0xFFF9815F`, which has bit 23 set, but the
> individual probe for sensor 23 returned `02 01 00 00 00 00` (no data). The meaning of
> the returned mask for unsupported bits still needs confirmation.

An unsupported sensor bit returns:

```text
02 01 00 00 00 00
```

(mask 0, no fields).

## Supported sensor IDs

Scanning all 32 bits with `0x01` found 21 supported sensors:

| Sensor ID | Mask | Fields | Field sizes (bytes) |
|---:|---:|---:|---|
| 0 | `0x00000001` | 3 | 3, 3, 3 |
| 1 | `0x00000002` | 1 | 5 |
| 2 | `0x00000004` | 1 | 4 |
| 3 | `0x00000008` | 1 | 0 |
| 4 | `0x00000010` | 3 | 3, 3, 3 |
| 6 | `0x00000040` | 3 | 3, 3, 3 |
| 8 | `0x00000100` | 3 | 5, 5, 5 |
| 15 | `0x00008000` | 3 | 4, 5, 4 |
| 16 | `0x00010000` | 2 | 3, 3 |
| 19 | `0x00080000` | 3 | 5, 5, 5 |
| 20 | `0x00100000` | 6 | 5, 5, 5, 5, 5, 5 |
| 21 | `0x00200000` | 1 | 5 |
| 22 | `0x00400000` | 1 | 5 |
| 24 | `0x01000000` | 2 | 5, 5 |
| 25 | `0x02000000` | 4 | 5, 5, 5, 5 |
| 26 | `0x04000000` | 2 | 4, 5 |
| 27 | `0x08000000` | 2 | 5, 5 |
| 28 | `0x10000000` | 4 | 5, 5, 5, 5 |
| 29 | `0x20000000` | 16 | 16 × 5 |
| 30 | `0x40000000` | 6 | 6 × 5 |
| 31 | `0x80000000` | 16 | 16 × 5 |

Unsupported IDs on this firmware: `5, 7, 9, 10, 11, 12, 13, 14, 17, 18, 23`.
Sensor 23 is listed as unsupported because its individual probe returned no data, even
though the all-sensors response mask sets its bit; that discrepancy still needs
confirmation.

The 3 × 3-byte entries are consistent with 3-axis sensors. The groups of 4, 6 and 16
5-byte fields are consistent with multi-photodiode PPG sensors.

## Legacy raw stream (already working)

Separate from GRSP, the raw-sensor characteristic
`00000002-0000-3512-2118-0009af100700` streams:

| Type | Content | Observed |
|---:|---|---|
| `0x00` | accelerometer, several samples per packet | 146–158 bytes |
| `0x01` | 4-byte values, many per packet (PPG-like) | 30–102 bytes |
| `0x07` | timestamp for the target type | 11 bytes |

Physical checks with the watch off-wrist on a table:

- **Accelerometer (`0x00`)**: face up and still → X ≈ -40, Y ≈ +82, Z ≈ -4050
  (≈ 9.7 m/s²). Gravity is on -Z, as expected.
- **PPG (`0x01`)**: sensor uncovered → ≈ 8375 and flat; sensor covered with fingers
  → ≈ 120000–126000 and variable. The green LEDs turn on with the stream.

The raw stream sometimes needs the watch to be woken up; sending a find-device
vibration first makes it start reliably.

## Limitations

- The GRSP **start-transfer** command/payload is still unknown. `0x02`–`0x05` did not
  start a stream with the tested payloads.
- The barometer is described (sensor 4, 3 × 3 bytes) but has not been streamed yet.
- Opening the watch's barometer app did not produce additional raw or GRSP data.
- Raw samples are not finished health metrics; Gadgetbridge does not derive sleep,
  stress, HRV, BioCharge, etc. from them. Accelerometer samples can still be forwarded
  to `SleepAsAndroidSender` for Sleep as Android when that integration is active.
- The tests were done over BLE; BT Classic was not validated for raw notifications.

## Next steps

1. Capture the official Zepp app while it opens a sensor screen (barometer/SpO2) to
   obtain the exact GRSP start sequence.
2. Implement the start/stop sequence and parse the samples using the field table above.
3. Then build the barometer and continuous-sensor features on top of the console.

## Reproducing

The console and the `GRSP` helpers are in the companion pull request **#7532**
(`feat/zeppos-grsp-console-pr`). It is a developer tool under
**Device settings → Developer → Zepp OS command console**.

## AI disclosure and clean-room

Developed with AI assistance; the changes were reviewed and tested on the author's own
device. All protocol observations were made on the author's own hardware. No vendor
code, decompiled material, leaked data or personal identifiers are included.
