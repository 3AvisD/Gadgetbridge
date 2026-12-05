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

import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.activities.AbstractGBActivity
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsConsole
import nodomain.freeyourgadget.gadgetbridge.util.AndroidUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log-only GRSP sensor streaming screen.
 *
 * It reuses the developer terminal script engine and keeps a CSV copy of every line
 * received while streaming. Raw samples are diagnostic data, not a health metric.
 */
class ZeppOsSensorStreamActivity : AbstractGBActivity() {
    private lateinit var device: GBDevice
    private lateinit var log: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var odr: EditText
    private val csv = StringBuilder()
    private var lastLogLength = 0

    private val sensors = linkedMapOf(
        "gsensor" to R.id.sensorGsensor,
        "gyroscope" to R.id.sensorGyroscope,
        "magnetic" to R.id.sensorMagnetic,
        "barometer" to R.id.sensorBarometer,
        "ppg_2pd" to R.id.sensorPpg,
        "spo2_2pd" to R.id.sensorSpo2,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        device = intent.getParcelableExtra(GBDevice.EXTRA_DEVICE) ?: run {
            finish()
            return
        }

        setContentView(R.layout.activity_zeppos_sensor_stream)
        log = findViewById(R.id.sensorLog)
        logScroll = findViewById(R.id.sensorLogScroll)
        odr = findViewById(R.id.sensorOdr)

        val checkBoxes = sensors.mapValues { (_, id) -> findViewById<CheckBox>(id) }

        findViewById<Button>(R.id.sensorStart).setOnClickListener { startStream(checkBoxes) }
        findViewById<Button>(R.id.sensorStop).setOnClickListener { stopStream() }
        findViewById<Button>(R.id.sensorExport).setOnClickListener { exportCsv() }

        lastLogLength = ZeppOsConsole.output.value?.length ?: 0
        ZeppOsConsole.output.observe(this) { text ->
            if (text.length < lastLogLength) {
                lastLogLength = 0
            }
            if (text.length > lastLogLength) {
                val capturedAt = now()
                text.substring(lastLogLength)
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .forEach { line ->
                        csv.append(csvEscape(capturedAt))
                            .append(',')
                            .append(csvEscape(line))
                            .append('\n')
                    }
                lastLogLength = text.length
            }
            log.text = text
            logScroll.post { logScroll.smoothScrollTo(0, log.height) }
        }
    }

    private fun startStream(checkBoxes: Map<String, CheckBox>) {
        val selected = checkBoxes.filterValues { it.isChecked }.keys
        if (selected.isEmpty()) {
            Toast.makeText(this, R.string.zepp_os_sensor_stream_no_sensors, Toast.LENGTH_SHORT).show()
            return
        }

        val odrValue = odr.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: 1
        ZeppOsConsole.clear()
        csv.clear()
        lastLogLength = 0

        val script = buildString {
            append("endpoint=0025\n")
            append("encrypted=false\n")
            append("delay=500\n")
            append("interpret=grsp\n")
            append("grsp_desc\n")
            append("wait=1000\n")
            append("grsp_start=")
            append(selected.joinToString(","))
            append(",odr=")
            append(odrValue)
        }
        runScript(script)
    }

    private fun stopStream() {
        runScript(
            "endpoint=0025\n" +
                "encrypted=false\n" +
                "delay=500\n" +
                "interpret=grsp\n" +
                "grsp_stop"
        )
    }

    private fun runScript(script: String) {
        val options = Bundle().apply { putString("console_script", script) }
        GBApplication.deviceService(device).onTestNewFunction(options)
        Toast.makeText(this, R.string.zepp_os_console_started, Toast.LENGTH_SHORT).show()
    }

    private fun exportCsv() {
        if (csv.isEmpty()) {
            Toast.makeText(this, R.string.zepp_os_sensor_stream_no_log, Toast.LENGTH_SHORT).show()
            return
        }

        val content = "captured_at,line\n$csv"
        try {
            AndroidUtils.shareBytesAsFile(
                this,
                "zepp-os-sensors-${System.currentTimeMillis()}.csv",
                content.toByteArray(Charsets.UTF_8),
                "text/csv"
            )
        } catch (e: Exception) {
            Toast.makeText(this, R.string.zepp_os_sensor_stream_export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun now(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())

    private fun csvEscape(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""
}
