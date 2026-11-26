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
import android.net.Uri;

import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.externalevents.IntentApiReceiver;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDeviceApp;
import nodomain.freeyourgadget.gadgetbridge.internet.InternetFirewall;
import nodomain.freeyourgadget.gadgetbridge.internet.InternetRequestType;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.AbstractZeppOsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsSupport;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsTransactionBuilder;
import nodomain.freeyourgadget.gadgetbridge.util.StringUtils;
import nodomain.freeyourgadget.gadgetbridge.util.internethelper.InternetHelperHttpClient;
import nodomain.freeyourgadget.gadgetbridge.util.internethelper.InternetHelperHttpResponse;
import nodomain.freeyourgadget.internethelper.aidl.http.HttpRequest;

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

    private static final String DEFAULT_FETCH_URL = "https://httpbin.org/get";
    private static final String DEFAULT_FETCH_POST_URL = "https://httpbin.org/post";
    private static final String DEFAULT_DOWNLOAD_URL = "https://httpbin.org/image/png";
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int BODY_PREVIEW_CHARS = 120;
    private static final long DEFAULT_TIMEOUT_MS = 15_000L;
    private static final long MAX_TIMEOUT_MS = 60_000L;

    private final List<GBDeviceApp> apps = new ArrayList<>();
    private final ConcurrentHashMap<Integer, Integer> watchPorts = new ConcurrentHashMap<>();
    private final ExecutorService sideServiceExecutor = Executors.newSingleThreadExecutor(r -> {
        final Thread thread = new Thread(r, "ZeppOsSideService");
        thread.setDaemon(true);
        return thread;
    });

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
        sideServiceExecutor.shutdownNow();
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

        try {
            sideServiceExecutor.execute(() -> {
                final JSONObject response = buildSideServiceResponse(method, params, frame.appId);
                sendSideServiceResponse(frame, data, response);
            });
        } catch (final RejectedExecutionException e) {
            LOG.warn("Side-service executor is shut down, dropping {} from app {}", method, frame.appId);
        }
        return true;
    }

    private JSONObject buildSideServiceResponse(final String method, final JSONObject params,
                                                final int appId) {
        try {
            final JSONObject result = dispatchSideService(method, params, appId);
            return new JSONObject()
                    .put("jsonrpc", "hmrpcv1")
                    .put("result", result);
        } catch (final SideServiceException e) {
            return errorResponse(e.code, e.getMessage());
        } catch (final JSONException e) {
            LOG.warn("Failed to build side-service response for {}: {}", method, e.getMessage());
            return errorResponse("INTERNAL", "Failed to build response");
        } catch (final Exception e) {
            LOG.error("Unexpected side-service error for {}", method, e);
            return errorResponse("INTERNAL", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private JSONObject errorResponse(final String code, final String message) {
        try {
            return new JSONObject()
                    .put("jsonrpc", "hmrpcv1")
                    .put("error", new JSONObject()
                            .put("code", code)
                            .put("message", message));
        } catch (final JSONException e) {
            return new JSONObject();
        }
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
                return settingsWrite(safeParams, appId);
            }
            case "settings.read": {
                return settingsRead(safeParams, appId);
            }
            case "fetch": {
                return fetch(safeParams, appId, started);
            }
            case "download": {
                return download(safeParams, appId, started);
            }
            case "file.out":
            case "file.in.status": {
                return new JSONObject()
                        .put("ok", false)
                        .put("code", "NOT_SUPPORTED")
                        .put("message", "TransferFile is not implemented yet");
            }
            case "image.convert":
            case "image.pipeline": {
                return new JSONObject()
                        .put("ok", false)
                        .put("code", "NOT_SUPPORTED")
                        .put("message", "Image conversion is not available in Gadgetbridge");
            }
            default:
                throw new SideServiceException("UNSUPPORTED_METHOD",
                        "Method not implemented by Gadgetbridge: " + method);
        }
    }

    private JSONObject settingsWrite(final JSONObject params, final int appId)
            throws SideServiceException, JSONException {
        final String key = params.optString("key", "");
        if (key.isEmpty()) {
            throw new SideServiceException("INVALID_PARAMS", "key is required");
        }

        final SharedPreferences prefs = sideServicePrefs(appId);
        final Object value = params.opt("value");
        final SharedPreferences.Editor editor = prefs.edit();
        if (value == null || value == JSONObject.NULL) {
            editor.remove(key);
        } else {
            editor.putString(key, value instanceof String ? (String) value : String.valueOf(value));
        }

        final int counter = prefs.getInt("test.counter", 0) + 1;
        editor.putInt("test.counter", counter).apply();

        return new JSONObject()
                .put("ok", true)
                .put("key", key)
                .put("value", value == null ? JSONObject.NULL : value)
                .put("counter", counter);
    }

    private JSONObject settingsRead(final JSONObject params, final int appId) throws JSONException {
        final SharedPreferences prefs = sideServicePrefs(appId);
        final String key = params.optString("key", "");
        if (!key.isEmpty()) {
            final String value = prefs.getString(key, null);
            return new JSONObject()
                    .put("ok", true)
                    .put("key", key)
                    .put("value", value == null ? JSONObject.NULL : value);
        }

        final JSONObject all = new JSONObject();
        for (final Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            all.put(entry.getKey(), entry.getValue());
        }
        return new JSONObject().put("ok", true).put("all", all);
    }

    private JSONObject fetch(final JSONObject params, final int appId, final long started)
            throws SideServiceException, JSONException {
        final String method = params.optString("method", "GET").toUpperCase(Locale.US);
        final String defaultUrl = "POST".equals(method) ? DEFAULT_FETCH_POST_URL : DEFAULT_FETCH_URL;
        final String url = params.optString("url", setting(appId, "test.url", defaultUrl));
        final int timeoutMs = clampTimeout(params.optInt("timeout", (int) DEFAULT_TIMEOUT_MS));

        checkUrlAllowed(url);

        final Map<String, String> headers = jsonToMap(params.optJSONObject("headers"));
        final byte[] body = requestBody(params, method);

        try (InternetHelperHttpResponse response = InternetHelperHttpClient.request(
                url,
                HttpRequest.Method.valueOf(method),
                headers,
                body,
                false,
                null,
                timeoutMs
        )) {
            final byte[] bytes = readLimited(response.getBody(), MAX_RESPONSE_BYTES);
            final String text = new String(bytes, StandardCharsets.UTF_8);
            return new JSONObject()
                    .put("ok", true)
                    .put("status", response.getStatus())
                    .put("statusText", "")
                    .put("headers", new JSONObject(response.getHeaders()))
                    .put("bodyLength", bytes.length)
                    .put("bodyPreview", text.substring(0, Math.min(BODY_PREVIEW_CHARS, text.length())))
                    .put("ms", System.currentTimeMillis() - started);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SideServiceException("INTERRUPTED", "Request was interrupted");
        } catch (final IOException e) {
            throw new SideServiceException("NETWORK_ERROR", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private JSONObject download(final JSONObject params, final int appId, final long started)
            throws SideServiceException, JSONException {
        final String url = params.optString("url",
                setting(appId, "test.imageUrl", DEFAULT_DOWNLOAD_URL));
        final String requestedPath = params.optString("filePath", "data://download/test.png");
        final int timeoutMs = clampTimeout(params.optInt("timeout", 40_000));

        checkUrlAllowed(url);

        final String name = sanitizeFileName(requestedPath);
        final File directory = new File(getContext().getCacheDir(), "zepp_side/" + appId);
        final File target = new File(directory, name);

        try (InternetHelperHttpResponse response = InternetHelperHttpClient.request(
                url,
                HttpRequest.Method.GET,
                new HashMap<>(),
                null,
                false,
                null,
                timeoutMs
        )) {
            if (response.getStatus() < 200 || response.getStatus() >= 300) {
                throw new SideServiceException("HTTP_" + response.getStatus(),
                        "Download failed with HTTP " + response.getStatus());
            }

            if (!directory.exists() && !directory.mkdirs()) {
                throw new SideServiceException("IO_ERROR", "Failed to create " + directory);
            }

            final MessageDigest digest = sha256();
            long size = 0;
            try (InputStream input = response.getBody();
                 FileOutputStream output = new FileOutputStream(target)) {
                final byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    output.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    size += read;
                }
            }

            return new JSONObject()
                    .put("ok", true)
                    .put("statusCode", response.getStatus())
                    .put("filePath", requestedPath)
                    .put("localPath", target.getAbsolutePath())
                    .put("size", size)
                    .put("sha256", toHex(digest.digest()))
                    .put("ms", System.currentTimeMillis() - started);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SideServiceException("INTERRUPTED", "Download was interrupted");
        } catch (final IOException e) {
            throw new SideServiceException("NETWORK_ERROR", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private void checkUrlAllowed(final String url) throws SideServiceException {
        final GBDevice device = getSupport().getDevice();
        if (device == null) {
            throw new SideServiceException("NO_DEVICE", "No device");
        }

        final Uri uri;
        try {
            uri = Uri.parse(url);
        } catch (final Exception e) {
            throw new SideServiceException("INVALID_PARAMS", "Invalid URL: " + url);
        }

        if (uri.getScheme() == null || uri.getHost() == null
                || (!"http".equalsIgnoreCase(uri.getScheme())
                && !"https".equalsIgnoreCase(uri.getScheme()))) {
            throw new SideServiceException("INVALID_PARAMS", "Only http(s) URLs are allowed");
        }

        if (!GBApplication.hasInternetAccess()) {
            throw new SideServiceException("NO_INTERNET_HELPER",
                    "Internet Helper is not installed or Gadgetbridge has no permission");
        }

        if (!new InternetFirewall(InternetRequestType.WATCH_APP, device).isAllowed(uri)) {
            throw new SideServiceException("FIREWALL_BLOCKED", "Internet access blocked for " + uri.getHost());
        }
    }

    private byte[] requestBody(final JSONObject params, final String method) throws JSONException {
        if (params.has("body") && !params.isNull("body")) {
            final Object body = params.get("body");
            final String text = body instanceof String ? (String) body : body.toString();
            return text.getBytes(StandardCharsets.UTF_8);
        }

        if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
            return new byte[0];
        }
        return null;
    }

    private Map<String, String> jsonToMap(final JSONObject json) throws JSONException {
        final Map<String, String> headers = new HashMap<>();
        if (json == null) {
            return headers;
        }
        final Iterator<String> keys = json.keys();
        while (keys.hasNext()) {
            final String key = keys.next();
            headers.put(key, json.optString(key, ""));
        }
        return headers;
    }

    private byte[] readLimited(final InputStream input, final int maxBytes)
            throws IOException, SideServiceException {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            total += read;
            if (total > maxBytes) {
                throw new SideServiceException("RESPONSE_TOO_LARGE",
                        "Response is larger than " + maxBytes + " bytes");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private int clampTimeout(final int timeoutMs) {
        return (int) Math.max(1_000L, Math.min(MAX_TIMEOUT_MS, timeoutMs));
    }

    private String setting(final int appId, final String key, final String fallback) {
        return sideServicePrefs(appId).getString(key, fallback);
    }

    private SharedPreferences sideServicePrefs(final int appId) {
        final GBDevice device = getSupport().getDevice();
        final String address = device == null ? "unknown" : device.getAddress().replace(':', '_');
        final String name = "zepp_side_service_" + address + "_" + String.format(Locale.US, "%08x", appId);
        return getContext().getSharedPreferences(name, android.content.Context.MODE_PRIVATE);
    }

    private static String sanitizeFileName(final String path) {
        String name = path;
        final int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return name.isEmpty() || ".".equals(name) || "..".equals(name) ? "download.bin" : name;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toHex(final byte[] bytes) {
        final StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (final byte b : bytes) {
            builder.append(String.format(Locale.US, "%02x", b));
        }
        return builder.toString();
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
