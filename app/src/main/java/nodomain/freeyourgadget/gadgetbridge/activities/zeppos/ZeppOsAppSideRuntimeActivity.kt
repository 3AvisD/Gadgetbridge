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
package nodomain.freeyourgadget.gadgetbridge.activities.zeppos

import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.activities.AbstractGBActivity
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsAppsService
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Experimental, opt-in app-side runtime.
 *
 * It imports a .zab, extracts its app-side.js and runs it in a WebView with a
 * minimal set of Zepp OS shims. The screen must stay open while testing.
 */
class ZeppOsAppSideRuntimeActivity : AbstractGBActivity() {
    companion object {
        @Volatile
        private var instance: ZeppOsAppSideRuntimeActivity? = null

        @JvmStatic
        fun isEnabled(appId: Int): Boolean {
            val context = GBApplication.getContext() ?: return false
            return ZeppOsAppSideStore.isEnabled(context, appId)
        }

        @JvmStatic
        fun request(appId: Int, method: String, params: JSONObject?): JSONObject? {
            return instance?.requestBlocking(appId, method, params)
        }

        @JvmStatic
        fun call(appId: Int, payload: JSONObject) {
            instance?.callJs("__gbHandleCall", payload.toString())
        }
    }

    private lateinit var webView: WebView
    private lateinit var spinner: Spinner
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var enableSwitch: Switch
    private lateinit var removeButton: Button
    private lateinit var selectButton: Button
    private val executor = Executors.newSingleThreadExecutor()
    private val pending = ConcurrentHashMap<String, (String) -> Unit>()
    private val requestCounter = AtomicLong(1)
    private var entries: List<ZeppOsAppSideStore.Entry> = emptyList()
    private var currentAppId: Int = 0
    private var loaded = false
    private var loading = false
    private var updatingSwitch = false
    private var pageReady = false
    private var pendingEntry: ZeppOsAppSideStore.Entry? = null
    private var prefs: SharedPreferences? = null

    private val pickZab = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importZab(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        instance = this
        setupWebView()
        refreshEntries()
    }

    override fun onResume() {
        super.onResume()
        refreshEntries()
    }

