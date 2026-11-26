/*  Copyright (C) 2025 José Rebelo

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
package nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services;

import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.model.WeatherSpec;
import nodomain.freeyourgadget.gadgetbridge.model.weather.Weather;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.AbstractZeppOsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsSupport;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.http.ZeppOsWeatherHandlerV5;

public class ZeppOsWeatherService extends AbstractZeppOsService {
    private static final Logger LOG = LoggerFactory.getLogger(ZeppOsWeatherService.class);

    private static final short ENDPOINT = 0x000e;

    private static final byte CMD_LIST_LOCATIONS = 0x05;
    private static final byte CMD_LOCATION_LIST = 0x06;
    private static final byte CMD_SET_CURRENT_LOCATION = 0x07;
    private static final byte CMD_LOCATION_ACK = 0x08;
    private static final byte CMD_SET_DEFAULT_LOCATION = 0x09;
    private static final byte CMD_DEFAULT_LOCATION_ACK = 0x0a;
    private static final byte CMD_GET_SETTINGS = 0x0b;
    private static final byte CMD_SETTINGS = 0x0c;

    public static final String PREF_LOCATIONS = "pref_zepp_os_weather_locations";
    public static final String PREF_CURRENT_NAME = "pref_zepp_os_weather_current_name";
    public static final String PREF_DEFAULT_NAME = "pref_zepp_os_weather_default_name";
    public static final String PREF_DEFAULT_KEY = "pref_zepp_os_weather_default_key";

    public ZeppOsWeatherService(final ZeppOsSupport support) {
        super(support, false);
    }

    @Override
    public short getEndpoint() {
        return ENDPOINT;
    }

    @Override
    public void handlePayload(final byte[] payload) {
        LOG.info("Weather payload: {}", toHex(payload));
        //noinspection SwitchStatementWithTooFewBranches
        switch (payload[0]) {
            case CMD_LOCATION_LIST:
                handleLocationList(payload);
                return;
            case CMD_LOCATION_ACK:
                LOG.info("Weather location ACK, status = {}", payload.length > 1 ? payload[1] : -1);
                requestLocations();
                requestSettings();
                return;
            case CMD_SETTINGS:
                handleSettings(payload);
                return;
            case CMD_DEFAULT_LOCATION_ACK:
                LOG.info("Weather default location ACK, status = {}", payload[1]);
                requestSettings();
                return;
            default:
                LOG.warn("Unexpected weather byte {}", String.format("0x%02x", payload[0]));
        }
    }

    private void handleLocationList(final byte[] payload) {
        if (payload.length < 3) {
            LOG.warn("Weather location list too short: {}", toHex(payload));
            return;
        }
        final int count = payload[2] & 0xff;
        final JSONArray locations = new JSONArray();
        int offset = 3;
        for (int i = 0; i < count; i++) {
            final String key = readCString(payload, offset);
            if (key == null) {
                break;
            }
            offset += key.getBytes(StandardCharsets.UTF_8).length + 1;
            final String name = readCString(payload, offset);
            if (name == null) {
                break;
            }
            offset += name.getBytes(StandardCharsets.UTF_8).length + 1;
            try {
                locations.put(new JSONObject().put("key", key).put("name", name));
            } catch (final Exception e) {
                LOG.warn("Failed to build weather location", e);
            }
        }
        LOG.info("Weather location list: {} entries", locations.length());
        prefs().edit().putString(PREF_LOCATIONS, locations.toString()).apply();
    }

    private void handleSettings(final byte[] payload) {
        if (payload.length < 7) {
            LOG.warn("Weather settings response too short: {}", toHex(payload));
            return;
        }
        int offset = 6;
        final String currentName = readCString(payload, offset);
        if (currentName == null) {
            return;
        }
        offset += currentName.getBytes(StandardCharsets.UTF_8).length + 1;
        final String second = readCString(payload, offset);
        if (second != null) {
            offset += second.getBytes(StandardCharsets.UTF_8).length + 1;
        }
        final String defaultKey = readCString(payload, offset);
        if (defaultKey != null) {
            offset += defaultKey.getBytes(StandardCharsets.UTF_8).length + 1;
        }
        final String defaultName = readCString(payload, offset);
        final android.content.SharedPreferences.Editor editor = prefs().edit()
                .putString(PREF_CURRENT_NAME, currentName)
                .putString(PREF_DEFAULT_NAME, defaultName != null ? defaultName : currentName);
        if (defaultKey != null && defaultKey.contains(",")) {
            editor.putString(PREF_DEFAULT_KEY, defaultKey);
        }
        editor.apply();
    }

    private android.content.SharedPreferences prefs() {
        return GBApplication.getDeviceSpecificSharedPrefs(getSupport().getDevice().getAddress());
    }

    private static String readCString(final byte[] data, final int offset) {
        for (int i = offset; i < data.length; i++) {
            if (data[i] == 0) {
                return new String(data, offset, i - offset, StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    public void requestLocations() {
        LOG.info("Requesting weather location list");
        write("weather list locations", new byte[]{CMD_LIST_LOCATIONS});
    }

    public void requestSettings() {
        LOG.info("Requesting weather settings");
        write("weather get settings", new byte[]{CMD_GET_SETTINGS});
    }

    public void sendRaw(final byte[] payload) {
        LOG.info("Weather raw payload: {}", toHex(payload));
        write("weather raw", payload);
    }

    public void setLocation(final String key, final String name, final boolean current, final boolean delete) {
        LOG.info("Weather set location: key={} name={} current={} delete={}", key, name, current, delete);
        final byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        final byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(CMD_SET_CURRENT_LOCATION);
        baos.write(keyBytes, 0, keyBytes.length);
        baos.write(0x00);
        baos.write(nameBytes, 0, nameBytes.length);
        baos.write(0x00);
        baos.write(delete ? 0x00 : 0x01);
        write(current ? "weather set current location" : "weather update location", baos.toByteArray());
    }

    public void setDefaultLocation(final String key, final String name) {
        LOG.info("Weather set default location: key={} name={}", key, name);
        final byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        final byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(CMD_SET_DEFAULT_LOCATION);
        baos.write(0x04);
        baos.write(0x00);
        baos.write(0x00);
        baos.write(0x00);
        baos.write(keyBytes, 0, keyBytes.length);
        baos.write(0x00);
        baos.write(nameBytes, 0, nameBytes.length);
        baos.write(0x00);
        write("weather set default location", baos.toByteArray());
    }

    private static String toHex(final byte[] data) {
        final StringBuilder sb = new StringBuilder(data.length * 3);
        for (final byte b : data) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    private void deleteLocationsAt(final double lat, final double lon) {
        try {
            final JSONArray locations = new JSONArray(prefs().getString(PREF_LOCATIONS, "[]"));
            for (int i = 0; i < locations.length(); i++) {
                final JSONObject location = locations.getJSONObject(i);
                final String key = location.optString("key");
                final String[] parts = key.split(",");
                if (parts.length < 2) {
                    continue;
                }
                if (Math.abs(Double.parseDouble(parts[0]) - lat) < 0.001
                        && Math.abs(Double.parseDouble(parts[1]) - lon) < 0.001) {
                    final String name = location.optString("name");
                    final ByteArrayOutputStream delete = new ByteArrayOutputStream();
                    delete.write(CMD_SET_CURRENT_LOCATION);
                    delete.write(key.getBytes(StandardCharsets.UTF_8), 0, key.getBytes(StandardCharsets.UTF_8).length);
                    delete.write(0x00);
                    delete.write(name.getBytes(StandardCharsets.UTF_8), 0, name.getBytes(StandardCharsets.UTF_8).length);
                    delete.write(0x00);
                    delete.write(0x00);
                    write("weather delete old location", delete.toByteArray());
                    LOG.info("Deleting old weather location {} ({}) before refresh", name, key);
                }
            }
        } catch (final Exception e) {
            LOG.warn("Failed to delete old weather locations", e);
        }
    }


    public void refreshAllWeather() {
        try {
            final JSONArray locations = new JSONArray(prefs().getString(PREF_LOCATIONS, "[]"));
            final String defaultName = prefs().getString(PREF_DEFAULT_NAME, null);
            final java.util.List<JSONObject> ordered = new java.util.ArrayList<>();
            JSONObject defaultLocation = null;
            for (int i = 0; i < locations.length(); i++) {
                final JSONObject location = locations.getJSONObject(i);
                if (defaultName != null && defaultName.equals(location.optString("name"))) {
                    defaultLocation = location;
                } else {
                    ordered.add(location);
                }
            }
            if (defaultLocation != null) {
                // Apply the original default last, so refreshing does not change it.
                ordered.add(defaultLocation);
            }
            final long now = System.currentTimeMillis() / 1000L;
            for (int i = 0; i < ordered.size(); i++) {
                final JSONObject location = ordered.get(i);
                final String key = location.optString("key");
                final String name = location.optString("name");
                final String[] parts = key.split(",");
                if (parts.length < 2) {
                    continue;
                }
                final double lat = Double.parseDouble(parts[0]);
                final double lon = Double.parseDouble(parts[1]);
                deleteLocationsAt(lat, lon);
                final String newKey = String.format(Locale.ROOT,
                        "%.4f,%.4f,xiaomi_accu:%d", lat, lon, now + i);
                sendAddLocation(newKey, name);
                sendDefaultLocation(newKey, name);
                LOG.info("Refreshing weather location {} ({})", name, newKey);
            }
            requestLocations();
        } catch (final Exception e) {
            LOG.error("Failed to refresh all weather locations", e);
        }
    }

    private void sendAddLocation(final String key, final String name) {
        final byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        final byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(CMD_SET_CURRENT_LOCATION);
        out.write(keyBytes, 0, keyBytes.length);
        out.write(0x00);
        out.write(nameBytes, 0, nameBytes.length);
        out.write(0x00);
        out.write(0x01);
        write("weather add location", out.toByteArray());
    }

    private void sendDefaultLocation(final String key, final String name) {
        final byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        final byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(CMD_SET_DEFAULT_LOCATION);
        out.write(0x04);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        out.write(keyBytes, 0, keyBytes.length);
        out.write(0x00);
        out.write(nameBytes, 0, nameBytes.length);
        out.write(0x00);
        write("weather set default location", out.toByteArray());
    }

    public void onSendWeather() {
        final WeatherSpec weatherSpec = Weather.getWeatherSpec();
        if (weatherSpec == null) {
            LOG.warn("No weather found in singleton");
            return;
        }

        // Weather is not sent directly to the bands, they send HTTP requests for each location.
        // When we have a weather update, set the default location to that location on the band.
        // TODO: Support for multiple weather locations

        float lat = weatherSpec.getLatitude();
        float lon = weatherSpec.getLongitude();
        if (lat == 0f && lon == 0f) {
            // Some weather providers don't populate WeatherSpec coords on broadcast.
            // Fall back to user-configured location pref so the watch gets a valid
            // default location and accepts subsequent v5 HTTP responses (issue #5653).
            lat = GBApplication.getPrefs().getFloat("location_latitude", 0f);
            lon = GBApplication.getPrefs().getFloat("location_longitude", 0f);
        }
        final long now = System.currentTimeMillis() / 1000L;
        final long age = now - weatherSpec.getTimestamp();
        final boolean stale = Math.abs(age) > 2 * 3600L;
        final String locationName = Objects.requireNonNullElse(weatherSpec.getLocation(), "Unknown");
        deleteLocationsAt(lat, lon);
        final String locationKey = String.format(Locale.ROOT, "%.4f,%.4f,xiaomi_accu:%d", lat, lon, now);
        LOG.info("Weather place locationKey: {}", locationKey);
        ZeppOsWeatherHandlerV5.setLocationKeyOverride(locationKey);

        // The watch discards weather whose reported time and forecast timestamps are old.
        // If the provider cache is stale, rebase it to now so the watch accepts the update.
        if (stale) {
            LOG.warn("Weather data is stale ({}s old), rebasing timestamps to now", age);
            ZeppOsWeatherHandlerV5.setTimestampOverride(now);
        } else {
            ZeppOsWeatherHandlerV5.setTimestampOverride(null);
        }
        LOG.info("Sending weather for {} ({})", locationName, locationKey);

        try {
            final byte[] keyBytes = locationKey.getBytes(StandardCharsets.UTF_8);
            final byte[] nameBytes = locationName.getBytes(StandardCharsets.UTF_8);

            // Zepp sends the current location first, then the default location. GB used to
            // send only the default command with type 0x02, which the watch acknowledged but
            // did not use to refresh the weather. Replicate the observed Zepp sequence.
            final ByteArrayOutputStream currentLocation = new ByteArrayOutputStream();
            currentLocation.write(CMD_SET_CURRENT_LOCATION);
            currentLocation.write(keyBytes);
            currentLocation.write((byte) 0x00);
            currentLocation.write(nameBytes);
            currentLocation.write((byte) 0x00);
            currentLocation.write((byte) 0x01);
            write("set current weather location", currentLocation.toByteArray());

            final ByteArrayOutputStream settings = new ByteArrayOutputStream();
            settings.write(CMD_SET_DEFAULT_LOCATION);
            settings.write((byte) 0x04);
            settings.write((byte) 0x00);
            settings.write((byte) 0x00);
            settings.write((byte) 0x00);
            settings.write(keyBytes);
            settings.write((byte) 0x00);
            settings.write(nameBytes);
            settings.write((byte) 0x00);
            write("set default weather location", settings.toByteArray());
        } catch (final Exception e) {
            LOG.error("Failed to set weather location", e);
        }
    }
}
