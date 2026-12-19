package app.pulsewatch;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service that keeps the strap connected all day, stores every reading,
 * runs the alert logic, and offers quick symptom logging from the notification.
 */
@SuppressLint("MissingPermission")
public class HrService extends Service {
    public static final String ACT_START = "app.pulsewatch.START", ACT_STOP = "app.pulsewatch.STOP",
            ACT_LOG = "app.pulsewatch.LOG", ACT_NOSYM = "app.pulsewatch.NOSYM";
    static final String CH_LIVE = "live", CH_ALERT = "alerts";
    static final int NOTIF_LIVE = 1, NOTIF_ALERT = 2;
    static final UUID HR_SVC = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    static final UUID HR_MEAS = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb");
    static final UUID BATT_SVC = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    static final UUID BATT_LVL = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public interface Listener {
        void onSample(Sample s);
        void onStatus(String json);
        void onAlert(String kind, String text);
        void onEvent();
    }

    public static volatile Listener listener;
    public static volatile HrService instance;
    public static volatile String statusJson = "{\"text\":\"Not connected\",\"state\":\"\",\"want\":false}";
    public static final Detector detector = new Detector();

    private BluetoothGatt gatt;
    private String address, name = "strap";
    private volatile boolean want, connected;
    private int battery = -1, lastHr;
    private long lastNotif, lastFlush, lastSampleAt;
    private String lastLogged = "";
    private final List<Sample> pending = new ArrayList<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Handler main;
    private Store store;

