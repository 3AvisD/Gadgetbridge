// Minimal Zepp OS app-side runtime shims for Gadgetbridge's experimental MVP.
// It runs the original app-side.js in a WebView and bridges the APIs it needs.
(function () {
  const g = globalThis;
  g.__gbTasks = Object.create(null);
  g.__gbPromises = Object.create(null);
  g.__gbNextId = 1;

  function nextId() {
    return "gb" + (g.__gbNextId++);
  }

  // --- minimal Buffer polyfill ------------------------------------------------
  function toBytes(value) {
    if (value instanceof Uint8Array) return value;
    if (value instanceof ArrayBuffer) return new Uint8Array(value);
    if (ArrayBuffer.isView(value)) return new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
    if (Array.isArray(value)) return new Uint8Array(value);
    if (typeof value === "string") return new TextEncoder().encode(value);
    return new Uint8Array(0);
  }
  const Buffer = {
    from: toBytes,
    alloc: function (size) { return new Uint8Array(size); },
    concat: function (list) {
      let total = 0;
      for (const item of list) total += item.length;
      const out = new Uint8Array(total);
      let offset = 0;
      for (const item of list) { out.set(item, offset); offset += item.length; }
      return out;
    },
    isBuffer: function (value) { return value instanceof Uint8Array; },
  };
  Uint8Array.prototype.toString = function (encoding) {
    if (encoding === "hex") {
      return Array.from(this, b => b.toString(16).padStart(2, "0")).join("");
    }
    return new TextDecoder().decode(this);
  };
  Uint8Array.prototype.readUInt8 = function (offset) { return this[offset] & 0xff; };
  Uint8Array.prototype.readUInt16LE = function (offset) { return (this[offset] & 0xff) | ((this[offset + 1] & 0xff) << 8); };
  Uint8Array.prototype.readUInt32LE = function (offset) {
    return ((this[offset] & 0xff) | ((this[offset + 1] & 0xff) << 8) |
      ((this[offset + 2] & 0xff) << 16) | ((this[offset + 3] & 0xff) << 24)) >>> 0;
  };
  Uint8Array.prototype.writeUInt8 = function (value, offset) { this[offset] = value & 0xff; return offset + 1; };
  Uint8Array.prototype.writeUInt16LE = function (value, offset) {
    this[offset] = value & 0xff; this[offset + 1] = (value >>> 8) & 0xff; return offset + 2;
  };
  Uint8Array.prototype.writeUInt32LE = function (value, offset) {
    this[offset] = value & 0xff; this[offset + 1] = (value >>> 8) & 0xff;
    this[offset + 2] = (value >>> 16) & 0xff; this[offset + 3] = (value >>> 24) & 0xff;
    return offset + 4;
  };
  Uint8Array.prototype.copy = function (target, targetStart, sourceStart, sourceEnd) {
    targetStart = targetStart || 0;
    sourceStart = sourceStart || 0;
    sourceEnd = sourceEnd === undefined ? this.length : sourceEnd;
    const slice = this.subarray(sourceStart, sourceEnd);
    target.set(slice, targetStart);
    return slice.length;
  };
  g.Buffer = Buffer;

  // --- logging ---------------------------------------------------------------
  const logger = {
    log: function () { Android.log(Array.from(arguments).map(String).join(" ")); },
    debug: function () { Android.log(Array.from(arguments).map(String).join(" ")); },
    info: function () { Android.log(Array.from(arguments).map(String).join(" ")); },
    warn: function () { Android.log(Array.from(arguments).map(String).join(" ")); },
    error: function () { Android.log(Array.from(arguments).map(String).join(" ")); },
  };
  g.Logger = { getLogger: function () { return logger; } };
  g.console = logger;

  // --- settings ---------------------------------------------------------------
  g.settings = {
    settingsStorage: {
      getItem: function (key) {
        const value = Android.settingsGet(String(key));
        return value === null || value === undefined ? null : value;
      },
      setItem: function (key, value) { Android.settingsSet(String(key), String(value)); },
      removeItem: function (key) { Android.settingsRemove(String(key)); },
      clear: function () { Android.settingsClear(); },
      toObject: function () {
        try { return JSON.parse(Android.settingsGetAll() || "{}"); } catch (_) { return {}; }
      },
    },
  };

  // --- http / fetch -----------------------------------------------------------
  g.fetch = function (input) {
    const options = typeof input === "string" ? { url: input, method: "GET" } : (input || {});
    return new Promise(function (resolve, reject) {
      const id = nextId();
      g.__gbPromises[id] = { resolve: resolve, reject: reject };
      const body = options.body === undefined || options.body === null
        ? ""
        : (typeof options.body === "string" ? options.body : JSON.stringify(options.body));
      Android.fetch(
        String(options.url || ""),
        String(options.method || "GET").toUpperCase(),
        JSON.stringify(options.headers || {}),
        body,
        id
      );
    });
  };

  g.network = {
    downloader: {
      downloadFile: function (options) {
        options = options || {};
        const task = { onSuccess: null, onFail: null, onProgress: null, onComplete: null };
        const id = nextId();
        g.__gbTasks[id] = task;
        Android.download(String(options.url || ""), String(options.filePath || ""),
          Number(options.timeout || 60000), id);
        return task;
      },
    },
  };

  g.image = {
    convert: function (options) {
      options = options || {};
      return new Promise(function (resolve, reject) {
        const id = nextId();
        g.__gbPromises[id] = { resolve: resolve, reject: reject };
        Android.convert(String(options.filePath || ""), String(options.targetFilePath || options.filePath || ""), id);
      });
    },
  };

  const transferInbox = {
    on: function () {}, off: function () {}, emit: function () {},
    getNextFile: function () { return null; },
  };
  const transferOutbox = {
    enqueueFile: function (path, params) {
      const task = { on: function () { return task; } };
      const id = nextId();
      g.__gbTasks[id] = task;
      Android.sendFile(String(path || ""), String((params && params.name) || path || "file.bin"),
        JSON.stringify(params || {}), id);
      return task;
    },
  };
  g.transferFile = { inbox: transferInbox, outbox: transferOutbox };

  // --- app-side lifecycle -----------------------------------------------------
  g.sideService = {
    appInfo: { app: { appName: "AppSide", appId: 0 } },
    launchReasons: { settingsChanged: false, fileTransfer: false },
    launchArgs: {},
  };
  g.getApp = function () { return { port2: 1004 }; };
  g.messaging = {
    peerSocket: {
      addListener: function () {}, removeListener: function () {}, send: function () {},
    },
  };

  g.AppSideService = function (config) {
    g.__appSide = config;
    // The wrapped app-side expects this.call/sendFile to reach the watch.
    config.call = function (payload) { Android.sendCall(JSON.stringify(payload || {})); };
    config.sendFile = function (path, params) { return transferOutbox.enqueueFile(path, params); };
    config.request = function () { return Promise.reject(new Error("request not available in MVP")); };
    if (typeof config.onInit === "function") {
      try { config.onInit.call(config); } catch (e) { logger.error("onInit: " + e); }
    }
  };

  // --- bridge entry points ----------------------------------------------------
  g.__gbHandleRequest = function (payloadJson) {
    let payload;
    try { payload = JSON.parse(payloadJson); } catch (e) { return; }
    const id = payload.id;
    const req = payload.req || {};
    const app = g.__appSide;
    function respond(error, result) {
      if (error) {
        Android.resolveRequest(id, JSON.stringify({ __error: String(error.message || error) }));
      } else {
        Android.resolveRequest(id, JSON.stringify({ result: result }));
      }
    }
    try {
      if (!app) throw new Error("app-side not loaded");
      const handler = app.__onRequest || app.onRequest;
      if (typeof handler !== "function") throw new Error("app-side has no onRequest");
      handler.call(app, req, respond);
    } catch (e) {
      respond(e);
    }
  };

  g.__gbHandleCall = function (payloadJson) {
    try {
      const payload = JSON.parse(payloadJson);
      const app = g.__appSide;
      const handler = app && (app.onCall || app.__onCall);
      if (typeof handler === "function") handler.call(app, payload);
    } catch (_) {}
  };

  g.__gbTaskSuccess = function (id, payloadJson) {
    const task = g.__gbTasks[id];
    delete g.__gbTasks[id];
    if (!task) return;
    let payload = payloadJson;
    try { payload = JSON.parse(payloadJson); } catch (_) {}
    try { if (task.onSuccess) task.onSuccess(payload); } catch (e) { logger.error(e); }
    try { if (task.onComplete) task.onComplete(payload); } catch (_) {}
  };

  g.__gbTaskFail = function (id, message) {
    const task = g.__gbTasks[id];
    delete g.__gbTasks[id];
    if (!task) return;
    try { if (task.onFail) task.onFail({ message: String(message || "failed") }); } catch (_) {}
    try { if (task.onComplete) task.onComplete(); } catch (_) {}
  };

  g.__gbPromiseResolve = function (id, payloadJson) {
    const pending = g.__gbPromises[id];
    delete g.__gbPromises[id];
    if (!pending) return;
    let payload = payloadJson;
    try { payload = JSON.parse(payloadJson); } catch (_) {}
    pending.resolve(payload);
  };

  g.__gbPromiseReject = function (id, message) {
    const pending = g.__gbPromises[id];
    delete g.__gbPromises[id];
    if (pending) pending.reject(new Error(String(message || "failed")));
  };
})();
