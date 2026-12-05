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
package nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

/**
 * Shared log between the Zepp OS command console activity and the device support.
 */
object ZeppOsConsole {
    private const val MAX_LENGTH = 200_000
    private const val REFRESH_MS = 100L

    private val buffer = StringBuilder()
    private val log = MutableLiveData("")
    private val handler = Handler(Looper.getMainLooper())
    private var publishScheduled = false

    private val publish = Runnable {
        synchronized(this) {
            publishScheduled = false
            log.value = buffer.toString()
        }
    }

    val output: LiveData<String> get() = log

    @Synchronized
    fun append(line: String) {
        if (buffer.length > MAX_LENGTH) {
            buffer.delete(0, buffer.length - MAX_LENGTH / 2)
        }
        buffer.append(line).append('\n')
        if (!publishScheduled) {
            publishScheduled = true
            handler.postDelayed(publish, REFRESH_MS)
        }
    }

    @Synchronized
    fun clear() {
        buffer.setLength(0)
        handler.removeCallbacks(publish)
        publishScheduled = false
        log.value = ""
    }
}