    // ---------- sensor capture: raw packets from Whoop's private service, for decoding extra sensors ----------
    public static File captureFile(Context c) { return new File(c.getFilesDir(), "sensor-capture.txt"); }
    static boolean captureOn(Context c) { return prefs(c).getBoolean("capture", false); }
    private void capture(String line) {
        final String l = System.currentTimeMillis() + " " + line + "\n";
        io.execute(() -> {
            File f = captureFile(this);
            if (f.length() > 50L * 1024 * 1024) return;
            try (FileWriter w = new FileWriter(f, true)) { w.write(l); } catch (Exception ignored) { }
        });
    }
    static String hex(byte[] v) {
        StringBuilder sb = new StringBuilder();
        if (v != null) for (byte b : v) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }
    private static boolean standard(UUID u) { return u.toString().startsWith("0000") && u.toString().endsWith("-0000-1000-8000-00805f9b34fb"); }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("pulsewatch", MODE_PRIVATE); }

    public static void loadConfig(Context c) {
        SharedPreferences p = prefs(c);
        try { detector.setSettings(new JSONObject(p.getString("settings", "{}"))); } catch (Exception ignored) { }
        try { String m = p.getString("model", null); if (m != null) detector.setModel(new JSONObject(m)); } catch (Exception ignored) { }
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        main = new Handler(Looper.getMainLooper());
        store = Store.get(this);
        createChannels();
        loadConfig(this);
        io.execute(() -> store.prune(System.currentTimeMillis() - 30L * 86_400_000L));
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent == null || intent.getAction() == null ? ACT_START : intent.getAction();
        switch (act) {
            case ACT_STOP:
                want = false;
                prefs(this).edit().putBoolean("want", false).apply();
                closeGatt();
                flush();
                setStatus("Not connected", "", false);
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                return START_NOT_STICKY;
            case ACT_LOG:
                goForeground("Logging…");
                logSymptom(intent.getStringExtra("label"));
                stopIfIdle();
                return START_STICKY;
            case ACT_NOSYM:
                goForeground("…");
                io.execute(() -> store.insertEvent(System.currentTimeMillis(), "note", "No symptoms with last alert", null, 0, 0));
                ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(NOTIF_ALERT);
                notifyListenerEvent();
                stopIfIdle();
                return START_STICKY;
            default:
                SharedPreferences p = prefs(this);
                address = p.getString("address", null);
                name = p.getString("name", "strap");
                goForeground("Connecting to " + name + "…");
                if (address == null) { stopSelf(); return START_NOT_STICKY; }
                want = true;
                p.edit().putBoolean("want", true).apply();
                if (!connected) connect();
                return START_STICKY;
        }
    }

    /** Started only to log something while not recording: don't leave a notification behind. */
    private void stopIfIdle() {
        if (!want) main.postDelayed(() -> { if (!want) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); } }, 1500);
    }

    @Override public void onDestroy() {
        flush();
        closeGatt();
        instance = null;
        super.onDestroy();
    }

    // ---------- Bluetooth ----------
    private void connect() {
        if (!want) return;
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        if (ad == null || !ad.isEnabled()) {
            setStatus("Bluetooth is off. Waiting for it to come back on…", "wait", true);
            main.postDelayed(this::connect, 15_000);
            return;
        }
        try {
            closeGatt();
            BluetoothDevice d = ad.getRemoteDevice(address);
            setStatus("Looking for " + name + "…", "wait", true);
            // autoConnect=true: Android keeps waiting for the strap and reconnects by itself when it's back in range.
            gatt = d.connectGatt(this, true, cb, BluetoothDevice.TRANSPORT_LE);
        } catch (Exception e) {
            setStatus("Couldn't connect: " + e.getMessage(), "wait", true);
            main.postDelayed(this::connect, 30_000);
        }
    }

    private void closeGatt() {
        if (gatt != null) { try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) { } gatt = null; }
        connected = false;
    }

    private final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true;
                setStatus(name + " connected", "ok", true);
                main.postDelayed(() -> { try { g.discoverServices(); } catch (Exception ignored) { } }, 600);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                boolean was = connected;
                connected = false;
                clearOps();
                w5Cmd = null;
                historyOpen = false;
                flushBio(null);
                if (was) {
                    io.execute(() -> store.insertEvent(System.currentTimeMillis(), "note", "Strap disconnected", null, 0, 0));
                    notifyListenerEvent();
                }
                if (want) {
                    setStatus("Strap out of range. Will reconnect automatically…", "wait", true);
                    // A clean failure keeps autoConnect pending; an error status needs a fresh attempt.
                    if (status != BluetoothGatt.GATT_SUCCESS) main.postDelayed(HrService.this::connect, 5_000);
                }
            }
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService svc = g.getService(HR_SVC);
            BluetoothGattCharacteristic ch = svc == null ? null : svc.getCharacteristic(HR_MEAS);
            clearOps();
            enqueue(() -> { if (!g.requestMtu(247)) opDone(); });
            if (ch == null) setStatus("Connected, but no heart-rate signal. Turn on Heart Rate Broadcast in the Whoop app.", "wait", true);
            else subscribe(g, ch);
            boolean cap = captureOn(HrService.this);
            if (cap) {
                StringBuilder map = new StringBuilder("SERVICES " + name);
                for (BluetoothGattService sv : g.getServices()) {
                    map.append(" | svc ").append(sv.getUuid());
                    for (BluetoothGattCharacteristic c : sv.getCharacteristics()) map.append(" chr ").append(c.getUuid()).append(" props=").append(c.getProperties());
                }
                capture(map.toString());
            }
            // WHOOP 5/MG private channel: listen (and, in full mode, drive history sync).
            BluetoothGattService w5 = g.getService(Whoop5.SVC);
            w5Cmd = w5 == null ? null : w5.getCharacteristic(Whoop5.CMD);
            w5Reasm.clear();
            if (w5 != null && w5Mode() > 0) {
                for (UUID u : Whoop5.NOTIFY) { BluetoothGattCharacteristic c = w5.getCharacteristic(u); if (c != null) subscribe(g, c); }
            } else if (cap) {
                for (BluetoothGattService sv : g.getServices()) {
                    if (standard(sv.getUuid())) continue;
                    for (BluetoothGattCharacteristic c : sv.getCharacteristics())
                        if ((c.getProperties() & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) subscribe(g, c);
                }
            }
            BluetoothGattService bs = g.getService(BATT_SVC);
            BluetoothGattCharacteristic bl = bs == null ? null : bs.getCharacteristic(BATT_LVL);
            if (bl != null) enqueue(() -> { if (!g.readCharacteristic(bl)) opDone(); });
            if (w5Cmd != null && w5Mode() == 2) startHistorySync();
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) { opDone(); }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (captureOn(HrService.this)) capture("CCCD " + d.getCharacteristic().getUuid() + " status=" + status);
            opDone();
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (captureOn(HrService.this)) capture("TXDONE " + c.getUuid() + " status=" + status);
            opDone();
        }

        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value, int status) {
            onBattery(c, value);
            opDone();
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (Build.VERSION.SDK_INT < 33) { onBattery(c, c.getValue()); opDone(); }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            changed(c, value);
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < 33) changed(c, c.getValue());
        }
    };

    // ---------- one-at-a-time GATT operation queue ----------
    private final ArrayDeque<Runnable> ops = new ArrayDeque<>();
    private boolean opBusy;
    private final Runnable opTimeout = this::opDone;

    private void enqueue(Runnable r) { synchronized (ops) { ops.add(r); } pump(); }

    private void clearOps() { synchronized (ops) { ops.clear(); opBusy = false; } main.removeCallbacks(opTimeout); }

    private void pump() {
        main.post(() -> {
            Runnable r;
            synchronized (ops) { if (opBusy) return; r = ops.poll(); if (r == null) return; opBusy = true; }
            main.removeCallbacks(opTimeout);
            main.postDelayed(opTimeout, 5000);
            try { if (gatt == null) opDone(); else r.run(); } catch (Exception e) { opDone(); }
        });
    }

    private void opDone() {
        main.removeCallbacks(opTimeout);
        synchronized (ops) { opBusy = false; }
        pump();
    }

    @SuppressWarnings("deprecation")
    private void subscribe(BluetoothGatt g, BluetoothGattCharacteristic c) {
        enqueue(() -> {
            g.setCharacteristicNotification(c, true);
            BluetoothGattDescriptor d = c.getDescriptor(CCCD);
            if (d == null) { opDone(); return; }
            boolean indicate = (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0;
            byte[] val = indicate ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            boolean ok;
            if (Build.VERSION.SDK_INT >= 33) ok = g.writeDescriptor(d, val) == android.bluetooth.BluetoothStatusCodes.SUCCESS;
            else { d.setValue(val); ok = g.writeDescriptor(d); }
            if (!ok) opDone();
        });
    }

    // ---------- WHOOP 5/MG private channel ----------
    /** 0 = off, 1 = listen only (safe while the official Whoop app is still in use), 2 = full (download + clear strap history). */
    static int w5Mode(Context c) { return prefs(c).getInt("w5mode", 1); }
    private int w5Mode() { return w5Mode(this); }

    private BluetoothGattCharacteristic w5Cmd;
    private final java.util.Map<UUID, Whoop5.Reassembler> w5Reasm = new java.util.HashMap<>();
    private final List<Whoop5.Bio> bioPending = new ArrayList<>();
    private int w5Seq = 1;
    private long lastHistoryAt, lastBioFlush;
    private boolean historyOpen;
    public static volatile String sensorStatus = "";

    @SuppressWarnings("deprecation")
    private void w5Send(int cmd, byte[] params) {
        if (w5Cmd == null) return;
        final byte[] f = Whoop5.command(w5Seq = (w5Seq + 1) & 0xff, cmd, params);
        if (captureOn(this)) capture("TX " + Whoop5.CMD + " " + Whoop5.hex(f));
        enqueue(() -> {
            BluetoothGattCharacteristic c = w5Cmd;
            if (c == null || gatt == null) { opDone(); return; }
            boolean ok;
            if (Build.VERSION.SDK_INT >= 33) ok = gatt.writeCharacteristic(c, f, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == android.bluetooth.BluetoothStatusCodes.SUCCESS;
            else { c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT); c.setValue(f); ok = gatt.writeCharacteristic(c); }
            if (!ok) opDone();
        });
    }

    private void startHistorySync() {
        if (w5Cmd == null || w5Mode() != 2) return;
        lastHistoryAt = System.currentTimeMillis();
        w5Send(Whoop5.C_HELLO, new byte[]{1});
        w5Send(Whoop5.C_RANGE, new byte[0]);
        w5Send(Whoop5.C_HIST_SEND, new byte[]{0});
    }

    private void onW5(BluetoothGattCharacteristic c, byte[] value) {
        Whoop5.Reassembler r = w5Reasm.get(c.getUuid());
        if (r == null) { r = new Whoop5.Reassembler(); w5Reasm.put(c.getUuid(), r); }
        r.add(value, this::onW5Frame);
    }

    private void onW5Frame(byte[] f) {
        int type = f[8] & 0xff;
        if (type == Whoop5.T_HIST && (f[9] & 0xff) == 18) {
            Whoop5.Bio b = Whoop5.parseR18(f);
            if (b != null) {
                synchronized (bioPending) { bioPending.add(b); }
                sensorStatus = "Sensor data received " + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date());
                long now = System.currentTimeMillis();
                if (!historyOpen && now - lastBioFlush > 10_000) { lastBioFlush = now; flushBio(null); }
            }
        } else if (type == Whoop5.T_META) {
            int kind = f[10] & 0xff;
            if (kind == Whoop5.META_START) historyOpen = true;
            else if (kind == Whoop5.META_END) {
                byte[] token = Whoop5.endToken(f);
                // Acknowledge only in full mode, and only after this chunk is saved: the ack lets the strap free that data.
                flushBio(w5Mode() == 2 && token != null ? token : null);
            } else if (kind == Whoop5.META_COMPLETE) { historyOpen = false; flushBio(null); }
        }
    }

    private void flushBio(byte[] ackToken) {
        final List<Whoop5.Bio> batch;
        synchronized (bioPending) { batch = new ArrayList<>(bioPending); bioPending.clear(); }
        io.execute(() -> {
            try {
                store.insertBio(batch);
                if (ackToken != null) {
                    byte[] p = new byte[9]; p[0] = 1; System.arraycopy(ackToken, 0, p, 1, 8);
                    main.post(() -> w5Send(Whoop5.C_HIST_RESULT, p));
                }
                if (!batch.isEmpty()) notifyListenerEvent();
            } catch (Exception e) {
                if (captureOn(this)) capture("ERR saving sensor data: " + e.getMessage());   // no ack: the strap keeps the data
            }
        });
    }

    private void changed(BluetoothGattCharacteristic c, byte[] value) {
        if (HR_MEAS.equals(c.getUuid())) onHr(value);
        else {
            if (captureOn(this)) capture("RX " + c.getUuid() + " " + hex(value));
            if (c.getService() != null && Whoop5.SVC.equals(c.getService().getUuid())) onW5(c, value);
        }
    }

    private void onBattery(BluetoothGattCharacteristic c, byte[] v) {
        if (BATT_LVL.equals(c.getUuid()) && v != null && v.length > 0) {
            battery = v[0] & 0xff;
            setStatus(name + " connected", "ok", true);
        }
    }

    private void onHr(byte[] value) {
        long t = System.currentTimeMillis();
        if (t <= lastSampleAt) t = lastSampleAt + 1; // keep timestamps unique
        Sample s = Sample.parse(value, t);
        if (s == null || s.hr < 25 || s.hr > 250) return;
        lastSampleAt = t;
        lastHr = s.hr;
        detector.add(s, this::onAlert);
        synchronized (pending) { pending.add(s); }
        if (t - lastFlush > 10_000) { lastFlush = t; flush(); }
        Listener l = listener;
        if (l != null) main.post(() -> l.onSample(s));
        if (t - lastNotif > 5_000) { lastNotif = t; updateLive(); }
        if (w5Cmd != null && w5Mode() == 2 && !historyOpen && t - lastHistoryAt > 15 * 60_000L) main.post(this::startHistorySync);
    }

    private void flush() {
        final List<Sample> batch;
        synchronized (pending) { if (pending.isEmpty()) return; batch = new ArrayList<>(pending); pending.clear(); }
        io.execute(() -> store.insertSamples(batch));
    }

    // ---------- alerts & logging ----------
    private void onAlert(String kind, String text) {
        long t = System.currentTimeMillis();
        io.execute(() -> store.insertEvent(t, "alert", text, kind, 0, lastHr));
        Intent open = new Intent(this, MainActivity.class).putExtra("tab", "symptoms").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 10, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent noPi = PendingIntent.getService(this, 11, new Intent(this, HrService.class).setAction(ACT_NOSYM),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH_ALERT)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("ew".equals(kind) ? "Heads-up" : "Heart rate alert")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setCategory(Notification.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, "Log a symptom", openPi).build())
                .addAction(new Notification.Action.Builder(null, "No symptoms", noPi).build())
                .build();
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIF_ALERT, n);
        Listener l = listener;
        if (l != null) main.post(() -> l.onAlert(kind, text));
    }

    private void logSymptom(String label) {
        if (label == null) return;
        long t = System.currentTimeMillis();
        int hr = t - lastSampleAt < 15_000 ? lastHr : 0;
        io.execute(() -> store.insertEvent(t, "symptom", label, null, 2, hr));
        lastLogged = "Logged " + label + " at " + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(t));
        updateLive();
        notifyListenerEvent();
    }

    private void notifyListenerEvent() {
        Listener l = listener;
        if (l != null) main.postDelayed(l::onEvent, 300);
    }

    // ---------- notifications ----------
    private void createChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel live = new NotificationChannel(CH_LIVE, "Live recording", NotificationManager.IMPORTANCE_LOW);
        live.setDescription("Shows your heart rate while Pulse Watch records, with quick symptom buttons");
        live.setShowBadge(false);
        NotificationChannel alert = new NotificationChannel(CH_ALERT, "Heart rate alerts", NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("Rapid rises or drops, sustained high/low heart rate, and early-warning heads-ups");
        alert.enableVibration(true);
        alert.setVibrationPattern(new long[]{0, 300, 150, 300});
        nm.createNotificationChannel(live);
        nm.createNotificationChannel(alert);
    }

    private PendingIntent logPi(String label, int req) {
        Intent i = new Intent(this, HrService.class).setAction(ACT_LOG).putExtra("label", label);
        return PendingIntent.getService(this, req, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildLive(String text) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent more = new Intent(this, MainActivity.class).putExtra("tab", "symptoms").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent morePi = PendingIntent.getActivity(this, 3, more, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CH_LIVE)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(text)
                .setContentText(lastLogged.isEmpty() ? "Tap a button to log how you feel" : lastLogged)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(null, "Dizzy", logPi("Dizzy / lightheaded", 1)).build())
                .addAction(new Notification.Action.Builder(null, "Palpitations", logPi("Palpitations", 2)).build())
                .addAction(new Notification.Action.Builder(null, "Other…", morePi).build());
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    private String liveTitle() {
        if (connected && System.currentTimeMillis() - lastSampleAt < 15_000)
            return "♥ " + lastHr + " bpm" + (battery >= 0 ? "  ·  strap " + battery + "%" : "");
        try { return new JSONObject(statusJson).optString("text", "Pulse Watch"); } catch (Exception e) { return "Pulse Watch"; }
    }

    private void goForeground(String text) {
        Notification n = buildLive(text);
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_LIVE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(NOTIF_LIVE, n);
    }

    private void updateLive() {
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIF_LIVE, buildLive(liveTitle()));
    }

    private void setStatus(String text, String state, boolean wantOn) {
        try {
            JSONObject o = new JSONObject();
            o.put("text", text + (battery >= 0 && "ok".equals(state) ? " · battery " + battery + "%" : ""));
            o.put("state", state); o.put("want", wantOn); o.put("name", name);
            statusJson = o.toString();
        } catch (Exception ignored) { }
        Listener l = listener;
        if (l != null) { String s = statusJson; main.post(() -> l.onStatus(s)); }
        if (wantOn) main.post(this::updateLive);
    }
}
