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
package nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.database.DBHandler;
import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.devices.GenericBodyEnergySampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.entities.Device;
import nodomain.freeyourgadget.gadgetbridge.entities.GenericBodyEnergySample;
import nodomain.freeyourgadget.gadgetbridge.entities.GenericBodyEnergySampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.User;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.AbstractZeppOsService;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsSupport;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.ZeppOsTransactionBuilder;

/**
 * Reads the HybridCharge (Body Energy) minute records from the Zepp OS debug terminal.
 *
 * <p>The watch stores them in {@code /mnt/data/health_biocharge_mins_data}. The file is
 * requested with the terminal (endpoint 0x30) and delivered in memory through File Transfer
 * V3, so nothing is written to the phone storage.</p>
 */
public class ZeppOsHybridChargeService extends AbstractZeppOsService {
    private static final Logger LOG = LoggerFactory.getLogger(ZeppOsHybridChargeService.class);

    private static final short ENDPOINT = 0x0030;
    private static final String HYBRID_CHARGE_PATH = "/mnt/data/health_biocharge_mins_data";
    private static final String HYBRID_CHARGE_WAKE_PATH = "/mnt/data/health_biocharge_wakeup_data";

    private static final int DATA_OFFSET = 0x71;
    private static final int RECORD_SIZE = 37;
    private static final int ENERGY_OFFSET = 5; // 4-byte timestamp + payload byte 1

    private static final int WAKE_DATA_OFFSET = 0x6b;
    private static final int WAKE_RECORD_SIZE = 31;
    private static final int WAKE_ENERGY_OFFSET = 9;

    private static final long REQUEST_COOLDOWN_MILLIS = 60_000L;

    public static final String PREF_WAKE_VALUE = "pref_hybrid_charge_wake";
    public static final String PREF_WAKE_TIMESTAMP = "pref_hybrid_charge_wake_ts";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile long lastRequestMillis = 0;
    private volatile boolean wakeRequested = false;

    public ZeppOsHybridChargeService(final ZeppOsSupport support) {
        super(support, true);
    }

    @Override
    public short getEndpoint() {
        return ENDPOINT;
    }

    @Override
    public void handlePayload(final byte[] payload) {
        final String text = new String(payload, StandardCharsets.UTF_8);
        LOG.info("HybridCharge terminal response ({} bytes): {}", payload.length, text);
        if (text.startsWith("error")) {
            lastRequestMillis = 0;
        }
    }

    @Override
    public void dispose() {
        executor.shutdownNow();
    }

    public void requestSync() {
        final long now = System.currentTimeMillis();
        if (now - lastRequestMillis < REQUEST_COOLDOWN_MILLIS) {
            LOG.debug("HybridCharge request already in progress, skipping");
            return;
        }
        lastRequestMillis = now;
        wakeRequested = false;

        LOG.info("HybridCharge: requesting {}", HYBRID_CHARGE_PATH);
        sendGetFile(HYBRID_CHARGE_PATH);
    }

    /**
     * Called from {@link ZeppOsSupport} when the File Transfer V3 request completes. The bytes
     * are parsed directly from memory and never saved to disk.
     */
    public void onFileDownloadFinish(final String filename, final byte[] data) {
        LOG.info("HybridCharge file received: {} ({} bytes)", filename, data.length);

        if (HYBRID_CHARGE_PATH.endsWith(filename)) {
            // Wait for the minute file to be fully transferred before asking for the wake file,
            // since File Transfer V3 handles a single transfer at a time.
            if (!wakeRequested) {
                wakeRequested = true;
                sendGetFile(HYBRID_CHARGE_WAKE_PATH);
            }
            executor.execute(() -> parseAndStore(data, DATA_OFFSET, RECORD_SIZE, ENERGY_OFFSET, "minute"));
        } else if (HYBRID_CHARGE_WAKE_PATH.endsWith(filename)) {
            wakeRequested = false;
            lastRequestMillis = 0;
            executor.execute(() -> parseAndStore(data, WAKE_DATA_OFFSET, WAKE_RECORD_SIZE, WAKE_ENERGY_OFFSET, "wake"));
        }
    }

    private void sendGetFile(final String path) {
        final ZeppOsTransactionBuilder builder = createTransactionBuilder("hybridcharge getfile");
        write(builder, ("hm:fs+getfile=" + path).getBytes(StandardCharsets.UTF_8));
        builder.queue();
    }

