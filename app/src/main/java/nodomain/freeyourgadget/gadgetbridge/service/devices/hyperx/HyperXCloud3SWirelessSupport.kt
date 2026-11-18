package nodomain.freeyourgadget.gadgetbridge.service.devices.hyperx

import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst.PREF_HYPERX_AUTO_POWER_OFF
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst.PREF_HYPERX_MIC_MONITORING
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst.PREF_HYPERX_VOICE_PROMPT
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventUpdatePreferences
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice
import nodomain.freeyourgadget.gadgetbridge.service.devices.airoha.AirohaRaceSppSupport
import org.slf4j.LoggerFactory

class HyperXCloud3SWirelessSupport : AirohaRaceSppSupport() {
    // Last values read from or written to the headset. A write changes only the known bytes.
    private var voicePromptValue: ByteArray? = null
    private var autoPowerOffValue: ByteArray? = null
    private var micMonitoringValue: ByteArray? = null

    override fun onRaceReady() {
        readMmiConfig(MODULE_VOICE_PROMPT) { value ->
            val deviceOn = value?.let { decodeVoicePrompt(it) } ?: run {
                LOG.warn("Failed to decode voice prompt")
                return@readMmiConfig
            }
            voicePromptValue = value
            storePreference(PREF_HYPERX_VOICE_PROMPT, deviceOn)
        }

        readMmiConfig(MODULE_MIC_MONITORING) { value ->
            val deviceOn = value?.let { decodeMicMonitoring(it) } ?: run {
                LOG.warn("Failed to decode mic monitoring")
                return@readMmiConfig
            }
            micMonitoringValue = value
            storePreference(PREF_HYPERX_MIC_MONITORING, deviceOn)
        }

        readMmiConfig(MODULE_AUTO_POWER_OFF) { value ->
            val deviceMinutes = value?.let { decodeAutoPowerOff(it) } ?: run {
                LOG.warn("Failed to decode auto power off")
                // TODO disconnect?
                return@readMmiConfig
            }
            autoPowerOffValue = value
            storePreference(PREF_HYPERX_AUTO_POWER_OFF, deviceMinutes.toString())

            device.setUpdateState(GBDevice.State.INITIALIZED, context)
        }
    }

    override fun onSendConfiguration(config: String) {
        when (config) {
            PREF_HYPERX_VOICE_PROMPT -> writeVoicePrompt()
            PREF_HYPERX_AUTO_POWER_OFF -> writeAutoPowerOff()
            PREF_HYPERX_MIC_MONITORING -> writeMicMonitoring()
            else -> super.onSendConfiguration(config)
        }
    }

    private fun writeVoicePrompt() {
        val current = voicePromptValue ?: run {
            LOG.warn("Voice prompt not yet read from the headset")
            return
        }
        val newValue = encodeVoicePrompt(current, devicePrefs.getBoolean(PREF_HYPERX_VOICE_PROMPT, true))
        // FIXME writing does not seem to actually do anything
        //writeMmiConfig(MODULE_VOICE_PROMPT, newValue) { ok ->
        //    if (ok) voicePromptValue = newValue
        //}
    }

    private fun writeMicMonitoring() {
        val current = micMonitoringValue ?: run {
            LOG.warn("Mic monitoring not yet read from the headset")
            return
        }
        val newValue = encodeMicMonitoring(current, devicePrefs.getBoolean(PREF_HYPERX_MIC_MONITORING, false))
        // FIXME writing does not seem to actually do anything on this headset
        //writeMmiConfig(MODULE_MIC_MONITORING, newValue) { ok ->
        //    if (ok) micMonitoringValue = newValue
        //}
    }

    private fun writeAutoPowerOff() {
        val current = autoPowerOffValue ?: run {
            LOG.warn("Auto power off not yet read from the headset")
            return
        }
        val minutes = devicePrefs.getString(PREF_HYPERX_AUTO_POWER_OFF, null)?.toIntOrNull() ?: run {
            LOG.warn("Invalid auto power off preference")
            return
        }
        val newValue = encodeAutoPowerOff(current, minutes)
        // FIXME writing does not seem to actually do anything on this headset
        //writeMmiConfig(MODULE_AUTO_POWER_OFF, newValue) { ok ->
        //    if (ok) autoPowerOffValue = newValue
        //}
    }

    private fun storePreference(key: String, value: Any) {
        LOG.debug("Storing {} = {} from the headset", key, value)
        evaluateGBDeviceEvent(GBDeviceEventUpdatePreferences(key, value))
    }

    companion object {
        private val LOG = LoggerFactory.getLogger(HyperXCloud3SWirelessSupport::class.java)

        private const val MODULE_AUTO_POWER_OFF = 1
        private const val MODULE_VOICE_PROMPT = 6
        private const val MODULE_MIC_MONITORING = 7

        private const val ON = 0xFFFF
        private const val AUTO_POWER_OFF_DISABLED = 0x7AC0

        /**
         * Voice prompt value (state_u16le). Zero is off.
         */
        fun decodeVoicePrompt(value: ByteArray): Boolean? =
            if (value.size < 2) null else u16le(value, 0) != 0

        fun encodeVoicePrompt(current: ByteArray, on: Boolean): ByteArray =
            current.copyOf().also { putU16le(it, 0, enabledValue(current, 0, on)) }

        /**
         * Mic monitoring value: (state_u8). Zero is off.
         */
        fun decodeMicMonitoring(value: ByteArray): Boolean? =
            if (value.isEmpty()) null else value[0].toInt() != 0

        fun encodeMicMonitoring(current: ByteArray, on: Boolean): ByteArray =
            current.copyOf().also { it[0] = if (on) 1 else 0 }

        /**
         * Auto power off value: (unknown_u16le, unknown_u16le, unknown_u16le, timeout_seconds_u16le).
         * Returns the timeout in minutes, or 0 when it is off.
         */
        fun decodeAutoPowerOff(value: ByteArray): Int? {
            if (value.size < 8) {
                return null
            }
            val seconds = u16le(value, 6)
            return if (seconds == AUTO_POWER_OFF_DISABLED) 0 else seconds / 60
        }

        fun encodeAutoPowerOff(current: ByteArray, minutes: Int): ByteArray = current.copyOf().also {
            putU16le(it, 6, if (minutes > 0) minutes * 60 else AUTO_POWER_OFF_DISABLED)
        }

        // Keep the "on" value from the headset, since we do not know if it accepts other values
        private fun enabledValue(current: ByteArray, offset: Int, on: Boolean): Int {
            if (!on) {
                return 0
            }
            val currentValue = u16le(current, offset)
            return if (currentValue != 0) currentValue else ON
        }

        private fun putU16le(bytes: ByteArray, offset: Int, value: Int) {
            bytes[offset] = (value and 0xFF).toByte()
            bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
    }
}
