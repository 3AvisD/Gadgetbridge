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
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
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
import java.util.concurrent.atomic.AtomicLong;
import java.net.URLEncoder;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.activities.zeppos.ZeppOsAppSideRuntimeActivity;
import nodomain.freeyourgadget.gadgetbridge.externalevents.IntentApiReceiver;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDeviceApp;
import nodomain.freeyourgadget.gadgetbridge.internet.InternetFirewall;
import nodomain.freeyourgadget.gadgetbridge.internet.InternetRequestType;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.AbstractZeppOsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsBitmapFormat;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsConsole;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsSupport;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsTransactionBuilder;
import nodomain.freeyourgadget.gadgetbridge.util.AndroidUtils;
import nodomain.freeyourgadget.gadgetbridge.util.BitmapUtil;
import nodomain.freeyourgadget.gadgetbridge.util.PermissionsUtils;
import nodomain.freeyourgadget.gadgetbridge.util.StringUtils;
import nodomain.freeyourgadget.gadgetbridge.util.internethelper.InternetHelperHttpClient;
import nodomain.freeyourgadget.gadgetbridge.util.internethelper.InternetHelperHttpResponse;
import nodomain.freeyourgadget.internethelper.aidl.http.HttpRequest;

public class ZeppOsAppsService extends AbstractZeppOsService {
    private static final Logger LOG = LoggerFactory.getLogger(ZeppOsAppsService.class);

    /** Last active instance, used by the experimental app-side runtime. */
    public static volatile ZeppOsAppsService INSTANCE;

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

    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_FILE_OUT_BYTES = 4 * 1024 * 1024;
    private static final long MAX_DOWNLOAD_BYTES = 32L * 1024 * 1024;
    private static final int MAX_REQUEST_BYTES = 512 * 1024;
    private static final int MAX_PENDING_MESSAGES = 32;
    private static final int BODY_PREVIEW_CHARS = 512;
    private static final long DEFAULT_TIMEOUT_MS = 15_000L;
    private static final long MAX_TIMEOUT_MS = 60_000L;
    // Generic defaults for the side-service test methods when the watch app does not
    // provide a URL. Real apps always provide their own URL; these only keep the
    // developer test suite usable out of the box and can be overridden in settings.
    private static final String DEFAULT_FETCH_URL = "https://httpbin.org/get";
    private static final String DEFAULT_FETCH_POST_URL = "https://httpbin.org/post";
    private static final String DEFAULT_IMAGE_URL = "https://httpbin.org/image/png";

    // Max dimension (watch screen) when converting images for watch apps
    private static final int SIDE_IMAGE_MAX_DIMENSION = 480;

    private final java.util.concurrent.atomic.AtomicInteger sideServiceTraceId = new java.util.concurrent.atomic.AtomicInteger(1);

    // Last file received from each watch app (TransferFile inbox), for file.in.status
    private final ConcurrentHashMap<Integer, JSONObject> lastWatchAppFiles = new ConcurrentHashMap<>();

    // seqId convention per app: 0 for standard ZML 3.0 apps (first chunk 0), 1 for
    // apps built with older/custom ZML variants, whose session reassembly expects
    // chunks 1..count. Detected from the app's own requests.
    private final ConcurrentHashMap<Integer, Integer> seqIdBaseByApp = new ConcurrentHashMap<>();

    private final List<GBDeviceApp> apps = new ArrayList<>();
    private final ZeppOsFileTransferService fileTransferService;
    private final ConcurrentHashMap<Integer, Integer> watchPorts = new ConcurrentHashMap<>();
    // Session generation per app, so a response queued for a closed/reopened session is discarded.
    private final ConcurrentHashMap<Integer, Long> appSessions = new ConcurrentHashMap<>();
    private final AtomicLong sessionCounter = new AtomicLong(1);
    // First seqId seen for a message, used to derive the sender's 0/1-based convention.
    private final ConcurrentHashMap<String, Integer> firstSeqIdByMessage = new ConcurrentHashMap<>();
    // Reassembly buffers for multi-chunk messages: appId -> (traceId, payloadType) -> assembler
    private final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ZeppOsChunkAssembler>> requestAssemblers = new ConcurrentHashMap<>();
    private final ExecutorService sideServiceExecutor = Executors.newSingleThreadExecutor(r -> {
        final Thread thread = new Thread(r, "ZeppOsSideService");
        thread.setDaemon(true);
        return thread;
    });