    private void parseAndStore(final byte[] data, final int dataOffset, final int recordSize,
                               final int energyOffset, final String label) {
        if (data.length < dataOffset + recordSize) {
            LOG.warn("HybridCharge {} file too short: {} bytes", label, data.length);
            return;
        }

        final List<long[]> records = new ArrayList<>();
        final int available = (data.length - dataOffset) / recordSize;
        int count = available;
        if (data.length > 0x3c && data[0] == 'S' && data[1] == 'H') {
            final int headerRecordSize = readLe32(data, 0x34);
            final int headerCount = readLe32(data, 0x38);
            if (headerRecordSize == recordSize && headerCount > 0) {
                count = Math.min(headerCount, available);
            }
        }

        long lastTimestamp = 0;
        for (int i = 0; i < count; i++) {
            final int offset = dataOffset + i * recordSize;
            final long timestamp = readLe32(data, offset) & 0xffffffffL;
            if (timestamp < 1_600_000_000L || timestamp > System.currentTimeMillis() / 1000L + 86_400L) {
                continue;
            }

            final int energy = data[offset + energyOffset] & 0xff;
            if (energy <= 0 || energy > 100) {
                continue;
            }

            if (timestamp == lastTimestamp) {
                continue;
            }
            lastTimestamp = timestamp;
            records.add(new long[]{timestamp * 1000L, energy});
        }

        if (records.isEmpty()) {
            LOG.info("HybridCharge {}: no valid records found", label);
            return;
        }

        if ("wake".equals(label)) {
            final long[] latest = records.get(records.size() - 1);
            GBApplication.getDeviceSpecificSharedPrefs(getSupport().getDevice().getAddress())
                    .edit()
                    .putInt(PREF_WAKE_VALUE, (int) latest[1])
                    .putLong(PREF_WAKE_TIMESTAMP, latest[0])
                    .apply();
        }

        int inserted = 0;
        try (DBHandler db = GBApplication.acquireDB()) {
            final DaoSession session = db.getDaoSession();
            final Device device = DBHelper.getDevice(getSupport().getDevice(), session);
            if (device == null) {
                LOG.warn("HybridCharge: device not found in database");
                return;
            }
            final User user = DBHelper.getUser(session);
            final GenericBodyEnergySampleProvider provider =
                    new GenericBodyEnergySampleProvider(getSupport().getDevice(), session);

            final long rangeStart = readLe32(data, dataOffset) * 1000L;
            final long rangeEnd = readLe32(data, dataOffset + (count - 1) * recordSize) * 1000L;
            final List<GenericBodyEnergySample> existingSamples = provider.getAllSamples(rangeStart, rangeEnd);
            final Map<Long, Integer> existing = new HashMap<>();
            for (final GenericBodyEnergySample sample : existingSamples) {
                existing.put(sample.getTimestamp(), sample.getEnergy());
            }

            final Map<Long, Integer> incoming = new HashMap<>();
            final List<GenericBodyEnergySample> samples = new ArrayList<>(records.size());
            for (final long[] record : records) {
                incoming.put(record[0], (int) record[1]);
                final Integer oldValue = existing.get(record[0]);
                if (oldValue != null && oldValue == (int) record[1]) {
                    continue;
                }
                samples.add(new GenericBodyEnergySample(record[0], device.getId(), user.getId(), (int) record[1]));
            }

            if ("minute".equals(label)) {
                // Remove stale rows from earlier parses (including sentinel 255 records) and
                // preserve the wake-up sample, which is written by the wake file.
                final long wakeTimestamp = GBApplication.getDeviceSpecificSharedPrefs(
                        getSupport().getDevice().getAddress()).getLong(PREF_WAKE_TIMESTAMP, 0);
                final List<GenericBodyEnergySample> stale = new ArrayList<>();
                for (final GenericBodyEnergySample sample : existingSamples) {
                    if (!incoming.containsKey(sample.getTimestamp()) && sample.getTimestamp() != wakeTimestamp) {
                        stale.add(sample);
                    }
                }
                if (!stale.isEmpty()) {
                    final List<Long> staleTimestamps = new ArrayList<>(stale.size());
                    for (final GenericBodyEnergySample sample : stale) {
                        staleTimestamps.add(sample.getTimestamp());
                    }
                    provider.getSampleDao().queryBuilder()
                            .where(GenericBodyEnergySampleDao.Properties.Timestamp.in(staleTimestamps),
                                    GenericBodyEnergySampleDao.Properties.DeviceId.eq(device.getId()))
                            .buildDelete()
                            .executeDeleteWithoutDetachingEntities();
                    LOG.info("HybridCharge minute: removed {} stale samples", stale.size());
                }
            }

            if (!samples.isEmpty()) {
                provider.addSamples(samples);
                inserted = samples.size();
            }
        } catch (final Exception e) {
            LOG.error("HybridCharge: failed to store samples", e);
            return;
        }

        LOG.info("HybridCharge {}: stored {} new samples ({} valid records)", label, inserted, records.size());
    }

    private static int readLe32(final byte[] data, final int offset) {
        return (data[offset] & 0xff)
                | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16)
                | ((data[offset + 3] & 0xff) << 24);
    }
}
