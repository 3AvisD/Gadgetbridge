/*  Copyright (C) 2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Experimental helpers for the Zepp OS GRSP sensor streaming module (0x25).
 *
 * <p>The command numbers and payload layouts below are <b>inferred</b> from the watch
 * firmware and must be validated with a real BLE capture before being relied on. This
 * class exists only to make the debug console easier to use while that validation is
 * being done.</p>
 */
public final class ZeppOsGrspCodec {
    public static final short MODULE = 0x0025;

    public static final byte CMD_GET_DESCRIPTION = 0x00;
    public static final byte CMD_SET_SENSOR = 0x01;
    public static final byte CMD_SENSOR_CMD = 0x02;
    public static final byte CMD_START = 0x03;
    public static final byte CMD_STOP = 0x04;
    public static final byte CMD_HEARTBEAT = 0x05;

    public static final Map<String, Integer> SENSORS = new LinkedHashMap<>();

    static {
        SENSORS.put("gsensor", 1);
        SENSORS.put("gyroscope", 2);
        SENSORS.put("magnetic", 3);
        SENSORS.put("barometer", 4);
        SENSORS.put("spo2_3pd", 6);
        SENSORS.put("ppg_2pd", 8);
        SENSORS.put("ppg_3pd", 10);
        SENSORS.put("spo2_2pd", 11);
        SENSORS.put("ppg_8pd_2led", 23);
        SENSORS.put("ppg_5pd_2led", 29);
    }

    private ZeppOsGrspCodec() {
    }

    public static byte[] buildGetDescription() {
        // Empirically, 0x01 is the command that returns the sensor description.
        // 0x00 alone did not answer on the tested firmware.
        return buildSetSensor(0xffffffff, 0);
    }

    /**
     * Inferred layout: {@code u8 cmd, u32 sensor_mask (LE), u8 odr}.
     */
    public static byte[] buildSetSensor(final int sensorMask, final int odr) {
        return new byte[]{
                CMD_SET_SENSOR,
                (byte) (sensorMask & 0xff),
                (byte) ((sensorMask >> 8) & 0xff),
                (byte) ((sensorMask >> 16) & 0xff),
                (byte) ((sensorMask >> 24) & 0xff),
                (byte) (odr & 0xff),
        };
    }

    public static byte[] buildSensorCmd(final int sensorCmd) {
        return new byte[]{CMD_SENSOR_CMD, (byte) (sensorCmd & 0xff)};
    }

    public static byte[] buildStart() {
        return new byte[]{CMD_START};
    }

    public static byte[] buildStop() {
        return new byte[]{CMD_STOP};
    }

    public static int parseSensorMask(final String value) {
        int mask = 0;
        for (String part : value.split(",")) {
            part = part.trim().toLowerCase(Locale.ROOT);
            if (part.isEmpty()) {
                continue;
            }
            Integer sensorId = SENSORS.get(part);
            if (sensorId == null) {
                try {
                    sensorId = Integer.decode(part);
                } catch (final NumberFormatException e) {
                    throw new IllegalArgumentException("unknown sensor: " + part);
                }
            }
            if (sensorId < 0 || sensorId > 31) {
                throw new IllegalArgumentException("sensor id out of range: " + sensorId);
            }
            mask |= 1 << sensorId;
        }
        return mask;
    }

    public static String sensorMaskToString(final int mask) {
        final StringBuilder sb = new StringBuilder();
        for (final Map.Entry<String, Integer> entry : SENSORS.entrySet()) {
            if ((mask & (1 << entry.getValue())) != 0) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(entry.getKey());
            }
        }
        if (sb.length() == 0) {
            sb.append("0x").append(Integer.toHexString(mask));
        }
        return sb.toString();
    }

    /**
     * Best-effort summary of a GRSP payload. The raw hex is always logged by the caller;
     * this only adds a few hints so that a capture is easier to read.
     */
    public static String describe(final byte[] payload) {
        if (payload == null || payload.length == 0) {
            return "(empty)";
        }

        final int cmd = payload[0] & 0xff;
        final StringBuilder sb = new StringBuilder();
        sb.append("cmd=0x").append(String.format(Locale.ROOT, "%02x", cmd));
        sb.append(" len=").append(payload.length);

        switch (cmd) {
            case CMD_GET_DESCRIPTION:
                sb.append(" (description?)");
                break;
            case CMD_SET_SENSOR:
            case CMD_SENSOR_CMD:
            case CMD_START:
            case CMD_STOP:
            case CMD_HEARTBEAT:
                sb.append(" (ack/status?)");
                if (payload.length > 1) {
                    sb.append(" status=0x").append(String.format(Locale.ROOT, "%02x", payload[1] & 0xff));
                }
                break;
            default:
                // Data packets: the exact layout must be confirmed from cmd 0x00.
                if (payload.length > 1) {
                    sb.append(" maybeSensorType=").append(payload[1] & 0xff);
                }
                if (payload.length > 2) {
                    sb.append(" maybeSampleSize=").append(payload[2] & 0xff);
                }
                break;
        }

        sb.append(" | ").append(hex(payload));
        return sb.toString();
    }

    public static String hex(final byte[] data) {
        final StringBuilder sb = new StringBuilder();
        for (final byte b : data) {
            sb.append(String.format(Locale.ROOT, "%02x ", b));
        }
        return sb.toString().trim();
    }
}
