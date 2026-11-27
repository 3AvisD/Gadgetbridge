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
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import org.json.JSONArray;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.net.URLEncoder;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.externalevents.IntentApiReceiver;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDeviceApp;
import nodomain.freeyourgadget.gadgetbridge.internet.InternetFirewall;
import nodomain.freeyourgadget.gadgetbridge.internet.InternetRequestType;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.AbstractZeppOsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsBitmapFormat;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsSupport;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsTransactionBuilder;
import nodomain.freeyourgadget.gadgetbridge.util.BitmapUtil;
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
    private static final int MAX_IMAGE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_REQUEST_BYTES = 512 * 1024;
    private static final int MAX_PENDING_MESSAGES = 32;
    private static final int BODY_PREVIEW_CHARS = 512;
    private static final long DEFAULT_TIMEOUT_MS = 15_000L;
    private static final long MAX_TIMEOUT_MS = 60_000L;

    // GB Test Lab and Casa Panel expect the official app-side double-wrapped result
    // (spec §8.2): {"jsonrpc":"hmrpcv1","result":{"result":{...}}}
    private static final int GB_TEST_LAB_APP_ID = 3266002;
    private static final int CASA_PANEL_APP_ID = 1026001;
    private static final int PIC_ALBUM_APP_ID = 1110377;
    // Apps whose official app-side responds with res(null, {result: {...}}) — the
    // host must double-wrap: {"jsonrpc":"hmrpcv1","result":{"result":{...}}}
    private static final Set<Integer> WRAPPED_RESULT_APPS = new HashSet<>(Arrays.asList(
            GB_TEST_LAB_APP_ID, CASA_PANEL_APP_ID));

    private static final int CP_MAX_ENTITIES = 4;
    private static final long CP_TIMEOUT_MS = 12_000L;
    private static final String[][] CP_DEMO_SENSORS = {
            {"sensor.temperatura", "Temperatura", "22.4", "°C", "temperature"},
            {"sensor.humedad", "Humedad", "47", "%", "humidity"},
            {"sensor.energia", "Consumo", "312", "W", "power"},
            {"binary_sensor.puerta", "Puerta", "off", "", "door"},
    };

    // PicAlbum (appId 1110377): see the picAlbum* methods for its contract.
    // Max dimension (watch screen) when converting images for watch apps
    private static final int SIDE_IMAGE_MAX_DIMENSION = 480;

    private final java.util.concurrent.atomic.AtomicInteger sideServiceTraceId = new java.util.concurrent.atomic.AtomicInteger(1);

    // Last file received from each watch app (TransferFile inbox), for file.in.status
    private final ConcurrentHashMap<Integer, JSONObject> lastWatchAppFiles = new ConcurrentHashMap<>();

    // seqId convention per app: 0 for standard ZML 3.0 apps (first chunk 0), 1 for
    // apps built with older/custom ZML variants (e.g. PicAlbum), whose session
    // reassembly expects chunks 1..count. Detected from the app's own requests.
    private final ConcurrentHashMap<Integer, Integer> seqIdBaseByApp = new ConcurrentHashMap<>();

    private final List<GBDeviceApp> apps = new ArrayList<>();
    private final ZeppOsFileTransferService fileTransferService;
    private final ConcurrentHashMap<Integer, Integer> watchPorts = new ConcurrentHashMap<>();
    // Reassembly buffers for multi-chunk messages: appId -> (traceId, payloadType) -> assembler
    private final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ZeppOsChunkAssembler>> requestAssemblers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, List<CpLight>> cpDemoLights = new ConcurrentHashMap<>();
    private final ExecutorService sideServiceExecutor = Executors.newSingleThreadExecutor(r -> {
        final Thread thread = new Thread(r, "ZeppOsSideService");
        thread.setDaemon(true);
        return thread;
    });

    public ZeppOsAppsService(final ZeppOsSupport support, final ZeppOsFileTransferService fileTransferService) {
        super(support, false);
        this.fileTransferService = fileTransferService;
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
        requestAssemblers.clear();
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
                requestAssemblers.remove(frame.appId);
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
     * Handle the inner ZML request/notify envelope used by the Side Service.
     *
     * Multi-chunk messages (spec §7.3) are reassembled by (traceId, payloadType)
     * before being dispatched. Notify/call messages (payloadType=3) are logged
     * and never answered.
     *
     * @return true if the frame was handled as a side-service message, false if
     * it is not a side-service message at all.
     */
    private boolean handleSideServiceRequest(final ZeppOsJsMessage.Frame frame) {
        final ZeppOsJsMessage.Data data = ZeppOsJsMessage.parseData(frame.body);
        if (data == null
                || data.contentType != ZeppOsJsMessage.CONTENT_TYPE_JSON) {
            return false;
        }
        if (data.payloadType != ZeppOsJsMessage.PAYLOAD_TYPE_REQUEST
                && data.payloadType != ZeppOsJsMessage.PAYLOAD_TYPE_CALL) {
            return false;
        }

        if (requestAssemblers.size() > MAX_PENDING_MESSAGES) {
            LOG.warn("Too many pending side-service messages, dropping buffers");
            requestAssemblers.clear();
        }
        final long messageKey = ((long) data.traceId << 8) | data.payloadType;
        final ConcurrentHashMap<Long, ZeppOsChunkAssembler> byTrace =
                requestAssemblers.computeIfAbsent(frame.appId, k -> new ConcurrentHashMap<>());

        // Detect the app's seqId convention (0-based standard ZML vs 1-based
        // custom/older ZML like PicAlbum), from its own request chunks
        if (data.seqId == 0) {
            seqIdBaseByApp.put(frame.appId, 0);
        } else if (data.seqId == 1
                && data.opCode == ZeppOsJsMessage.OP_CODE_FINISHED
                && data.totalLength == data.payloadLength) {
            // single-chunk message with seqId 1 => 1-based sender
            seqIdBaseByApp.put(frame.appId, 1);
        }

        final ZeppOsChunkAssembler assembler = byTrace
                .computeIfAbsent(messageKey, k -> new ZeppOsChunkAssembler(MAX_REQUEST_BYTES));

        final byte[] payload = assembler.add(data.seqId, data.payload, data.totalLength, data.opCode);
        if (payload == null) {
            if (assembler.isFailed()) {
                dropAssembler(frame.appId, messageKey);
                LOG.warn("Dropped invalid side-service message from app {} (traceId={}, seqId={})",
                        frame.appId, data.traceId, data.seqId);
            } else {
                LOG.debug("Side-service chunk app={} traceId={} seqId={}/{}",
                        frame.appId, data.traceId, data.seqId, data.totalLength);
            }
            return true;
        }
        dropAssembler(frame.appId, messageKey);

        if (data.payloadType == ZeppOsJsMessage.PAYLOAD_TYPE_CALL) {
            handleSideServiceNotify(frame, data, payload);
            return true;
        }

        final JSONObject request;
        try {
            request = new JSONObject(new String(payload, StandardCharsets.UTF_8));
        } catch (final JSONException e) {
            LOG.warn("Invalid side-service JSON from app {}: {}", frame.appId, e.getMessage());
            return true;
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

    private void dropAssembler(final int appId, final long messageKey) {
        final ConcurrentHashMap<Long, ZeppOsChunkAssembler> byTrace = requestAssemblers.get(appId);
        if (byTrace != null) {
            byTrace.remove(messageKey);
            if (byTrace.isEmpty()) {
                requestAssemblers.remove(appId, byTrace);
            }
        }
    }

    /**
     * Notify/call messages (payloadType=3) never get a response (spec §7.4).
     * The official app-side uses them e.g. for the "log" method.
     */
    private void handleSideServiceNotify(final ZeppOsJsMessage.Frame frame,
                                         final ZeppOsJsMessage.Data data,
                                         final byte[] payload) {
        if (payload.length == 0) {
            LOG.info("Side-service notify from app {} (empty)", frame.appId);
            return;
        }
        try {
            final JSONObject json = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            LOG.info("Side-service notify app={} method={} params={}",
                    frame.appId, json.optString("method"), json.optJSONObject("params"));
        } catch (final JSONException e) {
            LOG.info("Side-service notify from app {} (non-JSON payload)", frame.appId);
        }
    }

    private JSONObject buildSideServiceResponse(final String method, final JSONObject params,
                                                final int appId) {
        try {
            final JSONObject result = dispatchSideService(method, params, appId);
            // Spec §8.2: some apps expect the result double-wrapped, exactly as
            // their official app-side does with res(null, { result: ... }).
            final JSONObject payload = WRAPPED_RESULT_APPS.contains(appId)
                    ? new JSONObject().put("result", result)
                    : result;
            return new JSONObject()
                    .put("jsonrpc", "hmrpcv1")
                    .put("result", payload);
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
        LOG.debug("Side-service request app={} method={} params={}", appId, method, safeParams);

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
            case "GET_STATE":
            case "SET_POWER":
            case "SET_BRIGHTNESS": {
                // Casa Panel methods (appId 1026001), implemented natively against Home Assistant
                return casaPanel(method, safeParams, appId);
            }
            case "img.cover": {
                // PicAlbum (appId 1110377), per its official app-side.js:
                // respond {status:"success",data:""} immediately, download the cover
                // to <timestamp>.png, then call the watch with {result:{filePath}}.
                return picAlbumCover(safeParams, appId);
            }
            case "img.trans": {
                // PicAlbum: convert the file in place, respond success, then
                // transfer it to the watch with {type:"jpg", name:filePath}.
                return picAlbumTrans(safeParams, appId);
            }
            case "http.request": {
                // PicAlbum's app-side proxies generic fetch calls, returning the full body
                return picAlbumHttpRequest(safeParams, appId, started);
            }
            case "file.out": {
                // Official app-side equivalent: generate deterministic bytes and
                // enqueue them to the watch via the file transfer service (0x000D)
                return fileOut(safeParams, appId);
            }
            case "file.in.status": {
                final JSONObject last = lastWatchAppFiles.get(appId);
                return new JSONObject()
                        .put("ok", true)
                        .put("last", last == null ? JSONObject.NULL : last);
            }
            case "image.convert": {
                return imageConvert(safeParams, appId);
            }
            case "image.pipeline": {
                return imagePipeline(safeParams, appId, started);
            }
            default:
                if (appId == PIC_ALBUM_APP_ID) {
                    // PicAlbum's app-side responds with a plain error status for unknown actions
                    return new JSONObject()
                            .put("status", "error")
                            .put("message", "unknown action");
                }
                if (WRAPPED_RESULT_APPS.contains(appId)) {
                    // Mimic the official app-side of these apps: unknown methods are
                    // reported inside result (ok:false), not as a jsonrpc error.
                    if (appId == CASA_PANEL_APP_ID) {
                        return new JSONObject()
                                .put("ok", false)
                                .put("code", "bad_request")
                                .put("error", "Método no soportado: " + method);
                    }
                    return new JSONObject()
                            .put("ok", false)
                            .put("code", "UNKNOWN_METHOD")
                            .put("message", "Método: " + method);
                }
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
        // Keep in sync with the official app-side: testUrl for GET, testPostUrl for POST
        final String defaultUrl = "POST".equals(method) ? DEFAULT_FETCH_POST_URL : DEFAULT_FETCH_URL;
        final String url = params.optString("url",
                setting(appId, "POST".equals(method) ? "test.postUrl" : "test.url", defaultUrl));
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
            final String preview = text.substring(0, Math.min(BODY_PREVIEW_CHARS, text.length()));
            LOG.debug("fetch {} {} status={} bytes={} preview={}",
                    method, url, response.getStatus(), bytes.length, preview);
            return new JSONObject()
                    .put("ok", true)
                    .put("status", response.getStatus())
                    .put("statusText", "")
                    .put("headers", new JSONObject(response.getHeaders()))
                    .put("bodyLength", bytes.length)
                    .put("bodyPreview", preview)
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

    // =====================================================================================
    // Casa Panel (appId 1026001): GET_STATE / SET_POWER / SET_BRIGHTNESS
    // Native reimplementation of the companion watch app's side-service contract
    // (by the same author as this adapter). Settings are read from the
    // side-service prefs with the same keys used by the watch app: cp_mode,
    // cp_ha_url, cp_ha_token, cp_lights, cp_sensors, cp_bright_step.
    // =====================================================================================

    private JSONObject casaPanel(final String method, final JSONObject params, final int appId) {
        try {
            return casaPanelInner(method, params, appId);
        } catch (final CpException e) {
            LOG.info("Casa Panel {} failed: {} ({})", method, e.getMessage(), e.code);
            return cpFail(e.code, e.getMessage());
        } catch (final Exception e) {
            LOG.error("Unexpected Casa Panel error for {}", method, e);
            return cpFail("error", "Error inesperado");
        }
    }

    private JSONObject casaPanelInner(final String method, final JSONObject params, final int appId)
            throws CpException, JSONException {
        final SharedPreferences prefs = sideServicePrefs(appId);
        final String url = normalizeHaUrl(prefs.getString("cp_ha_url", null));
        final String modeRaw = prefs.getString("cp_mode", "");
        final String mode = "ha".equals(modeRaw) || "demo".equals(modeRaw)
                ? modeRaw
                : (url.isEmpty() ? "demo" : "ha");
        final String token = prefs.getString("cp_ha_token", "").trim();
        final List<String> lights = parseEntityIds(prefs.getString("cp_lights", null), CP_MAX_ENTITIES);
        final List<String> sensors = parseEntityIds(prefs.getString("cp_sensors", null), CP_MAX_ENTITIES);
        final int step = clampInt(prefs.getString("cp_bright_step", null), 5, 25, 10);

        switch (method) {
            case "GET_STATE": {
                final JSONObject data = "demo".equals(mode)
                        ? cpDemoState(appId)
                        : cpHaState(url, token, lights, sensors);
                data.put("step", step);
                return new JSONObject().put("ok", true).put("data", data);
            }
            case "SET_POWER": {
                final String id = params.optString("id", "");
                final boolean on = params.optBoolean("on", false);
                if ("demo".equals(mode)) {
                    final CpLight light = cpFindDemoLight(appId, id);
                    if (light == null) {
                        throw new CpException("not_found", "Luz no encontrada");
                    }
                    light.on = on;
                } else {
                    cpHaCommand(url, token, id, on ? "turn_on" : "turn_off", -1);
                }
                return new JSONObject().put("ok", true);
            }
            case "SET_BRIGHTNESS": {
                final String id = params.optString("id", "");
                final int value = clampInt(params.opt("value"), 1, 100, "demo".equals(mode) ? 1 : 100);
                if ("demo".equals(mode)) {
                    final CpLight light = cpFindDemoLight(appId, id);
                    if (light == null) {
                        throw new CpException("not_found", "Luz no encontrada");
                    }
                    light.b = value;
                    light.on = true;
                } else {
                    cpHaCommand(url, token, id, "turn_on", value);
                }
                return new JSONObject().put("ok", true);
            }
            default:
                // normally handled by the unknown-method branch of dispatchSideService
                throw new CpException("bad_request", "Método no soportado: " + method);
        }
    }

    private static JSONObject cpFail(final String code, final String message) {
        try {
            return new JSONObject()
                    .put("ok", false)
                    .put("code", code)
                    .put("error", message == null ? "Error inesperado" : message);
        } catch (final JSONException e) {
            return new JSONObject();
        }
    }

    private JSONObject cpHaState(final String url, final String token,
                                final List<String> lights, final List<String> sensors)
            throws CpException {
        if (lights.isEmpty() && sensors.isEmpty()) {
            throw new CpException("config", "Añade al menos una luz o un sensor en los ajustes de la app.");
        }
        final JSONObject body;
        try {
            body = new JSONObject().put("template", cpTemplate(lights, sensors));
        } catch (final JSONException e) {
            throw new CpException("parse", "No se pudo construir la plantilla de Home Assistant.");
        }
        final String text = cpCallHa(url, token, "/api/template", "POST", body);

        final JSONObject data;
        try {
            data = new JSONObject(text);
        } catch (final JSONException e) {
            throw new CpException("parse", "Home Assistant devolvió una respuesta no válida.");
        }
        if (!data.has("lights") && !data.has("sensors")) {
            throw new CpException("parse", "La respuesta de Home Assistant no tiene el formato esperado.");
        }

        final JSONArray lightsOut;
        final JSONArray sensorsOut;
        try {
            lightsOut = new JSONArray();
            final JSONArray rawLights = data.optJSONArray("lights");
            if (rawLights != null) {
                for (int i = 0; i < rawLights.length(); i++) {
                    final JSONObject light = rawLights.optJSONObject(i);
                    if (light == null) {
                        continue;
                    }
                    final String id = cpString(light.opt("id"), "");
                    lightsOut.put(new JSONObject()
                            .put("id", id)
                            .put("name", cpString(light.opt("name"), cpString(light.opt("id"), id.isEmpty() ? "Luz" : id)))
                            .put("on", light.optBoolean("on"))
                            .put("hasB", light.optBoolean("hasB"))
                            .put("b", clampInt(light.opt("b"), 0, 100, 0)));
                }
            }

            sensorsOut = new JSONArray();
            final JSONArray rawSensors = data.optJSONArray("sensors");
            if (rawSensors != null) {
                for (int i = 0; i < rawSensors.length(); i++) {
                    final JSONObject sensor = rawSensors.optJSONObject(i);
                    if (sensor == null) {
                        continue;
                    }
                    final String id = cpString(sensor.opt("id"), "");
                    final Object v = sensor.opt("v");
                    sensorsOut.put(new JSONObject()
                            .put("id", id)
                            .put("name", cpString(sensor.opt("name"), cpString(sensor.opt("id"), id.isEmpty() ? "Sensor" : id)))
                            .put("v", v == null ? "" : String.valueOf(v))
                            .put("u", cpString(sensor.opt("u"), ""))
                            .put("dc", cpString(sensor.opt("dc"), ""))
                            .put("ok", sensor.opt("ok") == null || sensor.optBoolean("ok", true)));
                }
            }
        } catch (final JSONException e) {
            throw new CpException("parse", "Home Assistant devolvió una respuesta no válida.");
        }

        try {
            return new JSONObject()
                    .put("mode", "ha")
                    .put("lights", lightsOut)
                    .put("sensors", sensorsOut)
                    .put("ts", System.currentTimeMillis());
        } catch (final JSONException e) {
            throw new CpException("parse", "Home Assistant devolvió una respuesta no válida.");
        }
    }

    private void cpHaCommand(final String url, final String token, final String entityId,
                             final String service, final int brightnessPct) throws CpException {
        if (entityId == null || entityId.trim().isEmpty()) {
            throw new CpException("bad_request", "Entidad no válida.");
        }
        final String domain = entityId.startsWith("switch.") ? "switch" : "light";
        final JSONObject body;
        try {
            body = new JSONObject().put("entity_id", entityId);
            if (brightnessPct >= 0) {
                body.put("brightness_pct", brightnessPct);
            }
        } catch (final JSONException e) {
            throw new CpException("bad_request", "Entidad no válida.");
        }
        cpCallHa(url, token, "/api/services/" + domain + "/" + service, "POST", body);
    }

    /**
     * @return the response body as text (HA /api/template returns JSON as text).
     */
    private String cpCallHa(final String url, final String token, final String path,
                           final String method, final JSONObject body) throws CpException {
        if (url == null || url.isEmpty()) {
            throw new CpException("config", "Configura la URL de Home Assistant en Zepp.");
        }
        if (token == null || token.isEmpty()) {
            throw new CpException("config", "Configura el token de Home Assistant en Zepp.");
        }
        final String target = url + path;
        try {
            checkUrlAllowed(target);
        } catch (final SideServiceException e) {
            throw new CpException("network", e.getMessage());
        }
        final Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + token);
        headers.put("Content-Type", "application/json");
        final byte[] bodyBytes = body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8);
        try (InternetHelperHttpResponse response = InternetHelperHttpClient.request(
                target,
                HttpRequest.Method.valueOf(method),
                headers,
                bodyBytes,
                false,
                null,
                (int) CP_TIMEOUT_MS
        )) {
            final int status = response.getStatus();
            if (status == 401 || status == 403) {
                throw new CpException("auth", "Token rechazado (" + status + "). Revisa el token de Home Assistant.");
            }
            if (status == 404) {
                throw new CpException("not_found", "URL no encontrada (404). Revisa la dirección de HA.");
            }
            if (status >= 400) {
                String detail = "Home Assistant respondió " + status;
                try {
                    final JSONObject payload = new JSONObject(
                            new String(readLimited(response.getBody(), MAX_RESPONSE_BYTES), StandardCharsets.UTF_8));
                    if (payload.has("message")) {
                        detail = String.valueOf(payload.get("message"));
                    }
                } catch (final Exception ignored) {
                    // keep the generic detail
                }
                throw new CpException("ha_error", detail.length() > 120 ? detail.substring(0, 120) : detail);
            }
            return new String(readLimited(response.getBody(), MAX_RESPONSE_BYTES), StandardCharsets.UTF_8);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CpException("network", "Request interrumpido");
        } catch (final SideServiceException e) {
            throw new CpException("ha_error", e.getMessage());
        } catch (final IOException e) {
            throw new CpException("network", "No se pudo conectar. Revisa la URL y la red del teléfono.");
        }
    }

    private static String cpTemplate(final List<String> lights, final List<String> sensors) {
        final String lightList = new JSONArray(lights).toString();
        final String sensorList = new JSONArray(sensors).toString();
        // Jinja template for the Home Assistant /api/template endpoint, kept in sync
        // with the Casa Panel companion watch app (by the same author as this
        // adapter), so that both hosts return the same light/sensor layout.
        return "{%- set L = " + lightList + " -%}{%- set S = " + sensorList + " -%}" +
                "{\"lights\":[" +
                "{% for e in L %}" +
                "{\"id\":{{ e|tojson }}," +
                "\"name\":{{ (state_attr(e,\"friendly_name\") or e)|tojson }}," +
                "\"on\":{{ is_state(e,\"on\")|tojson }}," +
                "\"hasB\":{{ (state_attr(e,\"brightness\") is not none)|tojson }}," +
                "\"b\":{{ ((state_attr(e,\"brightness\") or 0)|int(0) * 100 / 255)|round(0)|int }}" +
                "}{% if not loop.last %},{% endif %}{% endfor %}]," +
                "\"sensors\":[" +
                "{% for e in S %}" +
                "{\"id\":{{ e|tojson }}," +
                "\"name\":{{ (state_attr(e,\"friendly_name\") or e)|tojson }}," +
                "\"v\":{{ states(e)|tojson }}," +
                "\"u\":{{ (state_attr(e,\"unit_of_measurement\") or \"\")|tojson }}," +
                "\"dc\":{{ (state_attr(e,\"device_class\") or \"\")|tojson }}," +
                "\"ok\":{{ (states(e) not in [\"unknown\",\"unavailable\"])|tojson }}" +
                "}{% if not loop.last %},{% endif %}{% endfor %}]}";
    }

    private JSONObject cpDemoState(final int appId) throws JSONException {
        final JSONArray lights = new JSONArray();
        for (final CpLight light : cpDemoLightsFor(appId)) {
            lights.put(new JSONObject()
                    .put("id", light.id)
                    .put("name", light.name)
                    .put("on", light.on)
                    .put("hasB", light.hasB)
                    .put("b", light.b));
        }
        final JSONArray sensors = new JSONArray();
        for (final String[] sensor : CP_DEMO_SENSORS) {
            sensors.put(new JSONObject()
                    .put("id", sensor[0])
                    .put("name", sensor[1])
                    .put("v", sensor[2])
                    .put("u", sensor[3])
                    .put("dc", sensor[4])
                    .put("ok", true));
        }
        return new JSONObject()
                .put("mode", "demo")
                .put("lights", lights)
                .put("sensors", sensors)
                .put("ts", System.currentTimeMillis());
    }

    private CpLight cpFindDemoLight(final int appId, final String id) {
        for (final CpLight light : cpDemoLightsFor(appId)) {
            if (light.id.equals(id)) {
                return light;
            }
        }
        return null;
    }

    private List<CpLight> cpDemoLightsFor(final int appId) {
        return cpDemoLights.computeIfAbsent(appId, k -> {
            final List<CpLight> list = new ArrayList<>();
            list.add(new CpLight("light.sala", "Sala", true, true, 70));
            list.add(new CpLight("light.cocina", "Cocina", false, true, 100));
            list.add(new CpLight("light.escritorio", "Escritorio", true, true, 35));
            list.add(new CpLight("switch.ventilador", "Ventilador", false, false, 0));
            return list;
        });
    }

    private static String normalizeHaUrl(final String raw) {
        String url = raw == null ? "" : raw.trim();
        if (url.isEmpty()) {
            return "";
        }
        final String lower = url.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            url = "http://" + url;
        }
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (url.toLowerCase(Locale.US).endsWith("/api")) {
            url = url.substring(0, url.length() - 4);
        }
        return url;
    }

    private static List<String> parseEntityIds(final String raw, final int max) {
        final List<String> entities = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return entities;
        }
        final Set<String> seen = new HashSet<>();
        for (final String item : raw.split("[\\s,;]+")) {
            final String trimmed = item.trim();
            if (trimmed.isEmpty() || trimmed.indexOf('.') <= 0 || !seen.add(trimmed)) {
                continue;
            }
            entities.add(trimmed);
            if (entities.size() >= max) {
                break;
            }
        }
        return entities;
    }

    private static String cpString(final Object value, final String fallback) {
        return value == null || JSONObject.NULL.equals(value) ? fallback : String.valueOf(value);
    }

    private static int clampInt(final Object value, final int min, final int max, final int fallback) {
        final Integer parsed;
        if (value instanceof Number) {
            parsed = ((Number) value).intValue();
        } else if (value instanceof String) {
            try {
                parsed = Integer.parseInt(((String) value).trim());
            } catch (final NumberFormatException e) {
                return fallback;
            }
        } else {
            return fallback;
        }
        return Math.max(min, Math.min(max, parsed));
    }

    private static final class CpException extends Exception {
        final String code;

        CpException(final String code, final String message) {
            super(message);
            this.code = code;
        }
    }

    private static final class CpLight {
        final String id;
        final String name;
        final boolean hasB;
        boolean on;
        int b;

        CpLight(final String id, final String name, final boolean on, final boolean hasB, final int b) {
            this.id = id;
            this.name = name;
            this.on = on;
            this.hasB = hasB;
            this.b = b;
        }
    }

    // =====================================================================================
    // File transfer (0x000D) + image conversion
    // =====================================================================================

    /**
     * Equivalent of the official app-side file.out: generates deterministic bytes
     * (byte[i] = i % 256) and enqueues them to the watch app's TransferFile inbox
     * via the jsapp file transfer service.
     */
    private JSONObject fileOut(final JSONObject params, final int appId)
            throws SideServiceException, JSONException {
        final int size = Math.max(1, params.optInt("size", 1024));
        final String name = params.optString("name", "test.bin");
        final String filePath = "data://download/" + name;

        final byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) {
            bytes[i] = (byte) (i % 256);
        }
        final String sha256 = toHex(sha256().digest(bytes));
        saveSideFile(appId, filePath, bytes);

        final JSONObject transferParams = new JSONObject()
                .put("test", "file.out")
                .put("name", name)
                .put("size", size)
                .put("sha256", sha256);
        if (!sendToWatchApp(appId, name, bytes, transferParams)) {
            throw new SideServiceException("TRANSFER_UNAVAILABLE",
                    "No se pudo encolar el archivo al reloj");
        }

        return new JSONObject()
                .put("ok", true)
                .put("path", filePath)
                .put("name", name)
                .put("size", size)
                .put("sha256", sha256)
                .put("source", "generated");
    }

    /**
     * Equivalent of the official image.convert: converts a png from the side
     * storage into the native watch bitmap format (TGA).
     */
    private JSONObject imageConvert(final JSONObject params, final int appId)
            throws SideServiceException, JSONException {
        final String filePath = params.optString("filePath", "data://download/test.png");
        String targetFilePath = params.optString("targetFilePath", "");
        if (targetFilePath.isEmpty()) {
            targetFilePath = filePath + "_converted";
        }

        final byte[] converted = convertSideImage(appId, filePath, targetFilePath);
        return new JSONObject()
                .put("ok", true)
                .put("filePath", filePath)
                .put("targetFilePath", targetFilePath)
                .put("size", converted.length)
                .put("format", "watch-native");
    }

    /**
     * Equivalent of the official image.pipeline: download + convert + enqueue
     * the converted image to the watch app.
     */
    private JSONObject imagePipeline(final JSONObject params, final int appId, final long started)
            throws SideServiceException, JSONException {
        final String url = params.optString("url",
                setting(appId, "test.imageUrl", DEFAULT_DOWNLOAD_URL));
        final String sourcePath = "data://download/test.png";
        final String convertedPath = "data://download/test_converted.png";
        final int timeoutMs = clampTimeout(params.optInt("timeout", 40_000));

        checkUrlAllowed(url);
        final byte[] png = downloadBytes(url, timeoutMs);
        saveSideFile(appId, sourcePath, png);

        final byte[] converted = convertSideImage(appId, sourcePath, convertedPath);

        final JSONObject transferParams = new JSONObject()
                .put("test", "image.pipeline")
                .put("name", "test.png")
                .put("size", converted.length)
                .put("sha256", JSONObject.NULL)
                .put("type", "image");
        if (!sendToWatchApp(appId, "test.png", converted, transferParams)) {
            throw new SideServiceException("TRANSFER_UNAVAILABLE",
                    "No se pudo encolar la imagen al reloj");
        }

        return new JSONObject()
                .put("ok", true)
                .put("filePath", sourcePath)
                .put("targetFilePath", convertedPath)
                .put("size", converted.length)
                .put("sha256", JSONObject.NULL)
                .put("ms", System.currentTimeMillis() - started);
    }

    /**
     * @return the converted bytes, also stored in the side storage under targetFilePath.
     */
    private byte[] convertSideImage(final int appId, final String filePath, final String targetFilePath)
            throws SideServiceException {
        final File source = sideFile(appId, filePath);
        if (!source.exists()) {
            throw new SideServiceException("FILE_NOT_FOUND", "File not found: " + filePath);
        }
        Bitmap bmp = BitmapUtil.decodeFileUpright(source.getAbsolutePath());
        if (bmp == null) {
            throw new SideServiceException("INVALID_IMAGE", "Failed to decode " + filePath);
        }
        // Scale to the watch screen size, or the converted file may be huge for
        // camera photos (and overflow the file transfer).
        bmp = BitmapUtil.scaleWithMax(bmp, SIDE_IMAGE_MAX_DIMENSION, SIDE_IMAGE_MAX_DIMENSION);
        // Active 2 (Zeus): GCNanoLite TGA RGB565
        final byte[] tga = ZeppOsBitmapFormat.TGA_RGB565_GCNANOLITE.encode(bmp, bmp.getWidth(), bmp.getHeight());
        if (tga == null || tga.length == 0) {
            throw new SideServiceException("CONVERT_FAILED", "Failed to encode " + filePath);
        }
        saveSideFile(appId, targetFilePath, tga);
        return tga;
    }

    /**
     * Sends a file to a watch app's TransferFile inbox, via the jsapp file transfer
     * service. The watch routes the file to the app by the appId in the url query,
     * and delivers the params with the file notification.
     *
     * @return true if the transfer was successfully enqueued.
     */
    private boolean sendToWatchApp(final int appId, final String filename, final byte[] bytes,
                                   final JSONObject params) {
        if (fileTransferService == null) {
            LOG.warn("File transfer service not available");
            return false;
        }
        final String url = String.format(
                Locale.US,
                "jsapp://file_transfer?appId=%d&params=%s",
                appId,
                URLEncoder.encode(params.toString(), StandardCharsets.UTF_8)
        );
        try {
            fileTransferService.sendFile(url, filename, bytes, false, new ZeppOsFileTransferService.UploadCallback() {
                @Override
                public void onFileUploadFinish(final boolean success) {
                    LOG.info("Watch app file transfer {} finished: {}", filename, success);
                }

                @Override
                public void onFileUploadProgress(final int progress) {
                    LOG.debug("Watch app file transfer {} progress: {}%", filename, progress);
                }
            });
            LOG.info("Enqueued file {} ({} bytes) to watch app {}", filename, bytes.length, appId);
            return true;
        } catch (final Exception e) {
            LOG.warn("Failed to enqueue file {} to watch app {}: {}", filename, appId, e.getMessage());
            return false;
        }
    }

    private File sideFile(final int appId, final String dataPath) {
        final String name = sanitizeFileName(dataPath);
        final File directory = new File(getContext().getCacheDir(), "zepp_side/" + appId);
        return new File(directory, name);
    }

    private void saveSideFile(final int appId, final String dataPath, final byte[] bytes)
            throws SideServiceException {
        final File target = sideFile(appId, dataPath);
        if (!target.getParentFile().exists() && !target.getParentFile().mkdirs()) {
            throw new SideServiceException("IO_ERROR", "Failed to create " + target.getParentFile());
        }
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write(bytes);
        } catch (final IOException e) {
            throw new SideServiceException("IO_ERROR", "Failed to write " + target);
        }
    }

    private byte[] readSideFile(final int appId, final String dataPath) {
        final File source = sideFile(appId, dataPath);
        if (!source.exists()) {
            return null;
        }
        try (InputStream input = getContext().getContentResolver().openInputStream(Uri.fromFile(source))) {
            if (input == null) {
                return null;
            }
            return readLimited(input, MAX_RESPONSE_BYTES);
        } catch (final IOException | SideServiceException e) {
            LOG.warn("Failed to read side file {}: {}", source, e.getMessage());
            return null;
        }
    }

    // =====================================================================================
    // PicAlbum (appId 1110377) — a third-party photo app whose watch app talks to
    // its documented side-service contract, observed over BLE:
    //
    //   img.cover {coverUrl}:
    //     res(null, {status:"success", data:""})   immediately
    //     download -> <timestamp>.png in side storage
    //     on success: call({result:{filePath}})    (payloadType=3, side -> watch)
    //     on failure: call({result:{message:"download fail"}})
    //
    //   img.trans {filePath}:
    //     image.convert({filePath, targetFilePath:filePath})  (in place)
    //     res(null, {status:"success", data:""})
    //     transferFile(filePath, {type:"jpg", name:filePath})
    //
    //   http.request {url, method, headers, body}:
    //     fetch(params) -> res(null, {status, statusText, headers, body})
    // =====================================================================================

    private JSONObject picAlbumCover(final JSONObject params, final int appId)
            throws JSONException {
        final String coverUrl = params.optString("coverUrl",
                "http://127.0.0.1:9999/current.jpg");
        final String filePath = System.currentTimeMillis() + ".png";

        // Download asynchronously, then call the watch with the result
        try {
            sideServiceExecutor.execute(() -> {
                JSONObject call;
                try {
                    checkUrlAllowed(coverUrl);
                    final byte[] image = downloadBytes(coverUrl, 60_000);
                    saveSideFile(appId, filePath, image);
                    LOG.info("PicAlbum cover downloaded {} bytes to {}", image.length, filePath);
                    call = new JSONObject()
                            .put("jsonrpc", "hmrpcv1")
                            .put("result", new JSONObject().put("filePath", filePath));
                } catch (final Exception e) {
                    LOG.warn("PicAlbum cover download failed: {}", e.getMessage());
                    try {
                        call = new JSONObject()
                                .put("jsonrpc", "hmrpcv1")
                                .put("result", new JSONObject().put("message", "download fail"));
                    } catch (final JSONException ignored) {
                        call = new JSONObject();
                    }
                }
                sendSideServiceCall(appId, call);
            });
        } catch (final RejectedExecutionException e) {
            LOG.warn("Side-service executor is shut down, PicAlbum cover not downloaded");
        }

        return new JSONObject()
                .put("status", "success")
                .put("data", "");
    }

    private JSONObject picAlbumTrans(final JSONObject params, final int appId)
            throws JSONException, SideServiceException {
        final String filePath = params.optString("filePath", "");
        if (filePath.isEmpty()) {
            throw new SideServiceException("INVALID_PARAMS", "filePath is required");
        }

        // Convert in place, like the official app-side (targetFilePath = filePath)
        final byte[] converted = convertSideImage(appId, filePath, filePath);

        // Transfer the converted file after the response is sent
        final String transferredFilePath = filePath;
        try {
            sideServiceExecutor.execute(() -> {
                try {
                    final JSONObject transferParams = new JSONObject()
                            .put("type", "jpg")
                            .put("name", transferredFilePath);
                    sendToWatchApp(appId, sanitizeFileName(transferredFilePath), converted, transferParams);
                } catch (final JSONException e) {
                    LOG.warn("Failed to build PicAlbum transfer params: {}", e.getMessage());
                }
            });
        } catch (final RejectedExecutionException e) {
            LOG.warn("Side-service executor is shut down, PicAlbum trans not transferred");
        }

        return new JSONObject()
                .put("status", "success")
                .put("data", "");
    }

    private JSONObject picAlbumHttpRequest(final JSONObject params, final int appId, final long started)
            throws SideServiceException, JSONException {
        // Same as fetch(), but the PicAlbum app-side returns the full body
        final String method = params.optString("method", "GET").toUpperCase(Locale.US);
        final String url = params.optString("url", "");
        if (url.isEmpty()) {
            throw new SideServiceException("INVALID_PARAMS", "url is required");
        }
        checkUrlAllowed(url);

        final Map<String, String> headers = jsonToMap(params.optJSONObject("headers"));
        final byte[] body = requestBody(params, "GET".equals(method) ? null : method);

        try (InternetHelperHttpResponse response = InternetHelperHttpClient.request(
                url,
                HttpRequest.Method.valueOf(method),
                headers,
                body,
                false,
                null,
                clampTimeout(params.optInt("timeout", (int) DEFAULT_TIMEOUT_MS))
        )) {
            final byte[] bytes = readLimited(response.getBody(), MAX_RESPONSE_BYTES);
            return new JSONObject()
                    .put("status", response.getStatus())
                    .put("statusText", "")
                    .put("headers", new JSONObject(response.getHeaders()))
                    .put("body", new String(bytes, StandardCharsets.UTF_8))
                    .put("ms", System.currentTimeMillis() - started);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SideServiceException("INTERRUPTED", "Request was interrupted");
        } catch (final IOException e) {
            throw new SideServiceException("NETWORK_ERROR", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /**
     * Called by ZeppOsSupport when a file transfer from a watch app's TransferFile
     * outbox (jsapp:// url) finishes. Mimics the official app-side behavior:
     * saves the file in the side storage and notifies the watch app with a
     * "log" call, so that it can correlate the transfer (e.g. the GB Test Lab
     * 'file.in' test).
     */
    public void onWatchAppFileReceived(final String url, final String filename, final byte[] data) {
        LOG.info("Watch app file received: url={} filename={} length={}", url, filename, data.length);
        final int appId;
        JSONObject transferParams = new JSONObject();
        try {
            final Uri uri = Uri.parse(url);
            final String appIdStr = uri.getQueryParameter("appId");
            if (appIdStr == null) {
                LOG.warn("No appId in jsapp url: {}", url);
                return;
            }
            appId = Integer.parseInt(appIdStr);
            final String paramsStr = uri.getQueryParameter("params");
            if (paramsStr != null) {
                transferParams = new JSONObject(paramsStr);
            }
        } catch (final Exception e) {
            LOG.warn("Failed to parse jsapp url {}: {}", url, e.getMessage());
            return;
        }

        // Keep the file in the side storage
        try {
            saveSideFile(appId, "data://in/" + filename, data);
        } catch (final Exception e) {
            LOG.warn("Failed to save incoming watch app file {}: {}", filename, e.getMessage());
        }

        // Remember it for file.in.status, like the official app-side (_lastIn)
        try {
            final JSONObject last = new JSONObject()
                    .put("fileName", filename)
                    .put("filePath", "data://in/" + filename)
                    .put("size", data.length)
                    .put("params", transferParams)
                    .put("sha256", transferParams.has("sha256") ? transferParams.optString("sha256") : JSONObject.NULL)
                    .put("readyState", "transferred")
                    .put("ts", System.currentTimeMillis());
            lastWatchAppFiles.put(appId, last);
        } catch (final JSONException ignored) {
        }

        // Notify the watch app, like the official app-side sideLog():
        // call({method:'log', params:{v:1, test, ok, src:'side', bytes, sha256, name}})
        try {
            final JSONObject params = new JSONObject()
                    .put("v", 1)
                    .put("test", transferParams.optString("test", "file.in"))
                    .put("ok", true)
                    .put("src", "side")
                    .put("ms", 0)
                    .put("bytes", data.length)
                    .put("name", filename);
            if (transferParams.has("sha256")) {
                params.put("sha256", transferParams.optString("sha256"));
            }
            final JSONObject payload = new JSONObject()
                    .put("jsonrpc", "hmrpcv1")
                    .put("method", "log")
                    .put("params", params);
            try {
                sideServiceExecutor.execute(() -> sendSideServiceCall(appId, payload));
            } catch (final RejectedExecutionException e) {
                LOG.warn("Side-service executor is shut down, file received call not sent");
            }
        } catch (final JSONException e) {
            LOG.warn("Failed to build file received call: {}", e.getMessage());
        }
    }

    /**
     * Sends a side -> watch call / notification (payloadType=3), like the official
     * ZML MessageBuilder.call(). The payload is the full jsonrpc object, and it
     * is chunked like any other message.
     */
    private void sendSideServiceCall(final int appId, final JSONObject payload) {
        final byte[] json = payload.toString().getBytes(StandardCharsets.UTF_8);
        final int watchPort = watchPorts.getOrDefault(appId, 20);
        final int seqIdBase = seqIdBaseByApp.getOrDefault(appId, 0);
        final int traceId = sideServiceTraceId.incrementAndGet();
        int offset = 0;
        int seqId = 0;
        do {
            final int chunkLength = Math.min(ZeppOsJsMessage.ZML_CHUNK_SIZE, json.length - offset);
            final boolean finished = offset + chunkLength >= json.length;
            final byte[] inner = ZeppOsJsMessage.encodeData(
                    traceId,
                    traceId,
                    seqIdBase + seqId,
                    ZeppOsJsMessage.PAYLOAD_TYPE_CALL,
                    finished ? ZeppOsJsMessage.OP_CODE_FINISHED : ZeppOsJsMessage.OP_CODE_CONTINUED,
                    ZeppOsJsMessage.CONTENT_TYPE_JSON,
                    0,
                    Arrays.copyOfRange(json, offset, offset + chunkLength),
                    json.length
            );
            final byte[] outer = ZeppOsJsMessage.encodeMessage(appId, watchPort, inner);
            if (outer == null) {
                LOG.warn("Failed to encode side-service call for app {}", appId);
                return;
            }
            write("js app call", outer);
            offset += chunkLength;
            seqId++;
        } while (offset < json.length);
        LOG.info("Side-service call app={} bytes={} chunks={}", appId, json.length, seqId);
    }

    private byte[] downloadBytes(final String url, final int timeoutMs)
            throws SideServiceException {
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
            return readLimited(response.getBody(), MAX_RESPONSE_BYTES);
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
        final int watchPort = watchPorts.getOrDefault(frame.appId, frame.port1);
        final int seqIdBase = seqIdBaseByApp.getOrDefault(frame.appId, 0);
        // Spec §7.3: outgoing payloads larger than the ZML chunk size are split
        // into several type=4 messages with increasing seqId.
        int offset = 0;
        int seqId = 0;
        do {
            final int chunkLength = Math.min(ZeppOsJsMessage.ZML_CHUNK_SIZE, json.length - offset);
            final boolean finished = offset + chunkLength >= json.length;
            final byte[] inner = ZeppOsJsMessage.encodeData(
                    request.traceId,
                    request.spanId,
                    seqIdBase + seqId,
                    ZeppOsJsMessage.PAYLOAD_TYPE_RESPONSE,
                    finished ? ZeppOsJsMessage.OP_CODE_FINISHED : ZeppOsJsMessage.OP_CODE_CONTINUED,
                    ZeppOsJsMessage.CONTENT_TYPE_JSON,
                    ZeppOsJsMessage.CONTENT_TYPE_JSON,
                    Arrays.copyOfRange(json, offset, offset + chunkLength),
                    json.length
            );
            final byte[] outer = ZeppOsJsMessage.encodeMessage(frame.appId, watchPort, inner);
            if (outer == null) {
                LOG.warn("Failed to encode side-service response for app {}", frame.appId);
                return;
            }
            write("js app response", outer);
            offset += chunkLength;
            seqId++;
        } while (offset < json.length);
        LOG.info("Side-service response app={} method={} bytes={} chunks={}",
                frame.appId, response.optJSONObject("error") == null ? "ok" : "error",
                json.length, seqId);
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
