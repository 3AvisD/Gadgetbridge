/*  Copyright (C) 2023-2024 José Rebelo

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

import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.externalevents.IntentApiReceiver;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDeviceApp;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.AbstractZeppOsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsSupport;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsTransactionBuilder;
import nodomain.freeyourgadget.gadgetbridge.util.StringUtils;

public class ZeppOsAppsService extends AbstractZeppOsService {
    private static final Logger LOG = LoggerFactory.getLogger(ZeppOsAppsService.class);

    private static final short ENDPOINT = 0x00a0;

    private static final byte CMD_JS = 0x01;
    private static final byte CMD_APPS = 0x02;
    private static final byte CMD_SCREENSHOT = 0x03;

    private static final byte CMD_INCOMING = 0x00;
    private static final byte CMD_OUTGOING = 0x01;

    private static final byte CMD_APPS_LIST = 0x01;
    private static final byte CMD_APPS_DELETE = 0x03;
    private static final byte CMD_APPS_DELETING = 0x04;
    private static final byte CMD_APPS_API_LEVEL = 0x05;
    private static final byte CMD_SCREENSHOT_REQUEST = 0x01;

    private final List<GBDeviceApp> apps = new ArrayList<>();
    private final ConcurrentHashMap<Integer, Integer> watchPorts = new ConcurrentHashMap<>();

    public ZeppOsAppsService(final ZeppOsSupport support) {
        super(support, false);
    }

    @Override
    public short getEndpoint() {
        return ENDPOINT;
    }

    @Override
    public void handlePayload(final byte[] payload) {
        if (payload == null || payload.length == 0) {
            LOG.warn("Empty apps payload");
            return;
        }
        switch (payload[0]) {
            case CMD_JS:
                handleJsPayload(payload);
                return;
            case CMD_APPS:
                handleAppsPayload(payload);
                return;
            case CMD_SCREENSHOT:
                handleScreenshotPayload(payload);
                return;
            default:
                LOG.warn("Unexpected apps byte {}", String.format("0x%02x", payload[0]));
        }
    }

    @Override
    public void initialize(final ZeppOsTransactionBuilder builder) {
        requestApps(builder);
    }

    @Override
    public void dispose() {
        watchPorts.clear();
    }

    public List<GBDeviceApp> getApps() {
        return apps;
    }

    private void handleJsPayload(final byte[] payload) {
        final ZeppOsJsMessage.Frame frame = ZeppOsJsMessage.parse(payload);
        if (frame == null) {
            LOG.warn("Malformed js payload, {} bytes", payload == null ? 0 : payload.length);
            return;
        }
        if (!messagesAllowed()) {
            LOG.info("Watch app messages not allowed, ignoring js type {}", frame.type);
            return;
        }
        switch (frame.type) {
            case ZeppOsJsMessage.TYPE_OPEN:
                watchPorts.put(frame.appId, frame.port1);
                final byte[] ack = ZeppOsJsMessage.encodeOpenAck(frame);
                if (ack != null) {
                    write("js app open", ack);
                }
                return;
            case ZeppOsJsMessage.TYPE_CLOSE:
                watchPorts.remove(frame.appId);
                return;
            case ZeppOsJsMessage.TYPE_MESSAGE:
                if (!handleSideServiceRequest(frame)) {
                    LOG.info("Ignoring non-side-service js message from app {}", frame.appId);
                }
                return;
            default:
                LOG.info("Ignoring js type {}", frame.type);
        }
    }

    /**
     * Handle the inner ZML request/response envelope used by the Side Service.
     *
     * @return true if the frame was a valid JSON-RPC request and was handled,
     * false if it is not a side-service request.
     */
    private boolean handleSideServiceRequest(final ZeppOsJsMessage.Frame frame) {
        final ZeppOsJsMessage.Data data = ZeppOsJsMessage.parseData(frame.body);
        if (data == null
                || data.payloadType != ZeppOsJsMessage.PAYLOAD_TYPE_REQUEST
                || data.contentType != ZeppOsJsMessage.CONTENT_TYPE_JSON
                || data.totalLength != data.payloadLength) {
            return false;
        }

        final JSONObject request;
        try {
            request = new JSONObject(new String(data.payload, StandardCharsets.UTF_8));
        } catch (final JSONException e) {
            LOG.warn("Invalid side-service JSON from app {}: {}", frame.appId, e.getMessage());
            return false;
        }

        if (!"hmrpcv1".equals(request.optString("jsonrpc"))) {
            return false;
        }

        final String method = request.optString("method", "");
        final JSONObject params = request.optJSONObject("params");
        JSONObject response;
        try {
            final JSONObject result = dispatchSideService(method, params, frame.appId);
            response = new JSONObject()
                    .put("jsonrpc", "hmrpcv1")
                    .put("result", result);
        } catch (final SideServiceException e) {
            try {
                response = new JSONObject()
                        .put("jsonrpc", "hmrpcv1")
                        .put("error", new JSONObject()
                                .put("code", e.code)
                                .put("message", e.getMessage()));
            } catch (final JSONException impossible) {
                return true;
            }
        } catch (final JSONException e) {
            LOG.warn("Failed to build side-service response for {}: {}", method, e.getMessage());
            return true;
        }

        sendSideServiceResponse(frame, data, response);
        return true;
    }

    private JSONObject dispatchSideService(final String method, final JSONObject params,
                                           final int appId) throws SideServiceException, JSONException {
        final JSONObject safeParams = params == null ? new JSONObject() : params;
        final long started = System.currentTimeMillis();

        switch (method) {
            case "ping": {
                return new JSONObject()
                        .put("ok", true)
                        .put("echo", safeParams.optString("text", "hello-from-watch"))
                        .put("appId", appId)
                        .put("ts", started)
                        .put("ms", 0);
            }
            case "echo": {
                final String text = safeParams.optString("text", "");
                return new JSONObject()
                        .put("ok", true)
                        .put("text", text)
                        .put("bytes", text.getBytes(StandardCharsets.UTF_8).length);
            }
            case "settings.write": {
                final String key = safeParams.optString("key", "");
                if (key.isEmpty()) {
                    throw new SideServiceException("INVALID_PARAMS", "key is required");
                }
                final String value = safeParams.optString("value", "");
                final SharedPreferences prefs = sideServicePrefs();
                final int counter = prefs.getInt("test.counter", 0) + 1;
                prefs.edit()
                        .putString(key, value)
                        .putInt("test.counter", counter)
                        .apply();
                return new JSONObject()
                        .put("ok", true)
                        .put("key", key)
                        .put("value", value)
                        .put("counter", counter);
            }
            case "settings.read": {
                final SharedPreferences prefs = sideServicePrefs();
                final String key = safeParams.optString("key", "");
                if (!key.isEmpty()) {
                    return new JSONObject()
                            .put("ok", true)
                            .put("key", key)
                            .put("value", prefs.getString(key, null));
                }
                final JSONObject all = new JSONObject();
                for (final Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                    all.put(entry.getKey(), entry.getValue());
                }
                return new JSONObject().put("ok", true).put("all", all);
            }
            default:
                throw new SideServiceException("UNSUPPORTED_METHOD",
                        "Method not implemented by Gadgetbridge: " + method);
        }
    }

    private void sendSideServiceResponse(final ZeppOsJsMessage.Frame frame,
                                         final ZeppOsJsMessage.Data request,
                                         final JSONObject response) {
        final byte[] json = response.toString().getBytes(StandardCharsets.UTF_8);
        final byte[] inner = ZeppOsJsMessage.encodeData(
                request.traceId,
                request.spanId,
                0,
                ZeppOsJsMessage.PAYLOAD_TYPE_RESPONSE,
                1,
                ZeppOsJsMessage.CONTENT_TYPE_JSON,
                ZeppOsJsMessage.CONTENT_TYPE_JSON,
                json
        );
        final int watchPort = watchPorts.getOrDefault(frame.appId, frame.port1);
        final byte[] outer = ZeppOsJsMessage.encodeMessage(frame.appId, watchPort, inner);
        if (outer == null) {
            LOG.warn("Failed to encode side-service response for app {}", frame.appId);
            return;
        }
        LOG.info("Side-service response app={} method={} bytes={}",
                frame.appId, response.optJSONObject("error") == null ? "ok" : "error", json.length);
        write("js app response", outer);
    }

    private SharedPreferences sideServicePrefs() {
        return getContext().getSharedPreferences("zepp_side_service", android.content.Context.MODE_PRIVATE);
    }

    private static final class SideServiceException extends Exception {
        final String code;

        SideServiceException(final String code, final String message) {
            super(message);
            this.code = code;
        }
    }

    private boolean messagesAllowed() {
        final GBDevice device = getSupport().getDevice();
        if (device == null) {
            return false;
        }
        return GBApplication.getDeviceSpecificSharedPrefs(device.getAddress())
                .getBoolean(IntentApiReceiver.THIRD_PARTY_APPS_WATCH_APP_MESSAGES, false);
    }

    private void handleAppsPayload(final byte[] payload) {
        if (payload[1] != CMD_INCOMING) {
            LOG.warn("Unexpected non-incoming apps payload ({})", String.format("0x%02x", payload[1]));
            return;
        }

        switch (payload[2]) {
            case CMD_APPS_LIST:
                parseAppList(payload);
                return;
            case CMD_APPS_DELETE:
                LOG.info("Got app delete");
                return;
            case CMD_APPS_DELETING:
                LOG.info("Got app deleting");
                return;
            case CMD_APPS_API_LEVEL:
                final int apiLevel = payload[17] & 0xff;
                LOG.info("Got API level: {}", apiLevel); // 200 = 2.0
                return;
            default:
                LOG.warn("Unexpected apps payload byte {}", payload[2]);
        }
    }

    /** @noinspection SwitchStatementWithTooFewBranches*/
    private void handleScreenshotPayload(final byte[] payload) {
        if (payload[1] != CMD_INCOMING) {
            LOG.warn("Unexpected non-incoming screenshot payload ({})", String.format("0x%02x", payload[1]));
            return;
        }

        switch (payload[2]) {
            case CMD_SCREENSHOT_REQUEST:
                LOG.info("Got screenshot request ack, status={}", payload[16]);  // 0 for success
                return;
            default:
                LOG.warn("Unexpected screenshot payload byte {}", payload[2]);
        }
    }

    private void parseAppList(final byte[] payload) {
        apps.clear();

        final String appListString = StringUtils.untilNullTerminator(payload, 16);
        if (appListString == null) {
            LOG.warn("Failed to get app list string from payload");
            return;
        }

        final String[] appListSplit = appListString.split(";");
        for (final String appString : appListSplit) {
            if (StringUtils.isEmpty(appString)) {
                continue;
            }

            final String[] appSplit = appString.split("-", 2);
            if (appSplit.length != 2) {
                LOG.warn("Failed to parse {}", appString);
                continue;
            }

            final int appId = Integer.parseInt(appSplit[0], 16);
            final String appVersion = appSplit[1];

            LOG.debug("Got app: '{}'", appString);

            apps.add(new GBDeviceApp(
                    UUID.fromString(String.format("%08x-0000-0000-0000-000000000000", appId)),
                    "",
                    "",
                    appVersion,
                    GBDeviceApp.Type.UNKNOWN // it might be an app or watchface
            ));
        }

        // TODO broadcast something to update app manager
    }

    public void requestApps(final ZeppOsTransactionBuilder builder) {
        LOG.info("Request apps");

        final ByteBuffer buf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);

        buf.put(CMD_APPS);
        buf.put(CMD_OUTGOING);
        buf.put(CMD_APPS_LIST);
        buf.put((byte) 0x00);

        write(builder, buf.array());
    }

    public void requestApilevel() {
        LOG.info("Request api level");

        final ByteBuffer buf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);

        buf.put(CMD_APPS);
        buf.put(CMD_OUTGOING);
        buf.put(CMD_APPS_API_LEVEL);

        write("request api level", buf.array());
    }

    public void deleteApp(final UUID uuid) {
        deleteApp(Integer.parseInt(uuid.toString().split("-")[0], 16));
    }

    public void deleteApp(final int appId) {
        LOG.info("Delete app {}", String.format("0x%08x", appId));

        if (!getCoordinator().experimentalSettingEnabled(getSupport().getDevice(), "zepp_os_experimental_app_management")) {
            LOG.warn("Experimental app management not enabled");
            return;
        }

        final ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);

        buf.put(CMD_APPS);
        buf.put(CMD_OUTGOING);
        buf.put(CMD_APPS_DELETE);
        buf.put((byte) 0x00);
        buf.putInt(0x00);
        buf.putInt(0x00);
        buf.putInt(0x00);
        buf.putInt(appId);

        write("delete app", buf.array());
    }

    public void requestScreenshot() {
        LOG.info("Requesting screenshot");

        final ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);

        buf.put(CMD_SCREENSHOT);
        buf.put(CMD_OUTGOING);
        buf.put(CMD_SCREENSHOT_REQUEST);
        buf.put((byte) 0x00);

        write("request screenshot", buf.array());
    }
}
