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

        script.setText(
            "endpoint=000e\n" +
                "encrypted=false\n" +
                "delay=300\n" +
                "send=0b\n" +
                "send=05"
        )

        findViewById<Button>(R.id.consoleRun).setOnClickListener { runScript() }
        findViewById<Button>(R.id.consoleClear).setOnClickListener { ZeppOsConsole.clear() }

        ZeppOsConsole.output.observe(this) { text ->
            log.text = text
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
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