    public ZeppOsAppsService(final ZeppOsSupport support, final ZeppOsFileTransferService fileTransferService) {
        super(support, false);
        this.fileTransferService = fileTransferService;
        INSTANCE = this;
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
        if (INSTANCE == this) {
            INSTANCE = null;
        }
        watchPorts.clear();
        appSessions.clear();
        firstSeqIdByMessage.clear();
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
                // The watch may send repeated OPEN frames while a request is in flight.
                // Only a CLOSE starts a new session; otherwise pending responses would be
                // discarded by the session check below.
                appSessions.computeIfAbsent(frame.appId, k -> sessionCounter.getAndIncrement());
                final byte[] ack = ZeppOsJsMessage.encodeOpenAck(frame);
                if (ack != null) {
                    write("js app open", ack);
                }
                return;
            case ZeppOsJsMessage.TYPE_CLOSE:
                watchPorts.remove(frame.appId);
                appSessions.remove(frame.appId);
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

        int totalAssemblers = 0;
        for (final ConcurrentHashMap<Long, ZeppOsChunkAssembler> map : requestAssemblers.values()) {
            totalAssemblers += map.size();
        }
        if (totalAssemblers > MAX_PENDING_MESSAGES) {
            LOG.warn("Too many pending side-service messages, dropping buffers");
            requestAssemblers.clear();
        }
        final long messageKey = ((long) data.traceId << 8) | data.payloadType;
        final ConcurrentHashMap<Long, ZeppOsChunkAssembler> byTrace =
                requestAssemblers.computeIfAbsent(frame.appId, k -> new ConcurrentHashMap<>());

        // Remember the first seqId of this message. The base is derived from the
        // completed request's own sequence range, not from the payload byte length.
        final String firstSeqKey = frame.appId + ":" + messageKey;
        if (!byTrace.containsKey(messageKey)) {
            firstSeqIdByMessage.put(firstSeqKey, data.seqId);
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
        final Integer firstSeqId = firstSeqIdByMessage.remove(firstSeqKey);
        dropAssembler(frame.appId, messageKey);
        if (firstSeqId != null) {
            seqIdBaseByApp.put(frame.appId, firstSeqId == 0 ? 0 : 1);
        }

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
        final long session = appSessions.getOrDefault(frame.appId, 0L);
        final int responsePort = frame.port1 != 0
                ? frame.port1 : watchPorts.getOrDefault(frame.appId, 20);

        try {
            sideServiceExecutor.execute(() -> {
                if (appSessions.getOrDefault(frame.appId, 0L) != session) {
                    LOG.info("Dropping side-service response for closed app session {}", frame.appId);
                    return;
                }
                final JSONObject response = buildSideServiceResponse(method, params, frame.appId);
                if (appSessions.getOrDefault(frame.appId, 0L) != session) {
                    LOG.info("Dropping side-service response for replaced app session {}", frame.appId);
                    return;
                }
                sendSideServiceResponse(frame, data, response, responsePort);
            });
        } catch (final RejectedExecutionException e) {
            LOG.warn("Side-service executor is shut down, dropping {} from app {}", method, frame.appId);
        }
        return true;
    }

    private void dropAssembler(final int appId, final long messageKey) {
        firstSeqIdByMessage.remove(appId + ":" + messageKey);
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
            LOG.debug("Side-service notify app={} method={} params={}",
                    frame.appId, json.optString("method"), json.optJSONObject("params"));
        } catch (final JSONException e) {
            LOG.info("Side-service notify from app {} (non-JSON payload)", frame.appId);
        }
    }

