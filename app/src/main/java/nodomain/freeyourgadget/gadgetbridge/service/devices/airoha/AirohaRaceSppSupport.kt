package nodomain.freeyourgadget.gadgetbridge.service.devices.airoha

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventBatteryInfo
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventVersionInfo
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice
import nodomain.freeyourgadget.gadgetbridge.service.AbstractHeadphoneBTBRDeviceSupport
import nodomain.freeyourgadget.gadgetbridge.service.btbr.TransactionBuilder
import nodomain.freeyourgadget.gadgetbridge.service.btle.BLETypeConversions
import nodomain.freeyourgadget.gadgetbridge.util.GB
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

abstract class AirohaRaceSppSupport : AbstractHeadphoneBTBRDeviceSupport(LOG, BUFFER_SIZE) {
    private val handler = Handler(Looper.getMainLooper())
    private val packetBuffer: ByteBuffer = ByteBuffer.allocate(BUFFER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    private val requests = ArrayDeque<RaceRequest>()
    private var pendingRequest: RaceRequest? = null
    private val timeoutRunnable = Runnable { onRequestTimeout() }

    private val batteryPoll = object : Runnable {
        override fun run() {
            requestBattery(BATTERY_ROLE)
            if (devicePrefs.batteryPollingEnabled) {
                handler.postDelayed(this, devicePrefs.batteryPollingIntervalMinutes * 60 * 1000L)
            }
        }
    }

    init {
        addSupportedService(UUID_SERVICE_RACE_SPP)
    }

    protected abstract fun onRaceReady()

    override fun useAutoConnect(): Boolean = true

    override fun initializeDevice(builder: TransactionBuilder): TransactionBuilder {
        packetBuffer.clear()
        handler.post {
            handler.removeCallbacks(batteryPoll)
            handler.removeCallbacks(timeoutRunnable)
            requests.clear()
            pendingRequest = null
        }
        builder.setDeviceState(GBDevice.State.INITIALIZING)
        builder.run(Runnable {
            handler.post {
                requestBuildVersion()
            }
        })
        return builder
    }

    override fun dispose() {
        synchronized(ConnectionMonitor) {
            handler.removeCallbacksAndMessages(null)
            super.dispose()
        }
    }

    override fun onSocketRead(data: ByteArray) {
        LOG.debug("Got RACE data: {}", GB.hexdump(data))
        if (data.size > packetBuffer.remaining()) {
            LOG.warn("RACE buffer full, dropping {} bytes", packetBuffer.position())
            packetBuffer.clear()
        }
        packetBuffer.put(data)
        packetBuffer.flip()

        while (packetBuffer.hasRemaining()) {
            val start = packetBuffer.position()
            val packet = RacePacket.decode(packetBuffer)
            if (packet != null) {
                handler.post { handlePacket(packet) }
            } else if (packetBuffer.position() == start) {
                // Incomplete packet
                break
            }
        }

        packetBuffer.compact()
    }

    /**
     * Request the battery level of a role. The level arrives in an indication.
     */
    protected fun requestBattery(role: Int) {
        sendRequest(RACE_GET_BATTERY, byteArrayOf(role.toByte()), RaceType.INDICATION) { reply ->
            if (reply != null) {
                handleBatteryIndication(reply)
            }
        }
    }

    /**
     * Read the value of an MMI common config module. The callback receives null on failure.
     */
    protected fun readMmiConfig(moduleId: Int, onValue: (ByteArray?) -> Unit) {
        LOG.debug("Reading MMI config module {}", moduleId)
        sendRequest(RACE_GET_MMI_COMMON_CONFIG, moduleIdBytes(moduleId), RaceType.RESPONSE) { reply ->
            if (reply == null) {
                LOG.error("Failed to read MMI config module {}", moduleId)
            }
            // [status, module_id_le16, value...]
            val payload = reply?.payload
            if (payload == null || payload.size < 3 || u16le(payload, 1) != moduleId) {
                LOG.warn("Invalid response for MMI config module {}: {}", moduleId, reply)
                onValue(null)
                return@sendRequest
            }
            val value = payload.copyOfRange(3, payload.size)
            LOG.debug("Got MMI config module {} = {}", moduleId, GB.hexdump(value))
            onValue(value)
        }
    }

    /**
     * Write the value of an MMI common config module.
     */
    protected fun writeMmiConfig(moduleId: Int, value: ByteArray, onDone: (Boolean) -> Unit) {
        LOG.debug("Writing MMI config module {} = {}", moduleId, GB.hexdump(value))
        sendRequest(RACE_SET_MMI_COMMON_CONFIG, moduleIdBytes(moduleId) + value, RaceType.RESPONSE) { reply ->
            if (reply == null) {
                LOG.error("Failed to write MMI config module {}", moduleId)
            }
            onDone(reply != null)
        }
    }

    private fun requestBuildVersion() {
        sendRequest(RACE_GET_BUILD_VERSION, byteArrayOf(), RaceType.RESPONSE) { reply ->
            val version = reply?.let { parseBuildVersion(it) } ?: run {
                LOG.warn("Failed to read build version: {}", reply)
                // TODO maybe disconnect?
                return@sendRequest
            }
            LOG.debug("Got build version: {}", version)
            evaluateGBDeviceEvent(GBDeviceEventVersionInfo().apply {
                fwVersion = version
            })

            if (useOsBatteryLevel()) {
                readOsBatteryLevel()
            } else {
                batteryPoll.run()
            }

            onRaceReady()
        }
    }

    private fun handleBatteryIndication(packet: RacePacket) {
        val (role, level) = parseBatteryIndication(packet) ?: run {
            LOG.warn("Invalid battery indication: {}", packet)
            return
        }
        LOG.debug("Battery for role {}: {}%", role, level)
        val event = GBDeviceEventBatteryInfo()
        event.batteryIndex = role
        event.level = level
        evaluateGBDeviceEvent(event)
    }

    private fun useOsBatteryLevel(): Boolean = device.deviceCoordinator.supportsOSBatteryLevel(device)

    /**
     * Read the current OS battery level. Later changes are sent directly to BluetoothStateChangeReceiver.
     */
    @SuppressLint("MissingPermission", "DiscouragedPrivateApi")
    private fun readOsBatteryLevel() {
        val level = try {
            val remoteDevice = bluetoothAdapter.getRemoteDevice(device.address)
            BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(remoteDevice) as Int
        } catch (e: Exception) {
            LOG.warn("Failed to read the OS battery level", e)
            return
        }
        LOG.debug("OS battery level: {}", level)
        if (level in 0..100) {
            evaluateGBDeviceEvent(GBDeviceEventBatteryInfo().apply { this.level = level })
        }
    }

    private fun sendRequest(opcode: Int, payload: ByteArray, replyType: RaceType, onReply: (RacePacket?) -> Unit) {
        handler.post {
            requests.addLast(RaceRequest(RacePacket(RaceType.REQUEST, opcode, payload), replyType, onReply))
            sendNext()
        }
    }

    private fun sendNext() {
        if (pendingRequest != null) {
            LOG.trace("Not sending next - already have a pending request {}", pendingRequest)
            return
        }
        val request = requests.removeFirstOrNull() ?: return
        pendingRequest = request
        LOG.debug("Sending {}", request.packet)
        val builder = createTransactionBuilder("race_0x%04x".format(request.packet.opcode))
        builder.write(*request.packet.encode())
        builder.queue()
        handler.postDelayed(timeoutRunnable, REQUEST_TIMEOUT_MS)
    }

    private fun handlePacket(packet: RacePacket) {
        LOG.debug("Processing packet: {}", packet)

        val request = pendingRequest
        if (request != null && packet.opcode == request.packet.opcode) {
            if (packet.type == RaceType.RESPONSE && packet.status != 0) {
                LOG.warn("Request failed: {}", packet)
                completeRequest(null)
                return
            }
            if (packet.type == request.replyType) {
                completeRequest(packet)
                return
            }
            if (packet.type == RaceType.RESPONSE) {
                // The data will follow in an indication
                return
            }
        }
        if (packet.type == RaceType.INDICATION && packet.opcode == RACE_GET_BATTERY && !useOsBatteryLevel()) {
            handleBatteryIndication(packet)
            return
        }
        LOG.warn("Ignoring unknown packet: {}", packet)
    }

    private fun onRequestTimeout() {
        LOG.warn("Request timed out: {}", pendingRequest?.packet)
        completeRequest(null)
    }

    private fun completeRequest(reply: RacePacket?) {
        handler.removeCallbacks(timeoutRunnable)
        val request = pendingRequest ?: return
        pendingRequest = null
        request.onReply(reply)
        sendNext()
    }

    override fun onTestNewFunction(options: Bundle?) {
        mmiScan()
    }

    // The MMI config values of the last scan, by module ID. Null before the first scan.
    private var lastMmiScan: Map<Int, String>? = null

    private fun mmiScan() {
        val previous = lastMmiScan?.takeIf { it.isNotEmpty() }
        val moduleIds = previous?.keys?.toList() ?: (0..63).toList()
        val values = sortedMapOf<Int, String?>()
        for (moduleId in moduleIds) {
            readMmiConfig(moduleId) { value ->
                values[moduleId] = value?.let { GB.hexdump(it) }
                if (values.size == moduleIds.size) {
                    onMmiScanDone(previous, values)
                }
            }
        }
    }

    private fun onMmiScanDone(previous: Map<Int, String>?, values: Map<Int, String?>) {
        val answered = values.filterValues { it != null }
            .mapValues { it.value!! }
            .toSortedMap()

        val text = if (previous == null) {
            answered.entries.joinToString("\n") { "${it.key} = ${it.value}" }
        } else {
            previous.entries
                .filter { values[it.key] != it.value }
                .joinToString("\n") { "${it.key}: ${it.value} -> ${values[it.key] ?: "failed"}" }
                .ifEmpty { "No changes" }
        }

        // Keep the module IDs from the first scan, even if a later read fails
        lastMmiScan = (previous ?: emptyMap()) + answered

        LOG.debug("MMI config scan:\n{}", text)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("MMI config", text))
        GB.toast(context, context.getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT, GB.INFO)
    }

