/*  Copyright (C) 2025 Dany Mestas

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
package nodomain.freeyourgadget.gadgetbridge.database.schema;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.database.DBUpdateScript;
import nodomain.freeyourgadget.gadgetbridge.entities.DeviceDao;
import nodomain.freeyourgadget.gadgetbridge.entities.UserDao;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiActivityFileDao;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiActivitySampleDao;
import nodomain.freeyourgadget.gadgetbridge.util.FileUtils;

public class GadgetbridgeUpdate_131 implements DBUpdateScript {
    private static final Logger LOG = LoggerFactory.getLogger(GadgetbridgeUpdate_131.class);

    /** Pattern: yyyyMMdd'T'HHmmss_TT_SS_DD_v#.bin (codes uppercase hex). */
    private static final Pattern FILE_NAME = Pattern.compile(
            "^(\\d{8}T\\d{6})_([0-9A-Fa-f]{2})_([0-9A-Fa-f]{2})_([0-9A-Fa-f]{2})_v(\\d+)\\.bin$");

    @Override
    public void upgradeSchema(final SQLiteDatabase db) {
        XiaomiActivityFileDao.createTable(db, true);
        backfillXiaomiActivityFile(db);
        dropSampleColumnsIfPresent(db);
    }

    @Override
    public void downgradeSchema(final SQLiteDatabase db) {
        // No-op: cannot recreate the dropped columns or repopulate them.
    }

    /** Walk per-device rawFetchOperations/ tree and register each *.bin file in XIAOMI_ACTIVITY_FILE. */
    private void backfillXiaomiActivityFile(final SQLiteDatabase db) {
        final long userId = queryFirstUserId(db);
        if (userId <= 0) {
            LOG.debug("No user row found — skipping XiaomiActivityFile backfill");
            return;
        }

        final File externalFilesDir;
        try {
            externalFilesDir = FileUtils.getExternalFilesDir();
        } catch (final IOException e) {
            LOG.warn("Cannot determine external files dir, skipping XiaomiActivityFile backfill", e);
            return;
        }

        int inserted = 0;
        try (final Cursor devices = db.query(
                DeviceDao.TABLENAME,
                new String[]{"_id", DeviceDao.Properties.Identifier.columnName},
                null, null, null, null, null)) {
            while (devices.moveToNext()) {
                final long deviceId = devices.getLong(0);
                final String identifier = devices.getString(1);
                if (identifier == null) continue;
                final File rawDir = new File(
                        externalFilesDir,
                        identifier + File.separator + "rawFetchOperations");
                if (!rawDir.isDirectory()) continue;
                inserted += scanAndInsert(db, rawDir, deviceId, userId);
            }
        }
        if (inserted > 0) {
            LOG.info("Registered {} raw Xiaomi activity files in XIAOMI_ACTIVITY_FILE", inserted);
        }
    }

    private static int scanAndInsert(final SQLiteDatabase db, final File rawDir,
                                     final long deviceId, final long userId) {
        int count = 0;
        final File[] yearDirs = rawDir.listFiles(File::isDirectory);
        if (yearDirs == null) return 0;
        final SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.ROOT);
        for (final File yearDir : yearDirs) {
            final File[] typeDirs = yearDir.listFiles(File::isDirectory);
            if (typeDirs == null) continue;
            for (final File typeDir : typeDirs) {
                final File[] subtypeDirs = typeDir.listFiles(File::isDirectory);
                if (subtypeDirs == null) continue;
                for (final File subtypeDir : subtypeDirs) {
                    final File[] detailDirs = subtypeDir.listFiles(File::isDirectory);
                    if (detailDirs == null) continue;
                    for (final File detailDir : detailDirs) {
                        final File[] files = detailDir.listFiles(f -> f.isFile() && f.getName().endsWith(".bin"));
                        if (files == null) continue;
                        for (final File file : files) {
                            if (insertFile(db, file, deviceId, userId, sdf)) {
                                count++;
                            }
                        }
                    }
                }
            }
        }
        return count;
    }

    private static boolean insertFile(final SQLiteDatabase db, final File file,
                                      final long deviceId, final long userId,
                                      final SimpleDateFormat sdf) {
        final Matcher m = FILE_NAME.matcher(file.getName());
        if (!m.matches()) return false;
        final long timestamp;
        try {
            final Date d = sdf.parse(m.group(1));
            if (d == null) return false;
            timestamp = d.getTime() / 1000L;
        } catch (final ParseException e) {
            return false;
        }
        final int type;
        final int subtype;
        final int detailType;
        final int version;
        try {
            type = Integer.parseInt(m.group(2), 16);
            subtype = Integer.parseInt(m.group(3), 16);
            detailType = Integer.parseInt(m.group(4), 16);
            version = Integer.parseInt(m.group(5), 10);
        } catch (final NumberFormatException e) {
            return false;
        }

        final ContentValues cv = new ContentValues(10);
        cv.put(XiaomiActivityFileDao.Properties.DeviceId.columnName, deviceId);
        cv.put(XiaomiActivityFileDao.Properties.UserId.columnName, userId);
        cv.put(XiaomiActivityFileDao.Properties.Timestamp.columnName, timestamp);
        cv.put(XiaomiActivityFileDao.Properties.Type.columnName, type);
        cv.put(XiaomiActivityFileDao.Properties.Subtype.columnName, subtype);
        cv.put(XiaomiActivityFileDao.Properties.DetailType.columnName, detailType);
        cv.put(XiaomiActivityFileDao.Properties.Timezone.columnName, 0);
        cv.put(XiaomiActivityFileDao.Properties.Version.columnName, version);
        cv.put(XiaomiActivityFileDao.Properties.FilePath.columnName, file.getAbsolutePath());
        // CONFLICT_IGNORE: unique-index covers (device, user, ts, type, subtype, detailType)
        return db.insertWithOnConflict(
                XiaomiActivityFileDao.TABLENAME, null, cv,
                SQLiteDatabase.CONFLICT_IGNORE) > 0;
    }

    private static long queryFirstUserId(final SQLiteDatabase db) {
        try (final Cursor c = db.query(UserDao.TABLENAME,
                new String[]{"_id"}, null, null, null, null, "_id ASC", "1")) {
            if (c.moveToFirst()) return c.getLong(0);
        }
        return -1L;
    }

    /** Drop CADENCE/SPEED_RAW columns from XIAOMI_ACTIVITY_SAMPLE if a previous run of the
     *  in-development 131 schema added them. SQLite copy-table dance for portability. */
    private static void dropSampleColumnsIfPresent(final SQLiteDatabase db) {
        final boolean hasCadence = DBHelper.existsColumn(
                XiaomiActivitySampleDao.TABLENAME, "CADENCE", db);
        final boolean hasSpeedRaw = DBHelper.existsColumn(
                XiaomiActivitySampleDao.TABLENAME, "SPEED_RAW", db);
        if (!hasCadence && !hasSpeedRaw) return;

        db.beginTransaction();
        try {
            db.execSQL("ALTER TABLE " + XiaomiActivitySampleDao.TABLENAME
                    + " RENAME TO XIAOMI_ACTIVITY_SAMPLE_OLD_131");
            XiaomiActivitySampleDao.createTable(db, false);
            db.execSQL(
                    "INSERT INTO " + XiaomiActivitySampleDao.TABLENAME
                    + " (TIMESTAMP, DEVICE_ID, USER_ID, RAW_INTENSITY, STEPS, RAW_KIND,"
                    + " HEART_RATE, STRESS, SPO2, DISTANCE_CM, ACTIVE_CALORIES, ENERGY)"
                    + " SELECT TIMESTAMP, DEVICE_ID, USER_ID, RAW_INTENSITY, STEPS, RAW_KIND,"
                    + " HEART_RATE, STRESS, SPO2, DISTANCE_CM, ACTIVE_CALORIES, ENERGY"
                    + " FROM XIAOMI_ACTIVITY_SAMPLE_OLD_131");
            db.execSQL("DROP TABLE XIAOMI_ACTIVITY_SAMPLE_OLD_131");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }
}
