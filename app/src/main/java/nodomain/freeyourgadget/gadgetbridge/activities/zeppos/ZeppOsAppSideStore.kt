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

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Experimental app-side bundle store.
 *
 * A .zab is a ZIP containing one or more .zpk files. Each .zpk contains
 * device.zip and app-side.zip. This store extracts app-side/app-side.js and
 * keeps a small registry so the user can enable, disable or remove it.
 */
object ZeppOsAppSideStore {
    data class Entry(
        val appId: Int,
        val name: String,
        val version: String,
        val enabled: Boolean,
        val directory: File,
    ) {
        val appSideFile: File get() = File(directory, "app-side.js")
    }

    private fun root(context: Context): File =
        File(context.filesDir, "zepp_app_side").apply { mkdirs() }

    private fun registry(context: Context): File = File(root(context), "registry.json")

    private fun readRegistry(context: Context): JSONArray {
        val file = registry(context)
        if (!file.exists()) return JSONArray()
        return try {
            JSONArray(file.readText())
        } catch (e: Exception) {
            JSONArray()
        }
    }

    private fun writeRegistry(context: Context, entries: JSONArray) {
        registry(context).writeText(entries.toString(2))
    }

    fun list(context: Context): List<Entry> {
        val array = readRegistry(context)
        val result = ArrayList<Entry>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val appId = item.optInt("appId", 0)
            if (appId == 0) continue
            val directory = File(root(context), appId.toString())
            result.add(
                Entry(
                    appId = appId,
                    name = item.optString("name", "App $appId"),
                    version = item.optString("version", ""),
                    enabled = item.optBoolean("enabled", false),
                    directory = directory,
                )
            )
        }
        return result.sortedBy { it.name.lowercase() }
    }

    fun get(context: Context, appId: Int): Entry? = list(context).firstOrNull { it.appId == appId }

    fun isEnabled(context: Context, appId: Int): Boolean =
        get(context, appId)?.enabled == true

    fun setEnabled(context: Context, appId: Int, enabled: Boolean) {
        val array = readRegistry(context)
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            // MVP: only one app-side runtime can be active at a time.
            item.put("enabled", enabled && item.optInt("appId", 0) == appId)
        }
        writeRegistry(context, array)
    }

    fun remove(context: Context, appId: Int) {
        val array = readRegistry(context)
        val next = JSONArray()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optInt("appId", 0) != appId) next.put(item)
        }
        writeRegistry(context, next)
        File(root(context), appId.toString()).deleteRecursively()
    }

    fun readAppSide(context: Context, appId: Int): String? {
        val entry = get(context, appId) ?: return null
        return try {
            entry.appSideFile.readText()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Imports a .zab selected by the user. The file is first copied to a
     * temporary file because ZipFile needs random access.
     */
    fun importZab(context: Context, uri: Uri): Entry {
        val temp = File.createTempFile("zepp-app-side-", ".zab", context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            } ?: throw IllegalArgumentException("Cannot open $uri")

            ZipFile(temp).use { zab ->
                val zpkNames = zab.entries().toList()
                    .map { it.name }
                    .filter { it.endsWith(".zpk", ignoreCase = true) }
                if (zpkNames.isEmpty()) {
                    throw IllegalArgumentException("No .zpk found in the .zab")
                }

                for (zpkName in zpkNames) {
                    val zpkBytes = zab.getInputStream(zab.getEntry(zpkName)).use { it.readBytes() }
                    val appSide = extractAppSide(zpkBytes) ?: continue
                    return save(context, appSide)
                }
            }
            throw IllegalArgumentException("No app-side.zip found in the .zab")
        } finally {
            temp.delete()
        }
    }

    private data class Extracted(
        val appId: Int,
        val name: String,
        val version: String,
        val appJson: String,
        val appSideJs: String,
    )

    private fun extractAppSide(zpkBytes: ByteArray): Extracted? {
        var appSideZip: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(zpkBytes)).use { zpk ->
            var entry: ZipEntry? = zpk.nextEntry
            while (entry != null) {
                if (entry.name.endsWith("app-side.zip", ignoreCase = true)) {
                    appSideZip = zpk.readBytes()
                    break
                }
                entry = zpk.nextEntry
            }
        }
        val sideBytes = appSideZip ?: return null

        var appJsonText: String? = null
        var appSideJs: String? = null
        ZipInputStream(ByteArrayInputStream(sideBytes)).use { side ->
            var entry: ZipEntry? = side.nextEntry
            while (entry != null) {
                when {
                    entry.name == "app.json" -> appJsonText = side.readBytes().toString(Charsets.UTF_8)
                    entry.name == "app-side.js" -> appSideJs = side.readBytes().toString(Charsets.UTF_8)
                }
                entry = side.nextEntry
            }
        }

        val jsonText = appJsonText ?: return null
        val js = appSideJs ?: return null
        val json = JSONObject(jsonText)
        val app = json.optJSONObject("app") ?: JSONObject()
        val appId = app.optInt("appId", 0)
        if (appId == 0) return null
        val name = app.optString("appName", "App $appId")
        val versionObject = app.optJSONObject("version") ?: JSONObject()
        val version = versionObject.optString("name", "")
        return Extracted(appId, name, version, jsonText, js)
    }

    private fun save(context: Context, extracted: Extracted): Entry {
        val directory = File(root(context), extracted.appId.toString())
        directory.mkdirs()
        File(directory, "app-side.js").writeText(extracted.appSideJs)
        File(directory, "app.json").writeText(extracted.appJson)

        val array = readRegistry(context)
        var found = false
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optInt("appId", 0) == extracted.appId) {
                item.put("name", extracted.name)
                item.put("version", extracted.version)
                item.put("enabled", false)
                found = true
                break
            }
        }
        if (!found) {
            array.put(
                JSONObject()
                    .put("appId", extracted.appId)
                    .put("name", extracted.name)
                    .put("version", extracted.version)
                    .put("enabled", false)
            )
        }
        writeRegistry(context, array)
        return Entry(extracted.appId, extracted.name, extracted.version, false, directory)
    }

    private fun ByteArrayOutputStream.writeZipEntry(name: String, bytes: ByteArray) {
        // Kept for future export support.
    }
}
