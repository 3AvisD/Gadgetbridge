package nodomain.freeyourgadget.gadgetbridge.devices.hyperx

import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst.PREF_HYPERX_AUTO_POWER_OFF
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst.PREF_HYPERX_MIC_MONITORING
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst.PREF_HYPERX_VOICE_PROMPT
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSpecificSettingsScreen
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.dsl.DeviceSettingsSpec
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.dsl.ListEntry
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.dsl.deviceSettings
import nodomain.freeyourgadget.gadgetbridge.devices.AbstractBLClassicDeviceCoordinator
import nodomain.freeyourgadget.gadgetbridge.devices.DeviceCoordinator
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice
import nodomain.freeyourgadget.gadgetbridge.service.DeviceSupport
import nodomain.freeyourgadget.gadgetbridge.service.devices.hyperx.HyperXCloud3SWirelessSupport
import java.util.regex.Pattern

class HyperXCloud3SWirelessCoordinator : AbstractBLClassicDeviceCoordinator() {
    override fun getSupportedDeviceName(): Pattern = Pattern.compile("^HyperX Cloud III S Wireless$")

    override fun getManufacturer(): String = "HyperX"

    override fun createDeviceSupport(device: GBDevice): DeviceSupport = HyperXCloud3SWirelessSupport()

    override fun getDeviceNameResource(): Int = R.string.devicetype_hyperx_cloud_iii_s_wireless

    override fun getDefaultIconResource(): Int = R.drawable.ic_device_headphones

    override fun getDeviceKind(device: GBDevice): DeviceCoordinator.DeviceKind = DeviceCoordinator.DeviceKind.HEADPHONES

    override fun isExperimental(): Boolean = true

    override fun supportsOSBatteryLevel(device: GBDevice): Boolean = true

    override fun getDeviceSettings(device: GBDevice): DeviceSettingsSpec = deviceSettings {
        switchSetting(
            key = PREF_HYPERX_MIC_MONITORING,
            title = R.string.prefs_jabra_sidetone,
            icon = R.drawable.ic_microphone,
            // FIXME writing does not do anything
            enabled = false,
            connectedOnly = true,
        )
        switchSetting(
            key = PREF_HYPERX_VOICE_PROMPT,
            title = R.string.soundcore_voice_prompts,
            icon = R.drawable.ic_voice,
            // FIXME writing does not do anything
            enabled = false,
            connectedOnly = true,
        )
        list(
            key = PREF_HYPERX_AUTO_POWER_OFF,
            title = R.string.soundcore_auto_power_off_title,
            icon = R.drawable.ic_power_settings_new,
            entries = listOf(
                ListEntry.Res("0", R.string.off),
                ListEntry.Res("10", R.string.minutes_10),
                ListEntry.Res("20", R.string.minutes_20),
                ListEntry.Res("30", R.string.minutes_30),
            ),
            // FIXME writing does not do anything
            enabled = false,
            connectedOnly = true,
        )

        xmlScreen(
            DeviceSpecificSettingsScreen.CALLS_AND_NOTIFICATIONS,
            R.xml.devicesettings_headphones,
            connectedOnly = false,
        )
    }
}