    private JSONObject buildSideServiceResponse(final String method, final JSONObject params,
                                                final int appId) {
        try {
            final JSONObject result = dispatchSideService(method, params, appId);
            // ZML app-side handlers commonly return res(null, {result: {...}}), while
            // others return res(null, {...}). Include both shapes so the host is not
            // tied to a specific app: top-level fields plus a nested "result" copy.
            final JSONObject compatible = new JSONObject(result.toString());
            compatible.put("result", new JSONObject(result.toString()));
            return new JSONObject()
                    .put("jsonrpc", "hmrpcv1")
                    .put("result", compatible);
        } catch (final SideServiceException e) {
            LOG.warn("Side-service error method={} code={} message={}", method, e.code, e.getMessage());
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

        if (ZeppOsAppSideRuntimeActivity.isEnabled(appId)) {
            final org.json.JSONObject runtimeResult = ZeppOsAppSideRuntimeActivity.request(appId, method, safeParams);
            if (runtimeResult == null) {
                throw new SideServiceException("APP_SIDE_RUNTIME_UNAVAILABLE",
                        "The app-side runtime is enabled but not ready");
            }
            if (runtimeResult.has("__error")) {
                throw new SideServiceException("APP_SIDE_ERROR", runtimeResult.optString("__error"));
            }
            return runtimeResult;
        }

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

        editor.apply();

        return new JSONObject()
                .put("ok", true)
                .put("key", key)
                .put("value", value == null ? JSONObject.NULL : value);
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
        final String settingKey = "POST".equals(method) ? "test.postUrl" : "test.url";
        final String fallback = "POST".equals(method) ? DEFAULT_FETCH_POST_URL : DEFAULT_FETCH_URL;
        final String url = params.optString("url", sideSetting(appId, settingKey, fallback));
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
                timeoutMs,
                (long) timeoutMs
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
                sideSetting(appId, "test.imageUrl", DEFAULT_IMAGE_URL));
        final String requestedPath = params.optString("filePath", "data://download/test.png");
        final int timeoutMs = clampTimeout(params.optInt("timeout", 40_000));

        checkUrlAllowed(url);

        final File directory = sideDirectory(appId);
        final File target = sideFile(appId, requestedPath);
        final File temp = new File(directory, target.getName() + ".part");

        try (InternetHelperHttpResponse response = InternetHelperHttpClient.request(
                url,
                HttpRequest.Method.GET,
                new HashMap<>(),
                null,
                false,
                null,
                timeoutMs,
                (long) timeoutMs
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
                 FileOutputStream output = new FileOutputStream(temp)) {
                final byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (size + read > MAX_DOWNLOAD_BYTES) {
                        throw new SideServiceException("FILE_TOO_LARGE", "Download exceeds the size limit");
                    }
                    output.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    size += read;
                }
            }

            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (final IOException e) {
                temp.delete();
                throw new SideServiceException("IO_ERROR", "Failed to replace " + target.getName());
            }

            return new JSONObject()
                    .put("ok", true)
                    .put("statusCode", response.getStatus())
                    .put("filePath", requestedPath)
                    .put("localPath", target.getAbsolutePath())
                    .put("size", size)
                    .put("sha256", toHex(digest.digest()))
                    .put("ms", System.currentTimeMillis() - started);
        } catch (final SideServiceException e) {
            temp.delete();
            throw e;
        } catch (final InterruptedException e) {
            temp.delete();
            Thread.currentThread().interrupt();
            throw new SideServiceException("INTERRUPTED", "Download was interrupted");
        } catch (final IOException e) {
            temp.delete();
            throw new SideServiceException("NETWORK_ERROR", e.getMessage() == null ? e.toString() : e.getMessage());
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
        if (size > MAX_FILE_OUT_BYTES) {
            throw new SideServiceException("INVALID_PARAMS", "size exceeds the transfer limit");
        }
        final String name = params.optString("name", "file.bin");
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
                sideSetting(appId, "test.imageUrl", DEFAULT_IMAGE_URL));
        final String sourcePath = params.optString("sourcePath", "data://download/test.png");
        final String convertedPath = params.optString("targetFilePath", "data://download/test_converted.png");
        final int timeoutMs = clampTimeout(params.optInt("timeout", 40_000));

        checkUrlAllowed(url);
        final byte[] png = downloadBytes(url, timeoutMs);
        saveSideFile(appId, sourcePath, png);

        final byte[] converted = convertSideImage(appId, sourcePath, convertedPath);

