/*  Copyright (C) 2022-2026 Daniel Dakhno, José Rebelo, Oleg Vasilev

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
package nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos;

import static nodomain.freeyourgadget.gadgetbridge.service.btle.BLETypeConversions.fromUint8;
import static nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsConfigService.ConfigArg.HEART_RATE_ALL_DAY_MONITORING;
import static nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsConfigService.ConfigArg.SLEEP_HIGH_ACCURACY_MONITORING;

import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.location.Location;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.activities.devicesettings.DeviceSettingsPreferenceConst;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventAppInfo;
import nodomain.freeyourgadget.gadgetbridge.capabilities.loyaltycards.LoyaltyCard;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventDisplayMessage;
import nodomain.freeyourgadget.gadgetbridge.deviceevents.GBDeviceEventScreenshot;
import nodomain.freeyourgadget.gadgetbridge.devices.huami.zeppos.ZeppOsMapsInstallHandler;
import nodomain.freeyourgadget.gadgetbridge.devices.huami.zeppos.ZeppOsMusicInstallItem;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.install.InstallItem;
import nodomain.freeyourgadget.gadgetbridge.install.InstallSession;
import nodomain.freeyourgadget.gadgetbridge.model.DeviceType;
import nodomain.freeyourgadget.gadgetbridge.model.RecordedDataTypes;
import nodomain.freeyourgadget.gadgetbridge.model.WorldClock;
import nodomain.freeyourgadget.gadgetbridge.service.AbstractBluetoothDeviceSupport;
import nodomain.freeyourgadget.gadgetbridge.service.SleepAsAndroidSender;
import nodomain.freeyourgadget.gadgetbridge.devices.huami.zeppos.ZeppOsCoordinator;
import nodomain.freeyourgadget.gadgetbridge.devices.huami.Huami2021Service;
import nodomain.freeyourgadget.gadgetbridge.devices.huami.HuamiService;
import nodomain.freeyourgadget.gadgetbridge.devices.huami.zeppos.ZeppOsAgpsInstallHandler;
import nodomain.freeyourgadget.gadgetbridge.devices.huami.zeppos.ZeppOsGpxRouteInstallHandler;
import nodomain.freeyourgadget.gadgetbridge.devices.miband.MiBandCoordinator;
import nodomain.freeyourgadget.gadgetbridge.externalevents.sleepasandroid.SleepAsAndroidAction;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDeviceApp;
import nodomain.freeyourgadget.gadgetbridge.model.Alarm;
import nodomain.freeyourgadget.gadgetbridge.model.CalendarEventSpec;
import nodomain.freeyourgadget.gadgetbridge.model.CallSpec;
import nodomain.freeyourgadget.gadgetbridge.model.CannedMessagesSpec;
import nodomain.freeyourgadget.gadgetbridge.model.Contact;
import nodomain.freeyourgadget.gadgetbridge.model.MusicSpec;
import nodomain.freeyourgadget.gadgetbridge.model.MusicStateSpec;
import nodomain.freeyourgadget.gadgetbridge.model.NotificationSpec;
import nodomain.freeyourgadget.gadgetbridge.model.Reminder;
import nodomain.freeyourgadget.gadgetbridge.service.btle.BLETypeConversions;
import nodomain.freeyourgadget.gadgetbridge.service.btle.GattCharacteristic;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.Huami2021ChunkedDecoder;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.Huami2021ChunkedEncoder;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.Huami2021Handler;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.HuamiDevicePrefs;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.HuamiFetcher;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ftp.ZeppOsFtpMapsUpload;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ftp.ZeppOsFtpMusicManager;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ftp.ZeppOsWifiFtpSession;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.operations.ZeppOsAgpsUpdateOperation;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.operations.ZeppOsFirmwareUpdateOperation;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.operations.ZeppOsGpxRouteUploadOperation;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsActivityFetchService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsAgpsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsAlarmsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsAssistantService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsAppsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsAuthenticationService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsBatteryService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsCalendarService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsCannedMessagesService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsConnectionService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsDeviceInfoService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsDisplayItemsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsFindDeviceService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsHeartRateService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsHttpService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsHybridChargeService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsLogsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsLoyaltyCardService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsMapsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsMusicService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsNotificationService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsRemindersService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsServicesService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsShortcutCardsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsConfigService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsContactsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsFileTransferService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsFtpServerService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsMorningUpdatesService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsPhoneService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsSilentModeService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsStepsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsTimeService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsUserInfoService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsVibrationPatternsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsVoiceMemosService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsWatchfaceService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsWeatherService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsWifiService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsWorkoutService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsWorldClocksService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.workouts.ZeppOsWorkoutTemplateUploader;
import nodomain.freeyourgadget.gadgetbridge.service.wifi.WifiSessionRegistry;
import nodomain.freeyourgadget.gadgetbridge.util.FileUtils;
import nodomain.freeyourgadget.gadgetbridge.util.GB;
import nodomain.freeyourgadget.gadgetbridge.util.Prefs;
import nodomain.freeyourgadget.gadgetbridge.util.RealtimeSamplesAggregator;
import nodomain.freeyourgadget.gadgetbridge.util.UriHelper;
import nodomain.freeyourgadget.gadgetbridge.util.audio.AudioInfo;

public class ZeppOsSupport extends AbstractBluetoothDeviceSupport
        implements Huami2021Handler, HuamiFetcher.HuamiFetchSupport, ZeppOsFileTransferService.DownloadCallback {
    private static final Logger LOG = LoggerFactory.getLogger(ZeppOsSupport.class);

    private final ZeppOsCommunicator communicator;

    // Keep track of whether the rawSensor is enabled
    private boolean rawSensor = false;
    private ScheduledExecutorService rawSensorScheduler;

    private int mMTU = 23;

    private final Huami2021ChunkedEncoder huami2021ChunkedEncoder = new Huami2021ChunkedEncoder(getMTU());
    private final Huami2021ChunkedDecoder huami2021ChunkedDecoder = new Huami2021ChunkedDecoder(this, true);

    private final HuamiFetcher fetcher = new HuamiFetcher(this);

    private SleepAsAndroidSender sleepAsAndroidSender;

    private ZeppOsFirmwareUpdateOperation firmwareUpdateOperation;

    private ZeppOsWifiFtpSession wifiFtpSession;
    private ExecutorService ftpExecutor;
    private final ExecutorService consoleExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean grspInterpret = false;
    private volatile boolean grspRawFull = false;
    private ZeppOsFtpMusicManager ftpMusicManager;

    // Services
    private final ZeppOsServicesService servicesService = new ZeppOsServicesService(this);
    private final ZeppOsAuthenticationService authenticationService = new ZeppOsAuthenticationService(this);
    private final ZeppOsFileTransferService fileTransferService = new ZeppOsFileTransferService(this);
    private final ZeppOsConfigService configService = new ZeppOsConfigService(this);
    private final ZeppOsAgpsService agpsService = new ZeppOsAgpsService(this);
    private final ZeppOsWifiService wifiService = new ZeppOsWifiService(this);
    private final ZeppOsFtpServerService ftpServerService = new ZeppOsFtpServerService(this);
    private final ZeppOsContactsService contactsService = new ZeppOsContactsService(this);
    private final ZeppOsMorningUpdatesService morningUpdatesService = new ZeppOsMorningUpdatesService(this);
    private final ZeppOsPhoneService phoneService = new ZeppOsPhoneService(this);
    private final ZeppOsShortcutCardsService shortcutCardsService = new ZeppOsShortcutCardsService(this);
    private final ZeppOsWatchfaceService watchfaceService = new ZeppOsWatchfaceService(this);
    private final ZeppOsAlarmsService alarmsService = new ZeppOsAlarmsService(this);
    private final ZeppOsCalendarService calendarService = new ZeppOsCalendarService(this);
    private final ZeppOsCannedMessagesService cannedMessagesService = new ZeppOsCannedMessagesService(this);
    private final ZeppOsNotificationService notificationService = new ZeppOsNotificationService(this, fileTransferService);
    private final ZeppOsAssistantService alexaService = new ZeppOsAssistantService(this, ZeppOsAssistantService.ENDPOINT_ALEXA);
    private final ZeppOsAssistantService zeppFlowService = new ZeppOsAssistantService(this, ZeppOsAssistantService.ENDPOINT_ZEPP_FLOW);
    private final ZeppOsLogsService logsService = new ZeppOsLogsService(this);
    private final ZeppOsAppsService appsService = new ZeppOsAppsService(this, fileTransferService);
    private final ZeppOsDisplayItemsService displayItemsService = new ZeppOsDisplayItemsService(this);
    private final ZeppOsHttpService httpService = new ZeppOsHttpService(this, fileTransferService);
    private final ZeppOsRemindersService remindersService = new ZeppOsRemindersService(this);
    private final ZeppOsLoyaltyCardService loyaltyCardService = new ZeppOsLoyaltyCardService(this);
    private final ZeppOsVoiceMemosService voiceMemosService = new ZeppOsVoiceMemosService(this);
    private final ZeppOsMapsService mapsService = new ZeppOsMapsService(this, httpService);
    private final ZeppOsMusicService musicService = new ZeppOsMusicService(this);
    private final ZeppOsFindDeviceService findDeviceService = new ZeppOsFindDeviceService(this);
    private final ZeppOsSilentModeService silentModeService = new ZeppOsSilentModeService(this);
    private final ZeppOsUserInfoService userInfoService = new ZeppOsUserInfoService(this);
    private final ZeppOsVibrationPatternsService vibrationPatternsService = new ZeppOsVibrationPatternsService(this);
    private final ZeppOsBatteryService batteryService = new ZeppOsBatteryService(this);
    private final ZeppOsHybridChargeService hybridChargeService = new ZeppOsHybridChargeService(this);
    private final ZeppOsWeatherService weatherService = new ZeppOsWeatherService(this);
    private final ZeppOsConnectionService connectionService = new ZeppOsConnectionService(this);
    private final ZeppOsWorldClocksService worldClocksService = new ZeppOsWorldClocksService(this);
    private final ZeppOsWorkoutService workoutService = new ZeppOsWorkoutService(this);
    private final ZeppOsHeartRateService heartRateService = new ZeppOsHeartRateService(this);
    private final ZeppOsStepsService stepsService = new ZeppOsStepsService(this);
    private final ZeppOsActivityFetchService activityFetchService = new ZeppOsActivityFetchService(this, fetcher);
    private final ZeppOsTimeService timeService = new ZeppOsTimeService(this);
    private final ZeppOsDeviceInfoService deviceInfoService = new ZeppOsDeviceInfoService(this);

    private final Set<Short> mSupportedServices = new HashSet<>();
    private final Map<Short, AbstractZeppOsService> mServiceMap = new LinkedHashMap<>() {{
        put(servicesService.getEndpoint(), servicesService);
        put(authenticationService.getEndpoint(), authenticationService);
        put(batteryService.getEndpoint(), batteryService);
        put(hybridChargeService.getEndpoint(), hybridChargeService);
        put(connectionService.getEndpoint(), connectionService);
        put(fileTransferService.getEndpoint(), fileTransferService);
        put(configService.getEndpoint(), configService);
        put(agpsService.getEndpoint(), agpsService);
        put(wifiService.getEndpoint(), wifiService);
        put(ftpServerService.getEndpoint(), ftpServerService);
        put(contactsService.getEndpoint(), contactsService);
        put(morningUpdatesService.getEndpoint(), morningUpdatesService);
        put(phoneService.getEndpoint(), phoneService);
        put(shortcutCardsService.getEndpoint(), shortcutCardsService);
        put(watchfaceService.getEndpoint(), watchfaceService);
        put(alarmsService.getEndpoint(), alarmsService);
        put(calendarService.getEndpoint(), calendarService);
        put(cannedMessagesService.getEndpoint(), cannedMessagesService);
        put(notificationService.getEndpoint(), notificationService);
        put(alexaService.getEndpoint(), alexaService);
        put(zeppFlowService.getEndpoint(), zeppFlowService);
        put(appsService.getEndpoint(), appsService);
        put(logsService.getEndpoint(), logsService);
        put(displayItemsService.getEndpoint(), displayItemsService);
        put(httpService.getEndpoint(), httpService);
        put(remindersService.getEndpoint(), remindersService);
        put(loyaltyCardService.getEndpoint(), loyaltyCardService);
        put(musicService.getEndpoint(), musicService);
        put(voiceMemosService.getEndpoint(), voiceMemosService);
        put(mapsService.getEndpoint(), mapsService);
        put(findDeviceService.getEndpoint(), findDeviceService);
        put(silentModeService.getEndpoint(), silentModeService);
        put(userInfoService.getEndpoint(), userInfoService);
        put(vibrationPatternsService.getEndpoint(), vibrationPatternsService);
        put(weatherService.getEndpoint(), weatherService);
        put(worldClocksService.getEndpoint(), worldClocksService);
        put(workoutService.getEndpoint(), workoutService);
        put(heartRateService.getEndpoint(), heartRateService);
        put(stepsService.getEndpoint(), stepsService);
        put(activityFetchService.getEndpoint(), activityFetchService);
        put(timeService.getEndpoint(), timeService);
        put(deviceInfoService.getEndpoint(), deviceInfoService);
    }};

    public ZeppOsSupport(final ZeppOsCommunicator communicator) {
        this.communicator = communicator;
    }

    @Override
    public void setContext(@NonNull final GBDevice gbDevice,
                           @NonNull final BluetoothAdapter btAdapter,
                           @NonNull final Context context) {
        super.setContext(gbDevice, btAdapter, context);
        sleepAsAndroidSender = new SleepAsAndroidSender(gbDevice);
        heartRateService.setSleepAsAndroidSender(sleepAsAndroidSender);
        final RealtimeSamplesAggregator realtimeSamplesAggregator = new RealtimeSamplesAggregator(getContext(), getDevice());
        heartRateService.setRealtimeSamplesAggregator(realtimeSamplesAggregator);
        stepsService.setRealtimeSamplesAggregator(realtimeSamplesAggregator);

        if (getCoordinator().supportsWifiFtp(gbDevice)) {
            wifiFtpSession = new ZeppOsWifiFtpSession(context, gbDevice, wifiService, ftpServerService);
            ftpExecutor = Executors.newSingleThreadExecutor();
            ftpMusicManager = new ZeppOsFtpMusicManager(this, wifiFtpSession, ftpExecutor);
            voiceMemosService.setFtpSession(wifiFtpSession, ftpExecutor);
            WifiSessionRegistry.register(gbDevice.getAddress(), wifiFtpSession);
        }
    }

    @Override
    public boolean connect() {
        // Nothing to do - connection is done in the communicator
        return true;
    }

    @Override
    public HuamiDevicePrefs getDevicePrefs() {
        return new HuamiDevicePrefs(GBApplication.getDeviceSpecificSharedPrefs(gbDevice.getAddress()), gbDevice);
    }

    @Override
    public void dispose() {
        consoleExecutor.shutdownNow();
        sleepAsAndroidSender.stopTracking();
        if (wifiFtpSession != null) {
            WifiSessionRegistry.unregister(gbDevice.getAddress(), wifiFtpSession);
            voiceMemosService.setFtpSession(null, null);
            ftpExecutor.shutdownNow();
            wifiFtpSession.dispose();
        }
        for (final Short endpoint : mSupportedServices) {
            if (mServiceMap.containsKey(endpoint)) {
                Objects.requireNonNull(mServiceMap.get(endpoint)).dispose();
            }
        }
    }

    @Override
    public boolean useAutoConnect() {
        return true;
    }

    protected void initializeDevice(final ZeppOsTransactionBuilder builder) {
        huami2021ChunkedEncoder.reset();
        huami2021ChunkedDecoder.reset();
        fetcher.reset();

        builder.setDeviceState(GBDevice.State.AUTHENTICATING);

        authenticationService.startAuthentication(builder);
    }

    @Override
    public void onSendConfiguration(final String config) {
        final Prefs prefs = getDevicePrefs();

        // Check if any of the services handles this config
        for (AbstractZeppOsService service : mServiceMap.values()) {
            if (service.onSendConfiguration(config, prefs)) {
                return;
            }
        }

        LOG.warn("Unhandled config {}", config);

        super.onSendConfiguration(config);
    }

    @Override
    public void onWeatherLocationAction(@Nullable Bundle options) {
        if (options == null) {
            return;
        }
        if (options.getBoolean("weather_locations", false)) {
            weatherService.requestLocations();
            return;
        }
        if (options.getBoolean("weather_settings", false)) {
            weatherService.requestSettings();
            return;
        }
        if (options.getBoolean("weather_update", false)) {
            weatherService.onSendWeather();
            return;
        }
        if (options.getBoolean("weather_refresh_all", false)) {
            weatherService.refreshAllWeather();
            return;
        }
        if (options.containsKey("weather_raw")) {
            weatherService.sendRaw(GB.hexStringToByteArray(options.getString("weather_raw", "")));
            return;
        }
        if (options.containsKey("weather_location_key")) {
            final String key = options.getString("weather_location_key", "");
            final String name = options.getString("weather_location_name", "");
            if (options.getBoolean("weather_location_default", false)) {
                weatherService.setDefaultLocation(key, name);
            } else {
                weatherService.setLocation(
                        key,
                        name,
                        options.getBoolean("weather_location_current", false),
                        options.getBoolean("weather_location_delete", false)
                );
            }
        }
    }

    @Override
    public void onTestNewFunction(@Nullable Bundle options) {
        if (options != null && options.containsKey("console_script")) {
            final String script = options.getString("console_script", "");
            consoleExecutor.execute(() -> runConsoleScript(script));
            return;
        }

        //final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("test new function");
        //configService.requestConfig(
        //        builder,
        //        ZeppOsConfigService.ConfigGroup.AGPS,
        //        true,
        //        Collections.singletonList(ZeppOsConfigService.ConfigArg.AGPS_UNK_0x08)
        //);
        //configService.requestConfig(
        //        builder,
        //        ZeppOsConfigService.ConfigGroup.WORKOUT,
        //        true,
        //        Collections.singletonList(ZeppOsConfigService.ConfigArg.WORKOUT_HEART_RATE_ZONES)
        //);
        //builder.queue();
    }

    private void runConsoleScript(final String script) {
        short endpoint = 0;
        boolean encrypted = false;
        int defaultDelay = 300;
        ZeppOsConsole.INSTANCE.append("-- script start " + new Date() + " --");
        try {
            for (final String rawLine : script.split("\n")) {
                final String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                final int separator = line.indexOf('=');
                final String key;
                final String value;
                if (separator < 0) {
                    key = line.toLowerCase(Locale.ROOT);
                    value = "";
                    if (!"grsp_desc".equals(key) && !"grsp_stop".equals(key)
                            && !"grsp_scan".equals(key) && !"raw_sweep".equals(key)) {
                        ZeppOsConsole.INSTANCE.append("! invalid line: " + line);
                        continue;
                    }
                } else {
                    key = line.substring(0, separator).trim().toLowerCase(Locale.ROOT);
                    value = line.substring(separator + 1).trim();
                }
                switch (key) {
                    case "endpoint":
                        endpoint = (short) Integer.parseInt(value.replace("0x", ""), 16);
                        ZeppOsConsole.INSTANCE.append("endpoint=0x" + String.format(Locale.ROOT, "%04x", endpoint & 0xffff));
                        break;
                    case "encrypted":
                        encrypted = Boolean.parseBoolean(value);
                        ZeppOsConsole.INSTANCE.append("encrypted=" + encrypted);
                        break;
                    case "delay":
                        defaultDelay = Integer.parseInt(value);
                        ZeppOsConsole.INSTANCE.append("delay=" + defaultDelay + "ms");
                        break;
                    case "wait":
                        Thread.sleep(Integer.parseInt(value));
                        break;
                    case "interpret":
                        grspInterpret = "grsp".equalsIgnoreCase(value);
                        ZeppOsConsole.INSTANCE.append("interpret=" + (grspInterpret ? "grsp" : "off"));
                        break;
                    case "send":
                    case "text": {
                        final byte[] data = key.equals("text")
                                ? value.getBytes(StandardCharsets.UTF_8)
                                : GB.hexStringToByteArray(value.replaceAll("[^0-9a-fA-F]", ""));
                        if (data.length == 0) {
                            ZeppOsConsole.INSTANCE.append("! empty " + key);
                            break;
                        }
                        sendConsolePayload(endpoint, encrypted, data, key.equals("text") ? value : null);
                        Thread.sleep(defaultDelay);
                        break;
                    }
                    case "grsp_desc":
                        endpoint = ZeppOsGrspCodec.MODULE;
                        sendConsolePayload(endpoint, encrypted, ZeppOsGrspCodec.buildGetDescription(), null);
                        Thread.sleep(defaultDelay);
                        break;
                    case "grsp_set": {
                        endpoint = ZeppOsGrspCodec.MODULE;
                        final int odr = parseOptionalOdr(value);
                        final int mask = ZeppOsGrspCodec.parseSensorMask(stripOdr(value));
                        ZeppOsConsole.INSTANCE.append("grsp mask=0x" + String.format(Locale.ROOT, "%08x", mask)
                                + " (" + ZeppOsGrspCodec.sensorMaskToString(mask) + ") odr=" + odr);
                        sendConsolePayload(endpoint, encrypted, ZeppOsGrspCodec.buildSetSensor(mask, odr), null);
                        Thread.sleep(defaultDelay);
                        break;
                    }
                    case "grsp_start": {
                        endpoint = ZeppOsGrspCodec.MODULE;
                        final int odr = parseOptionalOdr(value);
                        final int mask = ZeppOsGrspCodec.parseSensorMask(stripOdr(value));
                        ZeppOsConsole.INSTANCE.append("grsp mask=0x" + String.format(Locale.ROOT, "%08x", mask)
                                + " (" + ZeppOsGrspCodec.sensorMaskToString(mask) + ") odr=" + odr);
                        sendConsolePayload(endpoint, encrypted, ZeppOsGrspCodec.buildSetSensor(mask, odr), null);
                        Thread.sleep(defaultDelay);
                        sendConsolePayload(endpoint, encrypted, ZeppOsGrspCodec.buildStart(), null);
                        Thread.sleep(defaultDelay);
                        break;
                    }
                    case "grsp_sensor_cmd":
                        endpoint = ZeppOsGrspCodec.MODULE;
                        sendConsolePayload(endpoint, encrypted, ZeppOsGrspCodec.buildSensorCmd(Integer.decode(value)), null);
                        Thread.sleep(defaultDelay);
                        break;
                    case "grsp_stop":
                        endpoint = ZeppOsGrspCodec.MODULE;
                        sendConsolePayload(endpoint, encrypted, ZeppOsGrspCodec.buildStop(), null);
                        Thread.sleep(defaultDelay);
                        break;
                    case "find":
                        final boolean find = "on".equalsIgnoreCase(value) || "true".equalsIgnoreCase(value);
                        findDeviceService.onFindDevice(find);
                        ZeppOsConsole.INSTANCE.append("find=" + find);
                        break;
                    case "raw_sensor":
                        final boolean rawEnabled = "on".equalsIgnoreCase(value) || "true".equalsIgnoreCase(value);
                        setRawSensor(rawEnabled);
                        ZeppOsConsole.INSTANCE.append("raw_sensor=" + rawEnabled);
                        break;
                    case "raw_notify": {
                        final boolean notify = "on".equalsIgnoreCase(value) || "true".equalsIgnoreCase(value);
                        final ZeppOsTransactionBuilder notifyBuilder = createZeppOsTransactionBuilder("console raw notify");
                        notifyBuilder.notify(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_DATA, notify);
                        notifyBuilder.queue();
                        ZeppOsConsole.INSTANCE.append("raw_notify=" + notify);
                        break;
                    }
                    case "raw_full":
                        grspRawFull = "on".equalsIgnoreCase(value) || "true".equalsIgnoreCase(value);
                        ZeppOsConsole.INSTANCE.append("raw_full=" + grspRawFull);
                        break;
                    case "raw_write": {
                        final byte[] raw = GB.hexStringToByteArray(value.replaceAll("[^0-9a-fA-F]", ""));
                        if (raw.length == 0) {
                            ZeppOsConsole.INSTANCE.append("! empty raw_write");
                            break;
                        }
                        ZeppOsConsole.INSTANCE.append(consolePrefix() + "TX RAW  " + GB.hexdump(raw));
                        final ZeppOsTransactionBuilder rawBuilder = createZeppOsTransactionBuilder("console raw write");
                        rawBuilder.write(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_CONTROL, raw);
                        rawBuilder.queue();
                        Thread.sleep(defaultDelay);
                        break;
                    }
                    case "raw_sweep": {
                        final int[] variants = {0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x19, 0x3F, 0xFF};
                        for (final int variant : variants) {
                            ZeppOsConsole.INSTANCE.append("raw sweep start variant=0x" + String.format(Locale.ROOT, "%02x", variant));
                            final ZeppOsTransactionBuilder stopBuilder = createZeppOsTransactionBuilder("console raw stop");
                            stopBuilder.write(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_CONTROL, Huami2021Service.CMD_RAW_SENSOR_STOP);
                            stopBuilder.queue();
                            Thread.sleep(1000);
                            final ZeppOsTransactionBuilder startBuilder = createZeppOsTransactionBuilder("console raw start");
                            startBuilder.write(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_CONTROL, new byte[]{0x01, 0x03, (byte) variant});
                            startBuilder.write(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_CONTROL, new byte[]{0x01, 0x03, 0x00, 0x00, 0x00, (byte) variant});
                            startBuilder.write(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_CONTROL, new byte[]{0x02});
                            startBuilder.queue();
                            ZeppOsConsole.INSTANCE.append(consolePrefix() + "TX RAW  01 03 " + String.format(Locale.ROOT, "%02x", variant)
                                    + " + 01 03 00 00 00 " + String.format(Locale.ROOT, "%02x", variant) + " + 02");
                            Thread.sleep(2000);
                        }
                        ZeppOsConsole.INSTANCE.append("raw sweep done");
                        break;
                    }
                    case "grsp_scan": {
                        endpoint = ZeppOsGrspCodec.MODULE;
                        for (int sensor = 0; sensor < 32; sensor++) {
                            final int mask = 1 << sensor;
                            ZeppOsConsole.INSTANCE.append("grsp scan sensor=" + sensor
                                    + " mask=0x" + String.format(Locale.ROOT, "%08x", mask));
                            sendConsolePayload(endpoint, encrypted, ZeppOsGrspCodec.buildSetSensor(mask, 0), null);
                            Thread.sleep(defaultDelay);
                        }
                        break;
                    }
                    default:
                        ZeppOsConsole.INSTANCE.append("! unknown key: " + key);
                }
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final Exception e) {
            ZeppOsConsole.INSTANCE.append("! error: " + e);
        }
        ZeppOsConsole.INSTANCE.append("-- script finished --");
    }

    private String consolePrefix() {
        return "[" + getDevice().getAliasOrName() + "] ";
    }

    private void sendConsolePayload(final short endpoint, final boolean encrypted,
                                    final byte[] data, @Nullable final String text) {
        ZeppOsConsole.INSTANCE.append(consolePrefix() + String.format(Locale.ROOT,
                "TX %04x  %s%s", endpoint & 0xffff, GB.hexdump(data),
                text != null ? "  | " + text : ""));
        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("console command");
        writeToChunked2021(builder, endpoint, data, encrypted);
        builder.queue();
    }

    private static String stripOdr(final String value) {
        final int index = value.toLowerCase(Locale.ROOT).indexOf("odr=");
        if (index < 0) {
            return value;
        }
        String result = value.substring(0, index).trim();
        if (result.endsWith(",")) {
            result = result.substring(0, result.length() - 1).trim();
        }
        return result;
    }

    private static int parseOptionalOdr(final String value) {
        final int index = value.toLowerCase(Locale.ROOT).indexOf("odr=");
        if (index < 0) {
            return 0;
        }
        return Integer.decode(value.substring(index + 4).trim());
    }

    @Override
    public void onFindDevice(final boolean start) {
        findDeviceService.onFindDevice(start);
    }

    private void sendFindDeviceCommand(boolean start) {
        findDeviceService.sendFindDeviceCommand(start);
    }

    @Override
    public void onFetchRecordedData(final int dataTypes) {
        if ((dataTypes & RecordedDataTypes.TYPE_AUDIO_REC) != 0 && getCoordinator().supportsAudioRecordings(getDevice())) {
            voiceMemosService.requestList();
        }

        fetcher.onFetchRecordedData(dataTypes);

        if (getCoordinator().supportsBodyEnergy(getDevice())
                && mSupportedServices.contains(hybridChargeService.getEndpoint())) {
            hybridChargeService.requestSync();
        }
    }

    @Override
    public void onMusicListReq() {
        if (ftpMusicManager != null) {
            ftpMusicManager.requestList();
        }
    }

    @Override
    public void onFindPhone(final boolean start) {
        findDeviceService.onFindPhone(start);
    }

    @Override
    public void onScreenshotReq() {
        appsService.requestScreenshot();
    }

    @Override
    public void onSetHeartRateMeasurementInterval(final int seconds) {
        int minuteInterval;
        if (seconds == -1) {
            // Smart
            minuteInterval = -1;
        } else {
            minuteInterval = seconds / 60;
            minuteInterval = Math.min(minuteInterval, 120);
            minuteInterval = Math.max(0, minuteInterval);
        }

        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder(String.format(Locale.ROOT, "set heart rate interval to: %d min", minuteInterval));
        configService.newSetter()
                .setByte(HEART_RATE_ALL_DAY_MONITORING, (byte) minuteInterval)
                .write(builder);
        builder.queue();
    }

    @Override
    public void onAddCalendarEvent(final CalendarEventSpec calendarEventSpec) {
        calendarService.addEvent(calendarEventSpec);
    }

    @Override
    public void onDeleteCalendarEvent(final byte type, final long id) {
        calendarService.deleteEvent(type, id);
    }

    @Override
    public void onHeartRateTest() {
        heartRateService.onHeartRateTest();
    }

    @Override
    public void onEnableRealtimeHeartRateMeasurement(final boolean enable) {
        heartRateService.onEnableRealtimeHeartRateMeasurement(enable);
    }

    @Override
    public void onSetAlarms(final ArrayList<? extends Alarm> alarms) {
        alarmsService.onSetAlarms(alarms);
    }

    @Override
    public void onSetCallState(final CallSpec callSpec) {
        if (!getCoordinator().hasDisplay() && getDevice().getType() != DeviceType.AMAZFITHELIORING) {
            if (callSpec.getCommand() == CallSpec.CALL_INCOMING) {
                findDeviceService.vibrateForCall(true);
            } else if (callSpec.getCommand() == CallSpec.CALL_START || callSpec.getCommand() == CallSpec.CALL_END) {
                findDeviceService.vibrateForCall(false);
            }
            return;
        }
        notificationService.setCallState(callSpec);
    }

    @Override
    public void onNotification(final NotificationSpec notificationSpec) {
        if (!getDevicePrefs().getBoolean(DeviceSettingsPreferenceConst.PREF_SEND_APP_NOTIFICATIONS, true)) {
            LOG.debug("App notifications disabled - ignoring");
            return;
        }

        if (!getCoordinator().hasDisplay() && getDevice().getType() != DeviceType.AMAZFITHELIORING) {
            findDeviceService.vibrateForNotification();
            return;
        }

        notificationService.sendNotification(notificationSpec);
    }

    @Override
    public void onSetReminders(final ArrayList<? extends Reminder> reminders) {
        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("onSetReminders");
        remindersService.sendReminders(builder, reminders);
        builder.queue();
    }

    @Override
    public void onSetWorldClocks(ArrayList<? extends WorldClock> clocks) {
        worldClocksService.onSetWorldClocks(clocks);
    }

    @Override
    public void onSetLoyaltyCards(final ArrayList<LoyaltyCard> cards) {
        loyaltyCardService.setCards(cards);
    }

    @Override
    public void onSetContacts(ArrayList<? extends Contact> contacts) {
        //noinspection unchecked
        contactsService.setContacts((List<Contact>) contacts);
    }

    @Override
    public void onSyncWorkoutTemplate(final long templateId) {
        ZeppOsWorkoutTemplateUploader.INSTANCE.upload(getContext(), fileTransferService, templateId);
    }

    @Override
    public void onDeleteNotification(final int id) {
        notificationService.deleteNotification(id);
    }

    @Override
    public void onSetGpsLocation(final Location location) {
        workoutService.onSetGpsLocation(location);
    }

    @Override
    public void onSetCannedMessages(final CannedMessagesSpec cannedMessagesSpec) {
        cannedMessagesService.setCannedMessages(cannedMessagesSpec);
    }

    @Override
    public void onSetPhoneVolume(final float volume) {
        musicService.sendVolume(volume);
    }

    @Override
    public void onSetMusicState(final MusicStateSpec stateSpec) {
        musicService.onSetMusicState(stateSpec);
    }

    @Override
    public void onSetMusicInfo(final MusicSpec musicSpec) {
        musicService.onSetMusicInfo(musicSpec);
    }

    @Override
    public void onEnableRealtimeSteps(final boolean enable) {
        stepsService.setRealtimeSteps(enable);
    }

    @Override
    public void onInstallApp(final Uri uri, @NonNull final Bundle options) {
        final ZeppOsAgpsInstallHandler agpsHandler = new ZeppOsAgpsInstallHandler(uri, getContext());
        if (agpsHandler.isValid()) {
            try {
                if (getCoordinator().sendAgpsAsFileTransfer()) {
                    LOG.info("Sending AGPS as file transfer");

                    if (getMTU() == 23) {
                        // AGPS updates without high MTU are too slow and eventually get stuck,
                        // so let's fail right away and inform the user
                        LOG.warn("MTU of {} is too low for AGPS file transfer", getMTU());
                        handleGBDeviceEvent(new GBDeviceEventDisplayMessage(
                                getContext().getString(R.string.updatefirmwareoperation_failed_low_mtu, getMTU()),
                                Toast.LENGTH_LONG,
                                GB.WARN
                        ));
                        return;
                    }

                    new ZeppOsAgpsUpdateOperation(
                            this,
                            agpsHandler.getFile(),
                            agpsService,
                            fileTransferService,
                            configService
                    ).perform();
                } else {
                    LOG.info("Sending AGPS as firmware update");

                    // Write the agps epo update to a temporary file in cache, so we can reuse the firmware update operation
                    final File cacheDir = getContext().getCacheDir();
                    final File agpsCacheDir = new File(cacheDir, "zepp-os-agps");
                    //noinspection ResultOfMethodCallIgnored
                    agpsCacheDir.mkdir();
                    final File uihhFile = new File(agpsCacheDir, "epo-agps.uihh");

                    try (FileOutputStream outputStream = new FileOutputStream(uihhFile)) {
                        outputStream.write(agpsHandler.getFile().getUihhBytes());
                    } catch (final IOException e) {
                        LOG.error("Failed to write agps bytes to temporary uihhFile", e);
                        return;
                    }

                    firmwareUpdateOperation = new ZeppOsFirmwareUpdateOperation(
                            Uri.parse(uihhFile.toURI().toString()),
                            this
                    );
                    firmwareUpdateOperation.perform();
                }
            } catch (final Exception e) {
                GB.toast(getContext(), "AGPS install error: " + e.getLocalizedMessage(), Toast.LENGTH_LONG, GB.ERROR, e);
            }

            return;
        }

        final ZeppOsGpxRouteInstallHandler gpxRouteHandler = new ZeppOsGpxRouteInstallHandler(uri, getContext());
        if (gpxRouteHandler.isValid()) {
            final String trackName = options.getString(ZeppOsGpxRouteInstallHandler.EXTRA_TRACK_NAME);
            try {
                new ZeppOsGpxRouteUploadOperation(
                        this,
                        gpxRouteHandler.getGpxFile(),
                        trackName,
                        fileTransferService
                ).perform();
            } catch (final Exception e) {
                GB.toast(getContext(), "Gpx install error: " + e.getLocalizedMessage(), Toast.LENGTH_LONG, GB.ERROR, e);
            }

            return;
        }

        final ZeppOsMapsInstallHandler mapsHandler = new ZeppOsMapsInstallHandler(uri, getContext());
        if (mapsHandler.isValid()) {
            if (wifiFtpSession != null) {
                ftpExecutor.execute(new ZeppOsFtpMapsUpload(getContext(), wifiFtpSession, mapsHandler.getFile()));
                return;
            }
            mapsService.upload(mapsHandler.getFile());
            return;
        }

        try {
            firmwareUpdateOperation = new ZeppOsFirmwareUpdateOperation(uri, this);
            firmwareUpdateOperation.perform();
        } catch (final IOException ex) {
            GB.toast(getContext(), "Firmware install error: " + ex.getLocalizedMessage(), Toast.LENGTH_LONG, GB.ERROR, ex);
        }
    }

    @Override
    public void onInstall(@NonNull final InstallSession session) {
        if (ftpMusicManager != null) {
            ftpMusicManager.upload(session);
            return;
        }
        uploadMusic(session, session.getItems(), 0);
    }

    /**
     * Uploads the music item at the specified index via BLE. The next item starts when the upload of
     * this item finishes.
     */
    private void uploadMusic(final InstallSession session, final List<InstallItem> items, final int index) {
        if (index >= items.size()) {
            return;
        }
        final InstallItem item = items.get(index);
        if (!(item instanceof ZeppOsMusicInstallItem musicItem)) {
            LOG.error("Unsupported install item {}", item.getClass());
            session.failed(item, getContext().getString(R.string.fwapp_install_device_not_supported));
            uploadMusic(session, items, index + 1);
            return;
        }

        final byte[] bytes;
        try (InputStream in = new BufferedInputStream(UriHelper.get(musicItem.getUri(), getContext()).openInputStream())) {
            // FIXME we should be able to stream this
            bytes = FileUtils.readAll(in, 50 * 1024 * 1024); // 50MB
        } catch (final IOException e) {
            LOG.error("Failed to read music file {}", item.getDisplayName(), e);
            session.failed(item, e.getLocalizedMessage());
            uploadMusic(session, items, index + 1);
            return;
        }

        final AudioInfo audioInfo = musicItem.getAudioInfo();
        LOG.debug("Uploading {} bytes for {}", bytes.length, item.getDisplayName());
        fileTransferService.sendFile(
                String.format(
                        Locale.ROOT,
                        "music://file?songName=%s&singer=%s&end=" + (index + 1 == items.size() ? 1 : 0),
                        audioInfo.getTitle(),
                        audioInfo.getArtist()
                ),
                audioInfo.getFileName(),
                bytes,
                false,
                new ZeppOsFileTransferService.UploadCallback() {
                    @Override
                    public void onFileUploadFinish(final boolean success) {
                        if (success) {
                            session.installed(item);
                        } else {
                            session.failed(item, null);
                        }
                        uploadMusic(session, items, index + 1);
                    }

                    @Override
                    public void onFileUploadProgress(final int progress) {
                        session.progress(item, (int) (100L * progress / bytes.length));
                    }
                }
        );
    }

    @Override
    public void onAppInfoReq() {
        // Merge the data from apps and watchfaces
        // This is required because the apps service only knows the versions, not the app type,
        // and the watchface service only knows the app IDs, and not the versions

        final GBDeviceEventAppInfo appInfoCmd = new GBDeviceEventAppInfo();
        final List<GBDeviceApp> appsFull = new ArrayList<>();

        final Map<UUID, GBDeviceApp> watchfacesById = new HashMap<>();
        final List<GBDeviceApp> watchfaces = watchfaceService.getWatchfaces();
        for (final GBDeviceApp watchface : watchfaces) {
            watchfacesById.put(watchface.getUUID(), watchface);
        }

        final List<GBDeviceApp> apps = appsService.getApps();
        for (final GBDeviceApp app : apps) {
            final GBDeviceApp watchface = watchfacesById.get(app.getUUID());
            if (watchface != null) {
                appsFull.add(new GBDeviceApp(
                        watchface.getUUID(),
                        watchface.getName(),
                        watchface.getCreator(),
                        app.getVersion(),
                        GBDeviceApp.Type.WATCHFACE
                ));
            } else {
                appsFull.add(new GBDeviceApp(
                        app.getUUID(),
                        app.getName(),
                        app.getCreator(),
                        app.getVersion(),
                        GBDeviceApp.Type.APP_GENERIC
                ));
            }
        }

        appInfoCmd.apps = appsFull.toArray(new GBDeviceApp[0]);
        evaluateGBDeviceEvent(appInfoCmd);
    }

    @Override
    public void onAppStart(final UUID uuid, final boolean start) {
        if (start) {
            // This actually also starts apps...
            watchfaceService.setWatchface(uuid);
        }
    }

    @Override
    public void onAppDelete(final UUID uuid) {
        appsService.deleteApp(uuid);
    }

    @Override
    public void onEnableHeartRateSleepSupport(boolean enable) {
        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("enable heart rate sleep support: " + enable);
        final boolean enableHrSleepSupport = MiBandCoordinator.getHeartrateSleepSupport(gbDevice.getAddress());

        configService.newSetter()
                .setBoolean(SLEEP_HIGH_ACCURACY_MONITORING, enableHrSleepSupport)
                .write(builder);

        builder.queue();
    }

    @Override
    public byte[] getTimeBytes(final Calendar calendar, final TimeUnit precision) {
        final byte[] bytes = BLETypeConversions.shortCalendarToRawBytes(calendar);

        if (precision != TimeUnit.MINUTES && precision != TimeUnit.SECONDS) {
            throw new IllegalArgumentException("Unsupported precision, only MINUTES and SECONDS are supported");
        }
        final byte seconds = precision == TimeUnit.SECONDS ? fromUint8(calendar.get(Calendar.SECOND)) : 0;
        final byte tz = BLETypeConversions.mapTimeZone(calendar, BLETypeConversions.TZ_FLAG_INCLUDE_DST_IN_TZ);
        return BLETypeConversions.join(bytes, new byte[]{seconds, tz});
    }

    @Override
    public void onSetTime() {
        if (GBApplication.getPrefs().syncTime()) {
            final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("set date and time");
            if (mSupportedServices.contains(timeService.getEndpoint())) {
                timeService.setTime(builder);
            } else {
                communicator.setCurrentTime(builder);
            }
            builder.queue();
        }

        calendarService.syncCalendar();

    }

    @Override
    public void onSendWeather() {
        weatherService.onSendWeather();
    }

    @Override
    public void onSleepAsAndroidAction(String action, Bundle extras) {
        if (sleepAsAndroidSender == null) {
            LOG.warn("SaA sender not initialized, dropping {}", action);
            return;
        }

        // Validate if our device can work with an action
        try {
            sleepAsAndroidSender.validateAction(action);
        } catch (UnsupportedOperationException e) {
            return;
        }

        // Consult the SleepAsAndroid documentation for a set of actions and their extra
        // https://docs.sleep.urbandroid.org/devs/wearable_api.html
        switch (action) {
            case SleepAsAndroidAction.CHECK_CONNECTED:
                sleepAsAndroidSender.confirmConnected();
                break;
            // Received when the app starts sleep tracking
            case SleepAsAndroidAction.START_TRACKING:
                sleepAsAndroidSender.startTracking(extras);
                if (sleepAsAndroidSender.isHeartRateRequested()) {
                    heartRateService.onEnableRealtimeHeartRateMeasurement(true);
                }
                enableRawSensor(true);
                break;
            // Received when the app stops sleep tracking
            case SleepAsAndroidAction.STOP_TRACKING:
                heartRateService.onEnableRealtimeHeartRateMeasurement(false);
                enableRawSensor(false);
                sleepAsAndroidSender.stopTracking();
                break;
            // Received when the app pauses sleep tracking
            case SleepAsAndroidAction.SET_PAUSE: {
                long pauseTimestamp = extras.getLong("TIMESTAMP");
                long delay = pauseTimestamp > 0 ? pauseTimestamp - System.currentTimeMillis() : 0;
                setRawSensor(delay > 0);
                sleepAsAndroidSender.pauseTracking(delay);
                break;
            }
            // Same as above but controlled by a boolean value
            case SleepAsAndroidAction.SET_SUSPENDED:
                boolean suspended = extras.getBoolean("SUSPENDED", false);
                setRawSensor(!suspended);
                sleepAsAndroidSender.pauseTracking(suspended);
                break;
            // Received when the app changes the batch size for the movement data
            case SleepAsAndroidAction.SET_BATCH_SIZE:
                long batchSize = extras.getLong("SIZE", 12L);
                sleepAsAndroidSender.setBatchSize(batchSize);
                break;
            // Received when the app requests the wearable to vibrate
            case SleepAsAndroidAction.HINT:
                triggerSleepAsAndroidHint(extras.getInt("REPEAT", 1));
                break;
            // Received when the app sends a notificaation
            case SleepAsAndroidAction.SHOW_NOTIFICATION:
                NotificationSpec notificationSpec = new NotificationSpec();
                notificationSpec.setTitle(extras.getString("TITLE"));
                notificationSpec.setBody(extras.getString("TEXT"));
                notificationService.sendNotification(notificationSpec);
                break;
            // Received when the app updates an alarm (Snoozing included too)
            // It's better to use SleepAsAndroidAction.START_ALARM and .STOP_ALARM where possible to have more control over the alarm.
            // Using .UPDATE_ALARM will let Gadgetbridge know when an alarm was set but not when it was dismissed.
            case SleepAsAndroidAction.UPDATE_ALARM:
                long alarmTimestamp = extras.getLong("TIMESTAMP");

                // Snoozing from the app will create a new alarm in the future
                setSleepAsAndroidAlarm(alarmTimestamp);
                break;
            // Received when an app alarm is stopped
            case SleepAsAndroidAction.STOP_ALARM:
                cancelSleepAsAndroidAlarmVibration();
                break;
            // Received when an app alarm starts
            case SleepAsAndroidAction.START_ALARM:
                scheduleSleepAsAndroidAlarmVibration(extras.getInt("DELAY", 60000));
                break;
            default:
                LOG.warn("Received unsupported " + action);
                break;
        }
    }

    private ScheduledExecutorService saaHintScheduler;
    private ScheduledExecutorService saaAlarmScheduler;

    private void triggerSleepAsAndroidHint(int repeat) {
        if (repeat <= 0) return;
        if (saaHintScheduler != null) {
            saaHintScheduler.shutdownNow();
        }
        saaHintScheduler = Executors.newSingleThreadScheduledExecutor();
        final int repeats = repeat;
        saaHintScheduler.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 0; i < repeats; i++) {
                        sendFindDeviceCommand(true);
                        Thread.sleep(500);
                        sendFindDeviceCommand(false);
                        if (i + 1 < repeats) Thread.sleep(300);
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        });
    }

    private void scheduleSleepAsAndroidAlarmVibration(int delayMs) {
        cancelSleepAsAndroidAlarmVibration();
        if (delayMs == -1) return;
        saaAlarmScheduler = Executors.newSingleThreadScheduledExecutor();
        saaAlarmScheduler.schedule(new Runnable() {
            @Override
            public void run() {
                triggerSleepAsAndroidHint(3);
            }
        }, Math.max(0, delayMs), TimeUnit.MILLISECONDS);
    }

    private void cancelSleepAsAndroidAlarmVibration() {
        if (saaAlarmScheduler != null) {
            saaAlarmScheduler.shutdownNow();
            saaAlarmScheduler = null;
        }
        if (saaHintScheduler != null) {
            saaHintScheduler.shutdownNow();
            saaHintScheduler = null;
        }
        sendFindDeviceCommand(false);
    }

    private void setSleepAsAndroidAlarm(long alarmTimestamp) {
        Alarm alarm = SleepAsAndroidSender.createAlarm(SleepAsAndroidSender.getAlarmSlot(), alarmTimestamp, Calendar.getInstance());
        ArrayList<Alarm> alarms = new ArrayList<>(1);
        alarms.add(alarm);

        GBApplication.deviceService(gbDevice).onSetAlarms(alarms);
    }

    private void stopRawSensors() {
        if (rawSensorScheduler != null) {
            rawSensorScheduler.shutdown();
            rawSensorScheduler = null;
        }
    }

    private ScheduledExecutorService startRawSensors() {
        ScheduledExecutorService service = Executors.newSingleThreadScheduledExecutor();
        service.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                if (rawSensor) {
                    setRawSensor(true);
                }
            }
        }, 0, 10000, TimeUnit.MILLISECONDS);
        return service;
    }

    private void enableRawSensor(boolean enable) {
        setRawSensor(enable);
        if (enable) {
            rawSensorScheduler = startRawSensors();
        } else {
            stopRawSensors();
        }

    }

    public void requestDisplayItems(final ZeppOsTransactionBuilder builder) {
        displayItemsService.requestItems(builder, ZeppOsDisplayItemsService.DISPLAY_ITEMS_MENU);
    }

    public void requestApps(final ZeppOsTransactionBuilder builder) {
        appsService.requestApps(builder);
    }

    public void requestWatchfaces(final ZeppOsTransactionBuilder builder) {
        watchfaceService.requestWatchfaces(builder);
        watchfaceService.requestCurrentWatchface(builder);
    }

    public void onFirmwareUpdateFinished() {
        firmwareUpdateOperation = null;
    }

    public void onAuthenticationSuccess() {
        LOG.info("ZeppOS phase 2 initialize...");

        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("phase 2 initialize");
        builder.setDeviceState(GBDevice.State.INITIALIZING);

        communicator.onAuthenticationSuccess(builder);

        // Make sure that performInitialized is not called accidentally in here
        // (eg. by creating a new TransactionBuilder).
        // In those cases, the device will be initialized twice, which will change the shared
        // session key during these requests and decrypting messages will fail

        // In here, we only request the list of supported services - they will all be initialized in
        // initializeServices below
        mSupportedServices.clear();
        servicesService.requestServices(builder);

        builder.queue();
    }

    public void addSupportedService(final short endpoint, final boolean encrypted) {
        mSupportedServices.add(endpoint);
    }

    public void initializeServices() {
        LOG.info("2021 initializeServices...");

        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("initialize services");

        // At this point we got the service list from phase 3, so we know which
        // services are supported, and whether they are encrypted or not

        if (GBApplication.getPrefs().syncTime()) {
            if (mSupportedServices.contains(timeService.getEndpoint())) {
                timeService.setTime(builder);
            } else {
                communicator.setCurrentTime(builder);
            }
        }
        if (mSupportedServices.contains(deviceInfoService.getEndpoint())) {
            deviceInfoService.requestDeviceInfo(builder);
        } else {
            communicator.requestDeviceInfo(builder);
        }

        for (AbstractZeppOsService service : mServiceMap.values()) {
            if (mSupportedServices.contains(service.getEndpoint())) {
                // Only initialize supported services
                service.initialize(builder);
            }
        }

        builder.setDeviceState(GBDevice.State.INITIALIZED);

        builder.queue();
    }

    @Override
    public void setActivityNotifications(final boolean control, final boolean data) {
        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("set activity notifications: " + control + " " + data);
        builder.notify(HuamiService.UUID_CHARACTERISTIC_5_ACTIVITY_CONTROL, control);
        builder.notify(HuamiService.UUID_CHARACTERISTIC_5_ACTIVITY_DATA, data);
        builder.queue();
    }

    @Override
    public void writeActivityControl(final String name, final byte[] value) {
        if (mSupportedServices.contains(activityFetchService.getEndpoint())) {
            activityFetchService.writeActivityControl(name, value);
        } else {
            final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder(name);
            builder.write(HuamiService.UUID_CHARACTERISTIC_5_ACTIVITY_CONTROL, value);
            builder.queue();
        }
    }

    @Nullable
    public AbstractZeppOsService getService(final short endpoint) {
        return mServiceMap.get(endpoint);
    }

    @Override
    public int getActivitySampleSize() {
        return 8;
    }

    @Override
    public ZeppOsCoordinator getCoordinator() {
        return (ZeppOsCoordinator) gbDevice.getDeviceCoordinator();
    }

    @Override
    public SleepAsAndroidSender getSleepAsAndroidSender() {
        return sleepAsAndroidSender;
    }

    private void setRawSensor(final boolean enable) {
        LOG.info("Set raw sensor to {}", enable);
        rawSensor = enable;

        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("set raw sensor");
        if (enable) {
            builder.write(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_CONTROL, Huami2021Service.CMD_RAW_SENSOR_START_1);
            builder.write(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_CONTROL, Huami2021Service.CMD_RAW_SENSOR_START_2);
            builder.write(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_CONTROL, Huami2021Service.CMD_RAW_SENSOR_START_3);
        } else {
            builder.write(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_CONTROL, Huami2021Service.CMD_RAW_SENSOR_STOP);
        }
        builder.notify(HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_DATA, enable);
        builder.queue();
    }

    private void handleRawSensorData(final byte[] value) {
        if (grspRawFull) {
            LOG.info("GRSP RAW {}", GB.hexdump(value));
        }

        if (grspInterpret) {
            if (grspRawFull) {
                ZeppOsConsole.INSTANCE.append(consolePrefix() + "RX RAW  " + GB.hexdump(value));
            } else {
                final int rawType = value.length > 0 ? value[0] & 0xff : -1;
                final int preview = Math.min(value.length, 16);
                final StringBuilder head = new StringBuilder();
                for (int i = 0; i < preview; i++) {
                    head.append(String.format(Locale.ROOT, "%02x ", value[i]));
                }
                ZeppOsConsole.INSTANCE.append(consolePrefix() + String.format(Locale.ROOT,
                        "RX RAW type=0x%02x len=%d %s%s", rawType, value.length, head,
                        value.length > preview ? "..." : ""));
            }
        }

        // The g values seem to vary between -4100 and 4100, so we scale them
        final float scaleFactor = 4100f;
        final float gravity = -9.81f;

        final ByteBuffer buf = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        final byte type = buf.get();
        final int index = buf.get() & 0xff; // always incrementing, for each type

        if (type == 0x00) {
            // g-sensor x y z values, per second
            if ((value.length - 2) % 6 != 0) {
                LOG.warn("Raw sensor value for type 0 not divisible by 6");
                return;
            }

            for (int i = 2; i < value.length; i += 6) {
                final int x = (BLETypeConversions.toUint16(value, i) << 16) >> 16;
                final int y = (BLETypeConversions.toUint16(value, i + 2) << 16) >> 16;
                final int z = (BLETypeConversions.toUint16(value, i + 4) << 16) >> 16;

                final float gx = (x * gravity) / scaleFactor;
                final float gy = (y * gravity) / scaleFactor;
                final float gz = (z * gravity) / scaleFactor;
                if (sleepAsAndroidSender != null) {
                    sleepAsAndroidSender.onAccelChanged(gx, gy, gz);
                }

                if (LOG.isDebugEnabled()) {
                    LOG.debug("Raw sensor g: x={} y={} z={}", gx, gy, gz);
                }
            }
        } else if (type == 0x01) {
            // TODO not sure what this is?
            if ((value.length - 2) % 4 != 0) {
                LOG.warn("Raw sensor value for type 1 not divisible by 4");
                return;
            }

            for (int i = 2; i < value.length; i += 4) {
                int val = BLETypeConversions.toUint32(value, i);
                if (LOG.isDebugEnabled()) {
                    LOG.debug("Raw sensor type 1: {}", val);
                }
            }
        } else if (type == 0x07) {
            // Timestamp for the targetType, sent in intervals of ~10 seconds
            final int targetType = buf.get() & 0xff;
            final long tsMillis = buf.getLong();
            LOG.debug("Raw sensor timestamp for type={} index={}: {}", targetType, index, new Date(tsMillis));
        } else {
            LOG.warn("Unknown raw sensor type: {}", GB.hexdump(value));
        }
    }

    public boolean onCharacteristicChanged(final UUID characteristicUUID,
                                           final byte[] value) {
        if (HuamiService.UUID_CHARACTERISTIC_CHUNKEDTRANSFER_2021_READ.equals(characteristicUUID)) {
            handleChunkedRead(value);
            return true;
        } if (HuamiService.UUID_CHARACTERISTIC_CHUNKEDTRANSFER_2021_WRITE.equals(characteristicUUID)) {
            handleChunkedWrite(value);
            return true;
        } else if (HuamiService.UUID_CHARACTERISTIC_5_ACTIVITY_DATA.equals(characteristicUUID)) {
            fetcher.onActivityData(value);
            return true;
        } else if (HuamiService.UUID_CHARACTERISTIC_5_ACTIVITY_CONTROL.equals(characteristicUUID)) {
            fetcher.onActivityControl(value);
            return true;
        } else if (HuamiService.UUID_CHARACTERISTIC_ZEPP_OS_FILE_TRANSFER_V3_SEND.equals(characteristicUUID)) {
            fileTransferService.onCharacteristicChanged(characteristicUUID, value);
            return true;
        } else if (HuamiService.UUID_CHARACTERISTIC_ZEPP_OS_FILE_TRANSFER_V3_RECEIVE.equals(characteristicUUID)) {
            fileTransferService.onCharacteristicChanged(characteristicUUID, value);
            return true;
        } else if (GattCharacteristic.CHARACTERISTIC_HEART_RATE_MEASUREMENT.uuid.equals(characteristicUUID)) {
            heartRateService.handleHeartRate(value);
            return true;
        } else if (HuamiService.UUID_CHARACTERISTIC_RAW_SENSOR_DATA.equals(characteristicUUID)) {
            handleRawSensorData(value);
            return true;
        } else if (HuamiService.UUID_CHARACTERISTIC_FIRMWARE_CONTROL.equals(characteristicUUID)) {
            if (firmwareUpdateOperation != null) {
                firmwareUpdateOperation.handleControlNotification(value);
            } else {
                LOG.error("Got firmware control, but there is no ongoing operation: {}", GB.hexdump(value));
            }
            return true;
        }  else {
            LOG.warn("Unhandled characteristic changed: {}, data: {}", characteristicUUID, GB.hexdump(value));
        }

        return false;
    }

    public int getMTU() {
        return mMTU;
    }

    public void setMtu(final int mtu) {
        if (mtu > 23 && !getDevicePrefs().allowHighMtu()) {
            LOG.warn("High MTU is not allowed, ignoring");
            return;
        }

        if (mtu < 23) {
            LOG.error("Device announced unreasonable low MTU of {}, ignoring", mtu);
            return;
        }

        LOG.debug("Setting mtu to {}", mtu);

        this.mMTU = mtu;
        this.huami2021ChunkedEncoder.setMTU(mtu);
    }

    /** @noinspection SwitchStatementWithTooFewBranches*/
    private void handleChunkedRead(final byte[] value) {
        switch (value[0]) {
            case 0x03:
                final boolean needsAck = huami2021ChunkedDecoder.decode(value);
                if (needsAck) {
                    sendChunkedAck();
                }
                return;
            default:
                LOG.warn("Unhandled chunked read payload of type {}", value[0]);
        }
    }

    /** @noinspection SwitchStatementWithTooFewBranches*/
    private void handleChunkedWrite(final byte[] value) {
        switch (value[0]) {
            case 0x04:
                final byte handle = value[2];
                final byte count = value[4];
                LOG.info("Got chunked ack, handle={}, count={}", handle, count);
                // TODO: We should probably update the handle and count on the encoder
                return;
            default:
                LOG.warn("Unhandled chunked write payload of type {}", value[0]);
        }
    }

    public void sendChunkedAck() {
        final byte handle = huami2021ChunkedDecoder.getLastHandle();
        final byte count = huami2021ChunkedDecoder.getLastCount();

        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder("send chunked ack");
        builder.write(HuamiService.UUID_CHARACTERISTIC_CHUNKEDTRANSFER_2021_READ, new byte[] {0x04, 0x00, handle, 0x01, count});
        builder.queue();
    }

    @Override
    public void handle2021Payload(final short type, final byte[] payload) {
        if (payload == null || payload.length == 0) {
            LOG.warn("Empty or null payload for {}", String.format("0x%04x", type));
            return;
        }

        if (grspInterpret && type == ZeppOsGrspCodec.MODULE) {
            ZeppOsConsole.INSTANCE.append(consolePrefix() + String.format(Locale.ROOT, "RX %04x  %s", type, ZeppOsGrspCodec.describe(payload)));
        } else {
            ZeppOsConsole.INSTANCE.append(consolePrefix() + String.format(Locale.ROOT, "RX %04x  %s", type, GB.hexdump(payload)));
        }

        final AbstractZeppOsService service = mServiceMap.get(type);
        if (service != null) {
            service.handlePayload(payload);
            return;
        }

        LOG.warn("Unhandled 2021 payload {}", String.format("0x%04x", type));
    }

    public void setEncryptionParameters(final int encryptedSequenceNr, final byte[] sharedSessionKey) {
        huami2021ChunkedEncoder.setEncryptionParameters(encryptedSequenceNr, sharedSessionKey);
        huami2021ChunkedDecoder.setEncryptionParameters(sharedSessionKey);
    }

    @Override
    public void onFileDownloadFinish(final String url, final String filename, final byte[] data) {
        LOG.info("File received: url={} filename={} length={}", url, filename, data.length);

        if ("health_biocharge_mins_data".equals(filename) || "health_biocharge_wakeup_data".equals(filename)) {
            hybridChargeService.onFileDownloadFinish(filename, data);
            return;
        }

        if (filename.startsWith("screenshot-")) {
            GBDeviceEventScreenshot gbDeviceEventScreenshot = new GBDeviceEventScreenshot(data);
            evaluateGBDeviceEvent(gbDeviceEventScreenshot);
            return;
        }

        if (url.startsWith("voicememo://")) {
            voiceMemosService.onFileDownloadFinish(url, filename, data);
            return;
        }

        if (url.startsWith("jsapp://")) {
            // File transfer from a watch app's TransferFile outbox
            if (appsService.onWatchAppFileReceived(url, filename, data)) {
                return;
            }
        }

        final String fileDownloadsDir = "zepp-os-received-files";
        final File targetFile;
        try {
            final String validFilename = FileUtils.makeValidFileName(filename);
            final File targetFolder = new File(FileUtils.getExternalFilesDir(), fileDownloadsDir);
            //noinspection ResultOfMethodCallIgnored
            targetFolder.mkdirs();
            targetFile = new File(targetFolder, validFilename);
        } catch (final IOException e) {
            LOG.error("Failed create folder to save file", e);
            return;
        }

        try (FileOutputStream outputStream = new FileOutputStream(targetFile)) {
            final File targetFolder = new File(FileUtils.getExternalFilesDir(), fileDownloadsDir);
            //noinspection ResultOfMethodCallIgnored
            targetFolder.mkdirs();
            outputStream.write(data);
        } catch (final IOException e) {
            LOG.error("Failed to save file bytes", e);
        }
    }

    private byte bool(final boolean b) {
        return (byte) (b ? 1 : 0);
    }

    public void writeToChunked2021(final ZeppOsTransactionBuilder builder, final short type, final byte data, final boolean encrypt) {
        writeToChunked2021(builder, type, new byte[]{data}, encrypt);
    }

    public void writeToChunked2021(final ZeppOsTransactionBuilder builder, final short type, final byte[] data, final boolean encrypt) {
        huami2021ChunkedEncoder.write(chunk -> builder.write(HuamiService.UUID_CHARACTERISTIC_CHUNKEDTRANSFER_2021_WRITE, chunk), type, data, true, encrypt);
    }

    public void writeToChunked2021(final String taskName, final short type, final byte data, final boolean encrypt) {
        writeToChunked2021(taskName, type, new byte[]{data}, encrypt);
    }

    public void writeToChunked2021(final String taskName, final short type, final byte[] data, final boolean encrypt) {
        final ZeppOsTransactionBuilder builder = createZeppOsTransactionBuilder(taskName);
        writeToChunked2021(builder, type, data, encrypt);
        builder.queue();
    }

    public ZeppOsTransactionBuilder createZeppOsTransactionBuilder(final String taskName) {
        return communicator.createZeppOsTransactionBuilder(taskName);
    }
}
