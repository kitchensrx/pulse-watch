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

    private Store(Context c) { super(c, "pulsewatch.db", null, 1); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE samples(t INTEGER PRIMARY KEY, hr INTEGER, rr TEXT)");
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER, type TEXT, label TEXT, kind TEXT, severity INTEGER, hr_at INTEGER)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldV, int newV) { }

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
    }
}