    override fun onDestroy() {
        if (instance == this) instance = null
        loaded = false
        pending.clear()
        executor.shutdownNow()
        try { webView.destroy() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val title = TextView(this).apply {
            text = getString(R.string.zepp_os_app_side_runtime)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        }
        root.addView(title)

        val help = TextView(this).apply {
            text = getString(R.string.zepp_os_app_side_runtime_help)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(help)

        selectButton = Button(this).apply {
            text = getString(R.string.zepp_os_app_side_select_zab)
            setOnClickListener { pickZab.launch(arrayOf("*/*")) }
        }
        root.addView(selectButton)

        spinner = Spinner(this)
        root.addView(spinner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        statusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(statusView)

        enableSwitch = Switch(this).apply {
            text = getString(R.string.zepp_os_app_side_enable)
            setOnCheckedChangeListener { _, checked ->
                if (updatingSwitch) return@setOnCheckedChangeListener
                val entry = selectedEntry() ?: return@setOnCheckedChangeListener
                ZeppOsAppSideStore.setEnabled(this@ZeppOsAppSideRuntimeActivity, entry.appId, checked)
                if (checked) {
                    loadEntry(entry)
                } else {
                    unloadRuntime()
                    updateStatus()
                }
            }
        }
        root.addView(enableSwitch)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        removeButton = Button(this).apply {
            text = getString(R.string.delete)
            setOnClickListener {
                val entry = selectedEntry() ?: return@setOnClickListener
                ZeppOsAppSideStore.remove(this@ZeppOsAppSideRuntimeActivity, entry.appId)
                if (currentAppId == entry.appId) unloadRuntime()
                refreshEntries()
            }
        }
        buttons.addView(removeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val reloadButton = Button(this).apply {
            text = getString(R.string.refresh)
            setOnClickListener { refreshEntries() }
        }
        buttons.addView(reloadButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(buttons)

        logView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextIsSelectable(true)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val logScroll = ScrollView(this).apply {
            addView(logView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setBackgroundColor(0x22000000)
        }
        root.addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180)))

        webView = WebView(this)
        webView.visibility = android.view.View.INVISIBLE
        root.addView(webView, LinearLayout.LayoutParams(dp(1), dp(1)))

        setContentView(root)

        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                updateStatus()
                val entry = selectedEntry()
                if (entry != null && entry.enabled) {
                    loadEntry(entry)
                } else if (entry != null && currentAppId != 0 && currentAppId != entry.appId) {
                    unloadRuntime()
                }
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    private fun setupWebView() {
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.addJavascriptInterface(Bridge(), "Android")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
                pendingEntry?.let {
                    pendingEntry = null
                    loadEntry(it)
                }
            }
        }
        webView.loadDataWithBaseURL(null, "<html><body></body></html>", "text/html", "UTF-8", null)
    }

    private fun importZab(uri: Uri) {
        setStatus(getString(R.string.zepp_os_app_side_importing))
        executor.execute {
            try {
                val entry = ZeppOsAppSideStore.importZab(this, uri)
                ZeppOsAppSideStore.setEnabled(this, entry.appId, true)
                runOnUiThread {
                    refreshEntries()
                    appendLog("Imported ${entry.name} (${entry.appId})")
                    setStatus(getString(R.string.zepp_os_app_side_imported, entry.name))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setStatus(getString(R.string.zepp_os_app_side_import_failed, e.message ?: e.toString()))
                    appendLog("Import failed: $e")
                }
            }
        }
    }

    private fun refreshEntries() {
        entries = ZeppOsAppSideStore.list(this)
        val labels = entries.map { "${it.name} (${it.appId})" }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        if (entries.isEmpty()) {
            enableSwitch.isEnabled = false
            removeButton.isEnabled = false
            unloadRuntime()
            setStatus(getString(R.string.zepp_os_app_side_no_entries))
            return
        }
        enableSwitch.isEnabled = true
        removeButton.isEnabled = true
        val selected = selectedEntry()
        if (selected != null && selected.enabled) loadEntry(selected) else unloadRuntime()
        updateStatus()
    }

    private fun selectedEntry(): ZeppOsAppSideStore.Entry? =
        entries.getOrNull(spinner.selectedItemPosition)

    private fun updateStatus() {
        val entry = selectedEntry() ?: return
        updatingSwitch = true
        enableSwitch.isChecked = entry.enabled
        updatingSwitch = false
        prefs = getSharedPreferences("zepp_app_side_app_${entry.appId}", MODE_PRIVATE)
        val runtime = if (entry.enabled) {
            if (loaded && currentAppId == entry.appId) "runtime loaded" else "runtime not loaded"
        } else {
            "disabled"
        }
        setStatus(getString(R.string.zepp_os_app_side_entry_status, entry.name, entry.version, runtime))
    }

    private fun loadEntry(entry: ZeppOsAppSideStore.Entry) {
        if (!pageReady) {
            pendingEntry = entry
            return
        }
        if (loading || (loaded && currentAppId == entry.appId)) return
        loading = true
        val js = ZeppOsAppSideStore.readAppSide(this, entry.appId)
        if (js == null) {
            setStatus(getString(R.string.zepp_os_app_side_read_failed))
            return
        }
        currentAppId = entry.appId
        prefs = getSharedPreferences("zepp_app_side_app_${entry.appId}", MODE_PRIVATE)
        loaded = false
        appendLog("Loading ${entry.name} app-side (${js.length} bytes)")
        val shims = assets.open("app_side_runtime.js").bufferedReader().use { it.readText() }
        webView.evaluateJavascript(shims) {
            val info = "window.sideService.appInfo.app.appName = ${JSONObject.quote(entry.name)};" +
                "window.sideService.appInfo.app.appId = ${entry.appId};"
            webView.evaluateJavascript(info) {
                webView.evaluateJavascript(js) { result ->
                    loaded = true
                    loading = false
                    appendLog("app-side loaded: $result")
                    updateStatus()
                }
            }
        }
    }

    private fun unloadRuntime() {
        loaded = false
        loading = false
        currentAppId = 0
        prefs = null
        if (pageReady) {
            webView.evaluateJavascript("window.__appSide = null;", null)
        }
    }

    private fun requestBlocking(appId: Int, method: String, params: JSONObject?): JSONObject? {
        if (!loaded || currentAppId != appId || !pageReady) return null
        val id = "req" + requestCounter.getAndIncrement()
        val latch = CountDownLatch(1)
        val result = AtomicReference<JSONObject>()
        pending[id] = { json ->
            try { result.set(JSONObject(json)) } catch (e: Exception) {
                result.set(JSONObject().put("__error", e.toString()))
            }
            latch.countDown()
        }
        val req = JSONObject().put("method", method).put("params", params ?: JSONObject())
        val payload = JSONObject().put("id", id).put("req", req)
        runOnUiThread {
            webView.evaluateJavascript("window.__gbHandleRequest(${JSONObject.quote(payload.toString())});", null)
        }
        val finished = try { latch.await(60, TimeUnit.SECONDS) } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        pending.remove(id)
        if (!finished) {
            return JSONObject().put("__error", "app-side request timeout")
        }
        return result.get()
    }

    private fun callJs(function: String, payload: String) {
        if (!pageReady) return
        runOnUiThread {
            webView.evaluateJavascript("window.$function(${JSONObject.quote(payload)});", null)
        }
    }

    private fun callJsWithId(function: String, id: String, payload: String) {
        if (!pageReady) return
        runOnUiThread {
            webView.evaluateJavascript(
                "window.$function(${JSONObject.quote(id)}, ${JSONObject.quote(payload)});", null
            )
        }
    }

    private fun setStatus(text: String) {
        runOnUiThread { statusView.text = text }
    }

    private fun appendLog(text: String) {
        runOnUiThread {
            logView.append(text + "\n")
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun log(message: String) {
            appendLog(message)
        }

        @JavascriptInterface
        fun settingsGet(key: String): String? = prefs?.getString(key, null)

        @JavascriptInterface
        fun settingsSet(key: String, value: String) {
            prefs?.edit()?.putString(key, value)?.apply()
        }

        @JavascriptInterface
        fun settingsRemove(key: String) {
            prefs?.edit()?.remove(key)?.apply()
        }

        @JavascriptInterface
        fun settingsClear() {
            prefs?.edit()?.clear()?.apply()
        }

        @JavascriptInterface
        fun settingsGetAll(): String {
            val all = JSONObject()
            prefs?.all?.forEach { (key, value) -> all.put(key, value) }
            return all.toString()
        }

        @JavascriptInterface
        fun download(url: String, filePath: String, timeout: Int, id: String) {
            executor.execute {
                try {
                    val service = ZeppOsAppsService.INSTANCE
                        ?: throw IllegalStateException("Zepp OS service not connected")
                    service.appSideDownload(currentAppId, url, filePath, timeout)
                    callJsWithId("__gbTaskSuccess", id, JSONObject().put("filePath", filePath).toString())
                } catch (e: Exception) {
                    callJsWithId("__gbTaskFail", id, e.message ?: e.toString())
                }
            }
        }

        @JavascriptInterface
        fun convert(filePath: String, targetFilePath: String, id: String) {
            executor.execute {
                try {
                    val service = ZeppOsAppsService.INSTANCE
                        ?: throw IllegalStateException("Zepp OS service not connected")
                    val converted = service.appSideConvert(currentAppId, filePath, targetFilePath)
                    val result = JSONObject()
                        .put("filePath", filePath)
                        .put("targetFilePath", targetFilePath)
                        .put("size", converted.size)
                        .put("format", "watch-native")
                    callJsWithId("__gbPromiseResolve", id, result.toString())
                } catch (e: Exception) {
                    callJsWithId("__gbPromiseReject", id, e.message ?: e.toString())
                }
            }
        }

        @JavascriptInterface
        fun sendFile(filePath: String, name: String, params: String, id: String) {
            executor.execute {
                try {
                    val service = ZeppOsAppsService.INSTANCE
                        ?: throw IllegalStateException("Zepp OS service not connected")
                    val bytes = service.appSideReadFile(currentAppId, filePath)
                    val paramsJson = try { JSONObject(params) } catch (_: Exception) { JSONObject() }
                    val ok = service.appSideSendFile(currentAppId, name, bytes, paramsJson)
                    if (ok) callJsWithId("__gbTaskSuccess", id, "{}")
                    else callJsWithId("__gbTaskFail", id, "file transfer not enqueued")
                } catch (e: Exception) {
                    callJsWithId("__gbTaskFail", id, e.message ?: e.toString())
                }
            }
        }

        @JavascriptInterface
        fun sendCall(payload: String) {
            try {
                val service = ZeppOsAppsService.INSTANCE ?: return
                service.appSideSendCall(currentAppId, JSONObject(payload))
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun fetch(url: String, method: String, headers: String, body: String, id: String) {
            executor.execute {
                try {
                    val service = ZeppOsAppsService.INSTANCE
                        ?: throw IllegalStateException("Zepp OS service not connected")
                    val headersJson = try { JSONObject(headers) } catch (_: Exception) { JSONObject() }
                    val result = service.appSideFetch(url, method, headersJson, body)
                    callJsWithId("__gbPromiseResolve", id, result.toString())
                } catch (e: Exception) {
                    callJsWithId("__gbPromiseReject", id, e.message ?: e.toString())
                }
            }
        }

        @JavascriptInterface
        fun resolveRequest(id: String, json: String) {
            pending[id]?.invoke(json)
        }
    }
}
