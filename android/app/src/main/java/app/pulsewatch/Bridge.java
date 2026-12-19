package app.pulsewatch;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelUuid;
import android.os.PowerManager;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Methods the web screens call as window.PulseNative.* */
@SuppressLint("MissingPermission")
public final class Bridge {
    private final MainActivity a;
    private BluetoothLeScanner scanner;
    private ScanCallback scb;
    private final Map<String, String> found = new LinkedHashMap<>();

    Bridge(MainActivity a) { this.a = a; }

    @JavascriptInterface public String version() { return BuildConfig.VERSION_NAME; }

    @JavascriptInterface public String state() { return HrService.statusJson; }

    @JavascriptInterface public void startScan() { a.runOnUiThread(this::scanNow); }

    void scanNow() {
        if (!a.hasBtPermission()) { a.pendingScan = true; a.requestPerms(); return; }
        BluetoothManager bm = (BluetoothManager) a.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        if (ad == null || !ad.isEnabled()) {
            a.js("__pwDevices([], 'Bluetooth is off. Turn it on and try again.')");
            try { a.startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); } catch (Exception ignored) { }
            return;
        }
        stopScan();
        found.clear();
        scanner = ad.getBluetoothLeScanner();
        if (scanner == null) { a.js("__pwDevices([], 'Bluetooth is not ready. Try again in a moment.')"); return; }
        scb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) { consider(r); }
            @Override public void onBatchScanResults(List<ScanResult> rs) { for (ScanResult r : rs) consider(r); }
            @Override public void onScanFailed(int code) { a.js("__pwDevices([], 'Bluetooth scan failed (code " + code + ").')"); }
        };
        scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scb);
        a.handler.postDelayed(this::finishScan, 8000);
    }

    private void consider(ScanResult r) {
        ScanRecord rec = r.getScanRecord();
        String n = rec != null ? rec.getDeviceName() : null;
        if (n == null) { try { n = r.getDevice().getName(); } catch (Exception ignored) { } }
        boolean hrs = false;
        if (rec != null && rec.getServiceUuids() != null)
            for (ParcelUuid u : rec.getServiceUuids()) if (HrService.HR_SVC.equals(u.getUuid())) hrs = true;
        boolean whoop = n != null && n.toUpperCase().startsWith("WHOOP");
        if (whoop || hrs) synchronized (found) { found.put(r.getDevice().getAddress(), n == null ? "Heart-rate device" : n); }
    }

    private void stopScan() {
        if (scanner != null && scb != null) { try { scanner.stopScan(scb); } catch (Exception ignored) { } }
        scb = null;
    }

    private void finishScan() {
        stopScan();
        JSONArray arr = new JSONArray();
        synchronized (found) {
            for (Map.Entry<String, String> e : found.entrySet()) {
                try { arr.put(new JSONObject().put("address", e.getKey()).put("name", e.getValue())); } catch (Exception ignored) { }
            }
        }
        a.js("__pwDevices(" + arr + ")");
    }

    @JavascriptInterface public void connectTo(String address, String name) {
        HrService.prefs(a).edit().putString("address", address).putString("name", name).putBoolean("want", true).apply();
        a.runOnUiThread(a::startRecording);
    }

    @JavascriptInterface public void disconnect() {
        a.runOnUiThread(() -> a.startService(new Intent(a, HrService.class).setAction(HrService.ACT_STOP)));
    }

    @JavascriptInterface public String samples(double since, int limit) {
        return Store.get(a).samplesSince((long) since, Math.max(1, Math.min(limit, 50000)));
    }

    @JavascriptInterface public String bio(double since, int limit) {
        return Store.get(a).bioSince((long) since, Math.max(1, Math.min(limit, 50000)));
    }

    @JavascriptInterface public int sensorMode() { return HrService.w5Mode(a); }

    @JavascriptInterface public void setSensorMode(int m) {
        HrService.prefs(a).edit().putInt("w5mode", Math.max(0, Math.min(2, m))).apply();
    }

    @JavascriptInterface public String sensorStatus() { return HrService.sensorStatus; }

    @JavascriptInterface public String events(double sinceId) { return Store.get(a).eventsSince((long) sinceId); }

    @JavascriptInterface public void setSettings(String json) {
        HrService.prefs(a).edit().putString("settings", json).apply();
        try { HrService.detector.setSettings(new JSONObject(json)); } catch (Exception ignored) { }
    }

    @JavascriptInterface public void setModel(String json) {
        HrService.prefs(a).edit().putString("model", json).apply();
        try { HrService.detector.setModel(new JSONObject(json)); } catch (Exception ignored) { }
    }

    @JavascriptInterface public void setPaused(boolean p) { HrService.detector.paused = p; }

    @JavascriptInterface public String saveFile(String name, String mime, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                v.put(MediaStore.Downloads.MIME_TYPE, mime);
                Uri uri = a.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new Exception("couldn't create the file");
                try (OutputStream os = a.getContentResolver().openOutputStream(uri)) { os.write(bytes); }
                return "Saved to Downloads: " + name;
            } else {
                File dir = a.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                File f = new File(dir, name);
                try (FileOutputStream os = new FileOutputStream(f)) { os.write(bytes); }
                return "Saved to " + f.getAbsolutePath();
            }
        } catch (Exception e) { return "Couldn't save: " + e.getMessage(); }
    }

    @JavascriptInterface public void print() {
        a.runOnUiThread(() -> {
            PrintManager pm = (PrintManager) a.getSystemService(Context.PRINT_SERVICE);
            pm.print("Pulse Watch report", a.web.createPrintDocumentAdapter("Pulse Watch report"), null);
        });
    }

    @JavascriptInterface public boolean batteryOk() {
        PowerManager pm = (PowerManager) a.getSystemService(Context.POWER_SERVICE);
        return pm.isIgnoringBatteryOptimizations(a.getPackageName());
    }

    @SuppressLint("BatteryLife")
    @JavascriptInterface public void batterySettings() {
        a.runOnUiThread(() -> {
            try { a.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + a.getPackageName()))); }
            catch (Exception e) { a.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
        });
    }

    @JavascriptInterface public void openUrl(String url) {
        if (url != null && url.startsWith("https://"))
            a.runOnUiThread(() -> a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))));
    }

    @JavascriptInterface public void setCapture(boolean on) { HrService.prefs(a).edit().putBoolean("capture", on).apply(); }

    @JavascriptInterface public boolean captureOn() { return HrService.prefs(a).getBoolean("capture", false); }

    @JavascriptInterface public double captureSize() { return HrService.captureFile(a).length(); }

    @JavascriptInterface public String exportCapture() {
        File f = HrService.captureFile(a);
        if (!f.exists()) return "Nothing captured yet.";
        try {
            byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
            return saveFile("pulsewatch-sensor-capture-" + System.currentTimeMillis() + ".txt", "text/plain", new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) { return "Couldn't export: " + e.getMessage(); }
    }

    @JavascriptInterface public void clearCapture() { HrService.captureFile(a).delete(); }

    static String[] permissions() {
        if (Build.VERSION.SDK_INT >= 33) return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS};
        if (Build.VERSION.SDK_INT >= 31) return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }
}