        final JSONObject transferParams = new JSONObject()
                .put("test", "image.pipeline")
                .put("name", "image.png")
                .put("size", converted.length)
                .put("sha256", JSONObject.NULL)
                .put("type", "image");
        if (!sendToWatchApp(appId, "image.png", converted, transferParams)) {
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
        Bitmap bmp = BitmapUtil.decodeFileUpright(source.getAbsolutePath(), SIDE_IMAGE_MAX_DIMENSION);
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
            final boolean queued = fileTransferService.sendFile(url, filename, bytes, false, new ZeppOsFileTransferService.UploadCallback() {
                @Override
                public void onFileUploadFinish(final boolean success) {
                    LOG.info("Watch app file transfer {} finished: {}", filename, success);
                }

                @Override
                public void onFileUploadProgress(final int progress) {
                    LOG.debug("Watch app file transfer {} progress: {}%", filename, progress);
                }
            });
            if (queued) {
                LOG.info("Enqueued file {} ({} bytes) to watch app {}", filename, bytes.length, appId);
            } else {
                LOG.warn("Could not enqueue file {} to watch app {}", filename, appId);
            }
            return queued;
        } catch (final Exception e) {
            LOG.warn("Failed to enqueue file {} to watch app {}: {}", filename, appId, e.getMessage());
            return false;
        }
    }

    private File sideDirectory(final int appId) {
        final GBDevice device = getSupport().getDevice();
        final String deviceId = device == null ? "unknown" : device.getAddress().replace(':', '_');
        return new File(getContext().getCacheDir(), "zepp_side/" + deviceId + "/" + appId);
    }

    private File sideFile(final int appId, final String dataPath) {
        // Use a hash of the complete logical path so different data:// paths cannot collide.
        final String name = toHex(sha256().digest(dataPath.getBytes(StandardCharsets.UTF_8)));
        return new File(sideDirectory(appId), name + extensionOf(dataPath));
    }

    private static String extensionOf(final String path) {
        final int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        final int dot = path.lastIndexOf('.');
        if (dot > slash && dot < path.length() - 1) {
            final String extension = path.substring(dot + 1).replaceAll("[^A-Za-z0-9]", "");
            if (!extension.isEmpty() && extension.length() <= 8) {
                return "." + extension;
            }
        }
        return "";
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

    /**
     * Called by ZeppOsSupport when a file transfer from a watch app's TransferFile
     * outbox (jsapp:// url) finishes. Mimics the official app-side behavior:
     * saves the file in the side storage and notifies the watch app with a
     * "log" call, so that it can correlate the transfer (e.g. the watch app's
     * file.in flow).
     */
    public boolean onWatchAppFileReceived(final String url, final String filename, final byte[] data) {
        LOG.info("Watch app file received: url={} filename={} length={}", url, filename, data.length);
        final int appId;
        JSONObject transferParams = new JSONObject();
        try {
            final Uri uri = Uri.parse(url);
            final String appIdStr = uri.getQueryParameter("appId");
            if (appIdStr == null) {
                LOG.warn("No appId in jsapp url: {}", url);
                return false;
            }
            appId = Integer.parseInt(appIdStr);
            final String paramsStr = uri.getQueryParameter("params");
            if (paramsStr != null) {
                transferParams = new JSONObject(paramsStr);
            }
        } catch (final Exception e) {
            LOG.warn("Failed to parse jsapp url {}: {}", url, e.getMessage());
            return false;
        }

        // Keep the file in the side storage
        boolean saved = true;
        try {
            saveSideFile(appId, "data://in/" + filename, data);
        } catch (final Exception e) {
            saved = false;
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
                    .put("readyState", saved ? "transferred" : "error")
                    .put("ok", saved)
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
                    .put("ok", saved)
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
        return saved;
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
                timeoutMs,
                (long) timeoutMs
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

        if (!AndroidUtils.isPackageInstalled(PermissionsUtils.PACKAGE_INTERNET_HELPER)
                || !PermissionsUtils.checkPermission(
                        GBApplication.getContext(), PermissionsUtils.CUSTOM_PERM_INTERNET_HELPER)) {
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

    // --- experimental app-side runtime bridge ---------------------------------

    public byte[] appSideDownload(final int appId, final String url, final String filePath,
                                  final int timeoutMs) throws SideServiceException {
        checkUrlAllowed(url);
        final byte[] bytes = downloadBytes(url, clampTimeout(timeoutMs));
        saveSideFile(appId, filePath, bytes);
        return bytes;
    }

    public byte[] appSideConvert(final int appId, final String filePath,
                                 final String targetFilePath) throws SideServiceException {
        return convertSideImage(appId, filePath, targetFilePath);
    }

    public boolean appSideSendFile(final int appId, final String filename,
                                   final byte[] bytes, final JSONObject params) {
        return sendToWatchApp(appId, filename, bytes, params);
    }

    public byte[] appSideReadFile(final int appId, final String filePath) throws IOException {
        return java.nio.file.Files.readAllBytes(sideFile(appId, filePath).toPath());
    }

    public void appSideSendCall(final int appId, final JSONObject payload) {
        sideServiceExecutor.execute(() -> sendSideServiceCall(appId, payload));
    }

    public JSONObject appSideFetch(final String url, final String method,
                                   final JSONObject headers, final String body) throws Exception {
        checkUrlAllowed(url);
        try (InternetHelperHttpResponse response = InternetHelperHttpClient.request(
                url,
                HttpRequest.Method.valueOf(method.toUpperCase(Locale.US)),
                jsonToMap(headers),
                body == null || body.isEmpty() ? null : body.getBytes(StandardCharsets.UTF_8),
                false,
                null,
                DEFAULT_TIMEOUT_MS,
                DEFAULT_TIMEOUT_MS
        )) {
            final byte[] bytes = readLimited(response.getBody(), MAX_RESPONSE_BYTES);
            return new JSONObject()
                    .put("status", response.getStatus())
                    .put("statusText", "")
                    .put("headers", new JSONObject(response.getHeaders()))
                    .put("body", new String(bytes, StandardCharsets.UTF_8));
        }
    }

    private String sideSetting(final int appId, final String key, final String fallback) {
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
                                         final JSONObject response,
                                         final int watchPort) {
        final byte[] json = response.toString().getBytes(StandardCharsets.UTF_8);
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
            final String deviceName = getSupport().getDevice() == null
                    ? "device" : getSupport().getDevice().getAliasOrName();
            ZeppOsConsole.INSTANCE.append("[" + deviceName + "] TX 00a0  side-service response ("
                    + json.length + " bytes)");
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
