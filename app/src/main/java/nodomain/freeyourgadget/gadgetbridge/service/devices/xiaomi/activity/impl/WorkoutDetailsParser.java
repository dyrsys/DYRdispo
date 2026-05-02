/*  Copyright (C) 2025 José Rebelo, Martin Schitter, Dany Mestas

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
package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl;

import android.content.Context;
import android.widget.Toast;

import androidx.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.database.DBHandler;
import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.devices.DeviceCoordinator;
import nodomain.freeyourgadget.gadgetbridge.devices.SampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.BaseActivitySummary;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.entities.Device;
import nodomain.freeyourgadget.gadgetbridge.entities.User;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiActivitySample;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.ActivityPoint;
import nodomain.freeyourgadget.gadgetbridge.model.ActivityTrack;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityParser;
import nodomain.freeyourgadget.gadgetbridge.util.GB;

public class WorkoutDetailsParser extends XiaomiActivityParser {
    private static final Logger LOG = LoggerFactory.getLogger(WorkoutDetailsParser.class);

    /** Per-record output of {@link #parseBytes}. Fields are nullable when the version
     *  format does not encode them. Decoupled from {@link XiaomiActivitySample} so parsed
     *  metrics never touch the sample table — provider re-parses raw bytes on demand. */
    public static final class WorkoutDetailRecord {
        public int ts;
        public int hr;
        public Integer steps;
        public Integer spo2;
        public Integer cadence;
        public Integer speedRaw;
    }

    @Override
    public boolean parse(final Context context, final GBDevice gbDevice, final XiaomiActivityFileId fileId, final byte[] bytes) {
        final List<WorkoutDetailRecord> records = parseBytes(fileId, bytes);
        if (records == null) {
            return false;
        }

        try (DBHandler handler = GBApplication.acquireDB()) {
            final DaoSession session = handler.getDaoSession();
            final DeviceCoordinator coordinator = gbDevice.getDeviceCoordinator();
            @SuppressWarnings("unchecked")
            final SampleProvider<XiaomiActivitySample> sampleProvider =
                    (SampleProvider<XiaomiActivitySample>) coordinator.getSampleProvider(gbDevice, session);
            final Device device = DBHelper.getDevice(gbDevice, session);
            final User user = DBHelper.getUser(session);

            final BaseActivitySummary summary = findOrCreateBaseActivitySummary(session, device, user, fileId);
            final int rawKind = summary.getActivityKind();

            final XiaomiActivitySample[] samples = new XiaomiActivitySample[records.size()];
            for (int i = 0; i < records.size(); i++) {
                final WorkoutDetailRecord r = records.get(i);
                final XiaomiActivitySample sample = new XiaomiActivitySample();
                sample.setTimestamp(r.ts);
                sample.setHeartRate(r.hr);
                if (r.steps != null) sample.setSteps(r.steps);
                if (r.spo2 != null) sample.setSpo2(r.spo2);
                sample.setDevice(device);
                sample.setUser(user);
                sample.setProvider(sampleProvider);
                sample.setRawKind(rawKind);
                samples[i] = sample;
            }

            LOG.debug("Saving {} workout detail samples to DB", samples.length);
            sampleProvider.addGBActivitySamples(samples);

            return true;
        } catch (final Exception e) {
            GB.toast(context, "Error saving workout detail samples", Toast.LENGTH_LONG, GB.ERROR, e);
            LOG.error("Error saving workout detail samples", e);
            return false;
        }
    }

    /**
     * Build an ActivityTrack from DETAILS binary data for non-GPS workouts.
     * ActivityPoints carry HR, cadence, and (v6) speed but no GPS location.
     * Returns null on parse failure or if there are no records.
     */
    @Nullable
    public ActivityTrack getActivityTrack(final XiaomiActivityFileId fileId, final byte[] bytes) {
        final List<WorkoutDetailRecord> records = parseBytes(fileId, bytes);
        if (records == null || records.isEmpty()) {
            return null;
        }
        final ActivityTrack track = new ActivityTrack();
        for (final WorkoutDetailRecord r : records) {
            final ActivityPoint.Builder builder = new ActivityPoint.Builder(new Date(r.ts * 1000L));
            applyMetrics(builder, fileId.getVersion(), r);
            // No GPS location for non-GPS activities — map will not render, charts still work
            track.addTrackPoint(builder.build());
        }
        return track;
    }

    /** v6 treadmill: speedRaw is uint24 inverse pace, m/s ≈ 256000 / speedRaw.
     *  Bound: treadmills cap around 25 km/h (~7 m/s); reject anything above 20 m/s as noise. */
    private static void applyMetrics(final ActivityPoint.Builder builder,
                                     final int version,
                                     final WorkoutDetailRecord r) {
        if (r.hr > 0) builder.setHeartRate(r.hr);
        if (r.cadence != null && r.cadence > 0) builder.setCadence(r.cadence);
        if (version == 6 && r.speedRaw != null && r.speedRaw > 0) {
            final float speedMps = 256000f / r.speedRaw;
            if (speedMps > 0f && speedMps < 20f) {
                builder.setSpeed(speedMps);
            }
        }
    }

    /** Apply parsed DETAILS metrics onto pre-built track points (e.g. GPS points) by
     *  matching unix-second timestamps. Used by XiaomiActivityTrackProvider when a workout
     *  has both GPS_TRACK and DETAILS files. */
    public static void mergeOntoPoints(final List<ActivityPoint> points,
                                       final XiaomiActivityFileId fileId,
                                       final byte[] bytes) {
        final List<WorkoutDetailRecord> records = parseBytes(fileId, bytes);
        if (records == null || records.isEmpty()) return;
        final java.util.Map<Integer, WorkoutDetailRecord> byTs = new java.util.HashMap<>(records.size());
        for (final WorkoutDetailRecord r : records) byTs.put(r.ts, r);
        final int version = fileId.getVersion();
        for (final ActivityPoint p : points) {
            final int ts = (int) (p.getTime().getTime() / 1000L);
            final WorkoutDetailRecord r = byTs.get(ts);
            if (r == null) continue;
            if (r.hr > 0) p.setHeartRate(r.hr);
            if (r.cadence != null && r.cadence > 0) p.setCadence(r.cadence);
            if (version == 6 && r.speedRaw != null && r.speedRaw > 0) {
                final float speedMps = 256000f / r.speedRaw;
                if (speedMps > 0f && speedMps < 20f) p.setSpeed(speedMps);
            }
        }
    }

    /**
     * Parse DETAILS binary data into a list of records.
     * Returns null on parse failure (bad version/signature), empty list if no records.
     */
    @Nullable
    public static List<WorkoutDetailRecord> parseBytes(final XiaomiActivityFileId fileId, final byte[] bytes) {
        final int version = fileId.getVersion();
        final int segmentHeaderSize;
        final int recordSize;
        // Position of start-timestamp field within segment header
        final int tsPosition;
        final byte[] expectedSignature;

        switch (version) {
            case 2:
                // Signature: 0xC0 (1 byte), segment header 9 bytes, 2-byte records: [hr][calories]
                expectedSignature = new byte[]{(byte) 0xC0};
                segmentHeaderSize = 9;
                recordSize = 2;
                tsPosition = 4;
                break;
            case 3:
                // Signature: "ccccc0" = CC CC C0 (3 bytes), segment header 17 bytes, 6-byte records
                expectedSignature = new byte[]{(byte) 0xCC, (byte) 0xCC, (byte) 0xC0};
                segmentHeaderSize = 17;
                recordSize = 6;
                tsPosition = 8;
                break;
            case 4:
                // Signature: FF FF (2 bytes), segment header 13 bytes, 3-byte records: [hr][events][stroke_rate].
                // Multi-segment file used by rowing workouts (interval-style: alternating active/rest).
                // Segment header layout:
                //   offset 0-3:  int32 nr      — record count for this segment
                //   offset 4-7:  int32 ts      — segment start, unix seconds
                //   offset 8:    byte  phase   — 0x81 = active rowing, 0x82 = rest/transition
                //   offset 9-12: int32 strokes — strokes count for this segment;
                //                                sum across segments matches summary STROKES.
                expectedSignature = new byte[]{(byte) 0xFF, (byte) 0xFF};
                segmentHeaderSize = 13;
                recordSize = 3;
                tsPosition = 4;
                break;
            case 5:
                // Signature: "ecccc00cc0" = EC CC C0 0C C0 (5 bytes), segment header 17 bytes, 8-byte records
                expectedSignature = new byte[]{(byte) 0xEC, (byte) 0xCC, (byte) 0xC0, (byte) 0x0C, (byte) 0xC0};
                segmentHeaderSize = 17;
                recordSize = 8;
                tsPosition = 8;
                break;
            case 6:
                // Signature: FF FF 8B FF (4 bytes), segment header 13 bytes, 12-byte records.
                // Used by treadmill workouts with high-res HR + cadence + raw speed.
                // Segment header layout:
                //   offset 0-3:  int32 nr            — record count for this segment
                //   offset 4-7:  int32 ts            — segment start, unix seconds
                //   offset 8:    byte  phase         — only 0x7f observed; semantic unconfirmed
                //   offset 9-12: int32 distance      — meters; matches summary DISTANCE_METERS
                expectedSignature = new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0x8B, (byte) 0xFF};
                segmentHeaderSize = 13;
                recordSize = 12;
                tsPosition = 4;
                break;
            default:
                LOG.warn("Unable to parse workout details version {}", version);
                return null;
        }

        // nrPosition = position of record count within segment header, always tsPosition - 4
        final int nrPosition = tsPosition - 4;

        // Validate signature at byte offset 8 (after 7-byte fileId + 1 padding)
        final byte[] actualSignature = Arrays.copyOfRange(bytes, 8, 8 + expectedSignature.length);
        if (!Arrays.equals(expectedSignature, actualSignature)) {
            LOG.warn("Unexpected signature for v{}: expected {} got {}",
                    version, GB.hexdump(expectedSignature), GB.hexdump(actualSignature));
            return null;
        }

        final ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        buf.limit(buf.limit() - 4); // strip CRC32

        buf.get(new byte[7]); // skip fileId
        final byte padding = buf.get();
        if (padding != 0) {
            LOG.warn("Expected 0 padding after fileId, got {}", padding);
        }
        buf.get(new byte[expectedSignature.length]); // skip signature

        final List<WorkoutDetailRecord> records = new ArrayList<>();

        while (buf.position() < buf.limit()) {
            // Read segment header
            if (buf.remaining() < segmentHeaderSize) {
                LOG.warn("Not enough bytes for segment header, stopping");
                break;
            }
            final byte[] segmentHeaderBytes = new byte[segmentHeaderSize];
            buf.get(segmentHeaderBytes);
            final ByteBuffer segHdr = ByteBuffer.wrap(segmentHeaderBytes).order(ByteOrder.LITTLE_ENDIAN);
            final int nr = segHdr.getInt(nrPosition);
            int ts = segHdr.getInt(tsPosition);
            LOG.debug("Segment: {} records starting at ts={}", nr, ts);

            final int segmentEnd = buf.position() + nr * recordSize;
            if (segmentEnd > buf.limit()) {
                LOG.warn("Segment claims {} records but only {} bytes remain, clamping",
                        nr, buf.remaining());
            }

            while (buf.position() < Math.min(segmentEnd, buf.limit())) {
                final WorkoutDetailRecord r = new WorkoutDetailRecord();
                r.ts = ts;

                switch (version) {
                    case 2:
                        r.hr = buf.get() & 0xFF;
                        buf.get(); // calories — not stored (see DailyDetailsParser for calorie parsing)
                        break;
                    case 3:
                        buf.get(); // calories
                        r.hr = buf.get() & 0xFF;
                        // Raw speed int32 from device; unit TBD — kept for potential future calibration,
                        // not exposed to ActivityPoint until unit is confirmed empirically.
                        r.speedRaw = buf.getInt();
                        break;
                    case 4:
                        // Rowing 3-byte record. Stroke rate already in strokes/min (matches summary
                        // averageCadence unit). Verified against rowing workout: per-record stroke
                        // rate range 12-71 with avg ~34, summary range typically 30-40 spm.
                        r.hr = buf.get() & 0xFF;
                        buf.get(); // events/flags (mostly 0, occasional 1)
                        r.cadence = buf.get() & 0xFF;
                        break;
                    case 5:
                        r.steps = buf.get() & 0xFF;
                        r.hr = buf.get() & 0xFF;
                        buf.get(); // events/flags
                        buf.get(); // calories — not stored (see DailyDetailsParser for calorie parsing)
                        r.spo2 = buf.get() & 0xFF;
                        r.cadence = buf.get() & 0xFF;
                        buf.getShort(); // pace
                        break;
                    case 6:
                        r.steps = buf.get() & 0xFF;
                        r.hr = buf.get() & 0xFF;
                        buf.get(); // events/flags
                        // Stored as stride rate (strides/min); × 2 yields steps/min to match the
                        // summary's averageCadence unit. Verified against a 9 km/h treadmill workout
                        // whose summary averageCadence = 163 spm matched 2 × mean(byte3) once
                        // warmup/cooldown were included.
                        r.cadence = (buf.get() & 0xFF) * 2;
                        buf.getInt(); // 4 unknown bytes (typically zero)
                        buf.get();    // 1 unknown byte (typically zero)
                        // Raw speed as 3-byte LE uint24; appears to encode inverse pace (≈ 256000 / speedRaw m/s),
                        // not yet calibrated against more workouts.
                        final int speedLo = buf.get() & 0xFF;
                        final int speedMid = buf.get() & 0xFF;
                        final int speedHi = buf.get() & 0xFF;
                        r.speedRaw = speedLo | (speedMid << 8) | (speedHi << 16);
                        break;
                }

                LOG.trace("Sample: ts={} hr={}", ts, r.hr);
                records.add(r);
                ts++;
            }
        }

        return records;
    }
}
