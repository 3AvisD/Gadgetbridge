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

import android.content.Intent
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

/**
 * Small console to send arbitrary Zepp OS 2021 payloads and inspect the responses.
 *
 * Script format (one directive per line):
 *   endpoint=000e
 *   encrypted=false
 *   delay=300
 *   send=0b
 *   send=05 01 02
 *   text=hm:fs+list=/mnt/data
 *   wait=1000
 */
class ZeppOsCommandConsoleActivity : AbstractGBActivity() {
    private lateinit var device: GBDevice
    private lateinit var endpoint: EditText
    private lateinit var encrypted: CheckBox
    private lateinit var delay: EditText
    private lateinit var script: EditText
    private lateinit var log: TextView
    private lateinit var logScroll: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        device = intent.getParcelableExtra(GBDevice.EXTRA_DEVICE) ?: run {
            finish()
            return
        }

        setContentView(R.layout.activity_zeppos_command_console)
        endpoint = findViewById(R.id.consoleEndpoint)
        encrypted = findViewById(R.id.consoleEncrypted)
        delay = findViewById(R.id.consoleDelay)
        script = findViewById(R.id.consoleScript)
        log = findViewById(R.id.consoleLog)
        logScroll = findViewById(R.id.consoleLogScroll)

        applyPreset("interpret=grsp\ngrsp_desc")

        findViewById<Button>(R.id.consoleRun).setOnClickListener { runScript() }
        findViewById<Button>(R.id.consoleClear).setOnClickListener { ZeppOsConsole.clear() }
        findViewById<Button>(R.id.consoleShare).setOnClickListener { shareLog() }
        findViewById<Button>(R.id.consolePresetDesc).setOnClickListener {
            applyPreset("interpret=grsp\ngrsp_desc")
        }
        findViewById<Button>(R.id.consolePresetBarometer).setOnClickListener {
            applyPreset(
                "interpret=grsp\n" +
                    "grsp_desc\n" +
                    "wait=1000\n" +
                    "grsp_start=barometer\n" +
                    "wait=10000\n" +
                    "grsp_stop"
            )
        }
        findViewById<Button>(R.id.consolePresetMotion).setOnClickListener {
            applyPreset(
                "interpret=grsp\n" +
                    "grsp_desc\n" +
                    "wait=1000\n" +
                    "grsp_start=gsensor,gyroscope,magnetic\n" +
                    "wait=10000\n" +
                    "grsp_stop"
            )
        }
        findViewById<Button>(R.id.consolePresetPpg).setOnClickListener {
            applyPreset(
                "interpret=grsp\n" +
                    "grsp_desc\n" +
                    "wait=1000\n" +
                    "grsp_start=ppg_2pd,spo2_2pd\n" +
                    "wait=10000\n" +
                    "grsp_stop"
            )
        }
        findViewById<Button>(R.id.consolePresetProbe).setOnClickListener {
            applyPreset(
                "interpret=grsp\n" +
                    "grsp_set=barometer,odr=1\n" +
                    "grsp_sensor_cmd=1\n" +
                    "send=03\n" +
                    "wait=3000\n" +
                    "send=04\n" +
                    "grsp_sensor_cmd=2\n" +
                    "send=03\n" +
                    "wait=3000\n" +
                    "send=04\n" +
                    "grsp_sensor_cmd=0"
            )
        }
        findViewById<Button>(R.id.consolePresetRaw).setOnClickListener {
            applyPreset(
                "interpret=grsp\n" +
                    "raw_sensor=on\n" +
                    "wait=5000\n" +
                    "raw_sensor=off"
            )
        }
        findViewById<Button>(R.id.consolePresetCmd).setOnClickListener {
            applyPreset(
                "interpret=grsp\n" +
                    "send=00 00\n" +
                    "wait=1000\n" +
                    "send=00 01\n" +
                    "wait=1000\n" +
                    "send=05\n" +
                    "wait=1000"
            )
        }
        findViewById<Button>(R.id.consolePresetScan).setOnClickListener {
            applyPreset("interpret=grsp\ngrsp_scan")
        }
        findViewById<Button>(R.id.consolePresetSweep).setOnClickListener {
            applyPreset(
                "interpret=grsp\n" +
                    "raw_notify=on\n" +
                    "raw_sweep\n" +
                    "raw_notify=off"
            )
        }
        findViewById<Button>(R.id.consolePresetStop).setOnClickListener {
            applyPreset("interpret=grsp\ngrsp_stop")
        }

        ZeppOsConsole.output.observe(this) { text ->
            log.text = text
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun shareLog() {
        val text = log.text.toString()
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.zepp_os_console_log_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.zepp_os_command_console))
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.zepp_os_console_share)))
    }

    private fun applyPreset(body: String) {
        endpoint.setText("0025")
        encrypted.isChecked = false
        delay.setText("500")
        script.setText(body)
    }

    private fun runScript() {
        val body = buildString {
            append("endpoint=").append(endpoint.text.toString().trim()).append('\n')
            append("encrypted=").append(encrypted.isChecked).append('\n')
            append("delay=").append(delay.text.toString().trim()).append('\n')
            append(script.text)
        }
        val options = Bundle().apply {
            putString("console_script", body)
        }
        GBApplication.deviceService(device).onTestNewFunction(options)
        Toast.makeText(this, R.string.zepp_os_console_started, Toast.LENGTH_SHORT).show()
    }
}
