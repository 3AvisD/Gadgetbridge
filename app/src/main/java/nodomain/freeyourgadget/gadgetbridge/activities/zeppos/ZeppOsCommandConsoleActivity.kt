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
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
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
    private lateinit var presetSpinner: Spinner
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
        presetSpinner = findViewById(R.id.consolePresetSpinner)
        log = findViewById(R.id.consoleLog)
        logScroll = findViewById(R.id.consoleLogScroll)

        val presets = buildPresets()
        presetSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presets.map { it.label }
        )
        findViewById<Button>(R.id.consolePresetLoad).setOnClickListener {
            val preset = presets.getOrNull(presetSpinner.selectedItemPosition) ?: return@setOnClickListener
            applyPreset(preset.body, preset.endpoint)
        }
        applyPreset(presets[0].body, presets[0].endpoint)

        findViewById<Button>(R.id.consoleRun).setOnClickListener { runScript() }
        findViewById<Button>(R.id.consoleClear).setOnClickListener { ZeppOsConsole.clear() }
        findViewById<Button>(R.id.consoleShare).setOnClickListener { shareLog() }
        ZeppOsConsole.output.observe(this) { text ->
            log.text = text
            logScroll.post { logScroll.smoothScrollTo(0, log.height) }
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

    private fun applyPreset(body: String, endpointValue: String = "0025") {
        endpoint.setText(endpointValue)
        encrypted.isChecked = false
        delay.setText("500")
        script.setText(body)
    }

    private data class ConsolePreset(val label: String, val endpoint: String, val body: String)

    private fun buildPresets(): List<ConsolePreset> = listOf(
        ConsolePreset(getString(R.string.zepp_os_console_preset_desc), "0025", "interpret=grsp\ngrsp_desc"),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_barometer), "0025",
            "interpret=grsp\ngrsp_desc\nwait=1000\ngrsp_start=barometer\nwait=10000\ngrsp_stop"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_motion), "0025",
            "interpret=grsp\ngrsp_desc\nwait=1000\ngrsp_start=gsensor,gyroscope,magnetic\nwait=10000\ngrsp_stop"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_ppg), "0025",
            "interpret=grsp\ngrsp_desc\nwait=1000\ngrsp_start=ppg_2pd,spo2_2pd\nwait=10000\ngrsp_stop"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_probe), "0025",
            "interpret=grsp\ngrsp_set=barometer,odr=1\ngrsp_sensor_cmd=1\nsend=03\nwait=3000\nsend=04\ngrsp_sensor_cmd=2\nsend=03\nwait=3000\nsend=04\ngrsp_sensor_cmd=0"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_raw), "0025",
            "interpret=grsp\nraw_sensor=on\nwait=5000\nraw_sensor=off"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_cmd), "0025",
            "interpret=grsp\nsend=00 00\nwait=1000\nsend=00 01\nwait=1000\nsend=05\nwait=1000"
        ),
        ConsolePreset(getString(R.string.zepp_os_console_preset_scan), "0025", "interpret=grsp\ngrsp_scan"),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_sweep), "0025",
            "interpret=grsp\nraw_notify=on\nraw_sweep\nraw_notify=off"
        ),
        ConsolePreset(getString(R.string.zepp_os_console_preset_stop), "0025", "interpret=grsp\ngrsp_stop"),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_files_root), "0030",
            "text=hm:fs+list=/"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_files_data), "0030",
            "text=hm:fs+list=/mnt/data"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_files_map), "0030",
            "text=hm:fs+list=/mnt/data/map"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_files_space), "0030",
            "text=hm:fs+space=/mnt/data"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_files_biocharge), "0030",
            "text=hm:fs+getfile=/mnt/data/health_biocharge_mins_data\nwait=5000"
        ),
        ConsolePreset(
            getString(R.string.zepp_os_console_preset_files_wake), "0030",
            "text=hm:fs+getfile=/mnt/data/health_biocharge_wakeup_data\nwait=5000"
        ),
    )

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
