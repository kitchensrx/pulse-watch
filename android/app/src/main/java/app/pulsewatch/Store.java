package app.pulsewatch;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/** On-phone store for everything recorded in the background. The web screens copy from here into their own database. */
public final class Store extends SQLiteOpenHelper {
    private static Store inst;

    public static synchronized Store get(Context c) {
        if (inst == null) inst = new Store(c.getApplicationContext());
        return inst;
    }

    private Store(Context c) { super(c, "pulsewatch.db", null, 2); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE samples(t INTEGER PRIMARY KEY, hr INTEGER, rr TEXT)");
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER, type TEXT, label TEXT, kind TEXT, severity INTEGER, hr_at INTEGER)");
        createBio(db);
    }

    private static void createBio(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS bio(t INTEGER PRIMARY KEY, hr INTEGER, steps INTEGER, activity INTEGER, skin REAL, gx REAL, gy REAL, gz REAL, dyn REAL, state INTEGER, b82 INTEGER, quality INTEGER)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldV, int newV) { if (oldV < 2) createBio(db); }

    /** Saves sensor-summary records; also fills heart-rate gaps (no live reading within 1.5 s) from them. */
    public synchronized void insertBio(List<Whoop5.Bio> list) {
        if (list.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            SQLiteStatement st = db.compileStatement("INSERT OR REPLACE INTO bio(t,hr,steps,activity,skin,gx,gy,gz,dyn,state,b82,quality) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)");
            SQLiteStatement near = db.compileStatement("SELECT COUNT(*) FROM samples WHERE t BETWEEN ? AND ?");
            SQLiteStatement hrIns = db.compileStatement("INSERT OR IGNORE INTO samples(t,hr,rr) VALUES(?,?,?)");
            for (Whoop5.Bio b : list) {
                st.bindLong(1, b.t); st.bindLong(2, b.hr); st.bindLong(3, b.steps); st.bindLong(4, b.activity);
                bindF(st, 5, b.skin); bindF(st, 6, b.gx); bindF(st, 7, b.gy); bindF(st, 8, b.gz); bindF(st, 9, b.dyn);
                st.bindLong(10, b.state); st.bindLong(11, b.b82); st.bindLong(12, b.quality);
                st.executeInsert(); st.clearBindings();
                if (b.hr >= 25 && b.hr <= 250) {
                    near.bindLong(1, b.t - 1500); near.bindLong(2, b.t + 1500);
                    if (near.simpleQueryForLong() == 0) {
                        hrIns.bindLong(1, b.t); hrIns.bindLong(2, b.hr); hrIns.bindString(3, new Sample(b.t, b.hr, b.rr).rrString());
                        hrIns.executeInsert(); hrIns.clearBindings();
                    }
                    near.clearBindings();
                }
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    private static void bindF(SQLiteStatement st, int i, float v) { if (Float.isNaN(v)) st.bindNull(i); else st.bindDouble(i, v); }

    /** Compact JSON rows: [t,hr,steps,activity,skin,gx,gy,gz,dyn,state,b82] */
    public synchronized String bioSince(long since, int limit) {
        Cursor c = getReadableDatabase().rawQuery("SELECT t,hr,steps,activity,skin,gx,gy,gz,dyn,state,b82 FROM bio WHERE t>? ORDER BY t LIMIT " + limit,
                new String[]{String.valueOf(since)});
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        while (c.moveToNext()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('[');
            for (int i = 0; i < 11; i++) {
                if (i > 0) sb.append(',');
                if (c.isNull(i)) sb.append("null");
                else if (i >= 4 && i <= 8) sb.append(Math.round(c.getDouble(i) * 1000) / 1000.0);
                else sb.append(c.getLong(i));
            }
            sb.append(']');
        }
        c.close();
        return sb.append(']').toString();
    }

    public synchronized void insertSamples(List<Sample> list) {
        if (list.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            SQLiteStatement st = db.compileStatement("INSERT OR REPLACE INTO samples(t,hr,rr) VALUES(?,?,?)");
            for (Sample s : list) {
                st.bindLong(1, s.t); st.bindLong(2, s.hr); st.bindString(3, s.rrString());
                st.executeInsert(); st.clearBindings();
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    public synchronized long insertEvent(long t, String type, String label, String kind, int severity, int hrAt) {
        ContentValues v = new ContentValues();
        v.put("t", t); v.put("type", type); v.put("label", label);
        if (kind != null) v.put("kind", kind);
        if (severity > 0) v.put("severity", severity);
        if (hrAt > 0) v.put("hr_at", hrAt);
        return getWritableDatabase().insert("events", null, v);
    }

    /** Compact JSON: [[t,hr,"rr rr"],...] */
    public synchronized String samplesSince(long since, int limit) {
        Cursor c = getReadableDatabase().rawQuery("SELECT t,hr,rr FROM samples WHERE t>? ORDER BY t LIMIT " + limit,
                new String[]{String.valueOf(since)});
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        while (c.moveToNext()) {
            if (!first) sb.append(',');
            first = false;
            String rr = c.getString(2);
            sb.append('[').append(c.getLong(0)).append(',').append(c.getInt(1)).append(",\"").append(rr == null ? "" : rr).append("\"]");
        }
        c.close();
        return sb.append(']').toString();
    }

    public synchronized String eventsSince(long sinceId) {
        Cursor c = getReadableDatabase().rawQuery("SELECT id,t,type,label,kind,severity,hr_at FROM events WHERE id>? ORDER BY id",
                new String[]{String.valueOf(sinceId)});
        JSONArray arr = new JSONArray();
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("nid", c.getLong(0)); o.put("t", c.getLong(1)); o.put("type", c.getString(2)); o.put("label", c.getString(3));
                if (!c.isNull(4)) o.put("kind", c.getString(4));
                if (!c.isNull(5)) o.put("severity", c.getInt(5));
                if (!c.isNull(6)) o.put("hrAt", c.getInt(6));
                arr.put(o);
            }
        } catch (Exception ignored) { }
        c.close();
        return arr.toString();
    }

    public synchronized void prune(long before) {
        getWritableDatabase().delete("samples", "t<?", new String[]{String.valueOf(before)});
        getWritableDatabase().delete("bio", "t<?", new String[]{String.valueOf(before)});
    }
}