    companion object {
        private val LOG = LoggerFactory.getLogger(AirohaRaceSppSupport::class.java)

        val UUID_SERVICE_RACE_SPP: UUID = UUID.fromString("00000000-0000-0000-0099-aabbccddeeff")

        private const val BUFFER_SIZE = 1024
        private const val REQUEST_TIMEOUT_MS = 500L

        const val RACE_GET_BATTERY = 0x0CD6
        const val RACE_GET_BUILD_VERSION = 0x1E08
        const val RACE_SET_MMI_COMMON_CONFIG = 0x2C82
        const val RACE_GET_MMI_COMMON_CONFIG = 0x2C83

        private const val BATTERY_ROLE = 0

        /**
         * Parse a battery indication [status, role, level].
         * Returns a [role, level] pair.
         */
        fun parseBatteryIndication(packet: RacePacket): Pair<Int, Int>? {
            val payload = packet.payload
            if (payload.size < 3 || packet.status != 0) {
                return null
            }
            val level = payload[2].toInt() and 0xFF
            return if (level > 100) null else Pair(payload[1].toInt() and 0xFF, level)
        }

        /**
         * Parse a build version response [status, ASCII...]. Zero-padding is discarded.
         */
        fun parseBuildVersion(packet: RacePacket): String? {
            if (packet.status != 0) {
                return null
            }
            val version = String(packet.payload, 1, packet.payload.size - 1, Charsets.US_ASCII)
                .replace("\u0000", "")
                .trim()
            return version.ifEmpty { null }
        }

        fun u16le(bytes: ByteArray, offset: Int): Int = BLETypeConversions.toUint16(bytes, offset)

        private fun moduleIdBytes(moduleId: Int): ByteArray = BLETypeConversions.fromUint16(moduleId)
    }

    private class RaceRequest(
        val packet: RacePacket,
        val replyType: RaceType,
        val onReply: (RacePacket?) -> Unit,
    )
}
