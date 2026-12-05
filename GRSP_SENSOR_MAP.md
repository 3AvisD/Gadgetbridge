# GRSP sensor map (Amazfit Active 2, fw 7.26.0.3)

Result of `cmd 0x01` with one bit set at a time on module `0x0025`.

Response format (empirical):

```text
02 01 <u32 mask LE> <u8 field_count> <field_count bytes: field sizes>
```

For an unsupported mask the response is `02 01 00 00 00 00` (mask 0, no fields).
For mask `0x00000000` the response is `02 03` (status 3).

| Sensor ID | Mask | Fields | Field sizes (bytes) | Notes |
|---:|---:|---:|---|---|
| 0 | `0x00000001` | 3 | 3, 3, 3 | 3-axis sensor (accel/gyro-like) |
| 1 | `0x00000002` | 1 | 5 | single 5-byte value |
| 2 | `0x00000004` | 1 | 4 | single 4-byte value |
| 3 | `0x00000008` | 1 | 0 | flag / no payload? |
| 4 | `0x00000010` | 3 | 3, 3, 3 | 3-axis sensor (barometer candidate) |
| 6 | `0x00000040` | 3 | 3, 3, 3 | 3-axis sensor |
| 8 | `0x00000100` | 3 | 5, 5, 5 | 3 × 5-byte fields |
| 15 | `0x00008000` | 3 | 4, 5, 4 | mixed fields |
| 16 | `0x00010000` | 2 | 3, 3 | 2 × 3-byte fields |
| 19 | `0x00080000` | 3 | 5, 5, 5 | 3 × 5-byte fields |
| 20 | `0x00100000` | 6 | 5, 5, 5, 5, 5, 5 | 6 × 5-byte fields (PPG-like) |
| 21 | `0x00200000` | 1 | 5 | 1 × 5-byte field |
| 22 | `0x00400000` | 1 | 5 | 1 × 5-byte field |
| 24 | `0x01000000` | 2 | 5, 5 | 2 × 5-byte fields |
| 25 | `0x02000000` | 4 | 5, 5, 5, 5 | 4 × 5-byte fields |
| 26 | `0x04000000` | 2 | 4, 5 | mixed fields |
| 27 | `0x08000000` | 2 | 5, 5 | 2 × 5-byte fields |
| 28 | `0x10000000` | 4 | 5, 5, 5, 5 | 4 × 5-byte fields |
| 29 | `0x20000000` | 16 | 16 × 5 | 16 × 5-byte fields (multi-PD PPG) |
| 30 | `0x40000000` | 6 | 6 × 5 | 6 × 5-byte fields |
| 31 | `0x80000000` | 16 | 16 × 5 | 16 × 5-byte fields |

Unsupported IDs in this firmware: 5, 7, 9, 10, 11, 12, 13, 14, 17, 18, 23.

## Raw legacy stream

Separate from GRSP, the raw-sensor characteristic
(`00000002-0000-3512-2118-0009af100700`) streams:

| Type | Content | Observed sizes |
|---:|---|---|
| `0x00` | accelerometer, multiple samples per packet | 146–158 bytes |
| `0x01` | 4-byte values, many per packet (PPG-like) | 30–102 bytes |
| `0x07` | timestamp for target type | 11 bytes |

Changing the `0x19` byte in the legacy start sequence
(`01 03 <v>` + `01 03 00 00 00 <v>` + `02`) did **not** enable any additional
raw types for the tested values (`00, 01, 02, 04, 08, 10, 18, 19, 1F, 3F, 7F, FF`).
Only types `0x00`, `0x01` and `0x07` were observed.

## Open question

The `cmd 0x01` response gives the sensor description, but the command/payload that
actually starts a GRSP stream is still unknown. `0x02`, `0x03`, `0x04` and `0x05`
did not respond with the tested payloads. The next step is a BLE capture of the
official Zepp app opening a sensor screen (barometer / SpO2).
