package shminterop.shmbridge.phone;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Phone-side store of the watch's minute epochs and of the records Health+ already accepted
 * ({@code health.db}, docs/shealth-local-sync.md). Epochs are upserted by minute (a re-sent epoch
 * replaces the stored one); rows older than {@link #RETENTION_DAYS} are pruned.
 */
final class HealthStore extends SQLiteOpenHelper {

    static final int RETENTION_DAYS = 30;

    HealthStore(Context ctx) {
        super(ctx, "health.db", null, 1);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE epoch (m INTEGER PRIMARY KEY, s INTEGER, h INTEGER, hn INTEGER,"
                + " hl INTEGER, hh INTEGER, a INTEGER, w INTEGER)");
        db.execSQL("CREATE TABLE sent (key TEXT PRIMARY KEY, ts INTEGER)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {}

    /** Stores the epochs in one transaction. */
    void upsert(List<Epoch> epochs) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ContentValues cv = new ContentValues();
            for (Epoch e : epochs) {
                cv.put("m", e.m); cv.put("s", e.s); cv.put("h", e.h); cv.put("hn", e.hn);
                cv.put("hl", e.hl); cv.put("hh", e.hh); cv.put("a", e.a); cv.put("w", e.w);
                db.insertWithOnConflict("epoch", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** Epochs with {@code fromMin <= m < toMin}, ascending. */
    List<Epoch> query(long fromMin, long toMin) {
        List<Epoch> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT m,s,h,hn,hl,hh,a,w FROM epoch WHERE m >= ? AND m < ? ORDER BY m",
                new String[] {String.valueOf(fromMin), String.valueOf(toMin)})) {
            while (c.moveToNext()) {
                out.add(new Epoch(c.getLong(0), c.getInt(1), c.getInt(2), c.getInt(3), c.getInt(4),
                        c.getInt(5), c.getInt(6), c.getInt(7)));
            }
        }
        return out;
    }

    int count() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM epoch", null)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    /** Newest stored minute, -1 when empty. */
    long newestMinute() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT MAX(m) FROM epoch", null)) {
            return c.moveToFirst() && !c.isNull(0) ? c.getLong(0) : -1;
        }
    }

    /** Oldest stored minute, -1 when empty. */
    long oldestMinute() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT MIN(m) FROM epoch", null)) {
            return c.moveToFirst() && !c.isNull(0) ? c.getLong(0) : -1;
        }
    }

    /** Counts of sent keys per kind: {hr, steps, sleep}. */
    int[] sentCounts() {
        int[] out = new int[3];
        try (Cursor c = getReadableDatabase().rawQuery("SELECT key FROM sent", null)) {
            while (c.moveToNext()) {
                String k = c.getString(0);
                if (k.startsWith("hr:")) out[0]++;
                else if (k.startsWith("steps:")) out[1]++;
                else if (k.startsWith("sleep:")) out[2]++;
            }
        }
        return out;
    }

    boolean isSent(String key) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM sent WHERE key = ?", new String[] {key})) {
            return c.moveToFirst();
        }
    }

    /** The subset of {@code keys} that is not in {@code sent}. */
    Set<String> unsent(Collection<String> keys) {
        Set<String> out = new HashSet<>();
        for (String k : keys) if (!isSent(k)) out.add(k);
        return out;
    }

    void markSent(Collection<String> keys) {
        SQLiteDatabase db = getWritableDatabase();
        long now = System.currentTimeMillis();
        db.beginTransaction();
        try {
            ContentValues cv = new ContentValues();
            for (String k : keys) {
                cv.put("key", k);
                cv.put("ts", now);
                db.insertWithOnConflict("sent", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** Deletes epochs and sent rows older than the retention. */
    void prune(long nowMs) {
        long cutoff = nowMs - RETENTION_DAYS * 24L * 3600_000L;
        SQLiteDatabase db = getWritableDatabase();
        db.delete("epoch", "m < ?", new String[] {String.valueOf(cutoff / 60000)});
        db.delete("sent", "ts < ?", new String[] {String.valueOf(cutoff)});
    }
}
