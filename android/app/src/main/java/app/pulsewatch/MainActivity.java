package app.pulsewatch;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.InputStream;

/** Hosts the Pulse Watch screens (the same web app as the site) and wires them to the background recorder. */
public class MainActivity extends Activity {
    static final String ORIGIN = "https://appassets.androidplatform.net";
    static final int REQ_PERM = 1, REQ_FILE = 2;

    WebView web;
    final Handler handler = new Handler(Looper.getMainLooper());
    boolean pendingScan;
    private ValueCallback<Uri[]> fileCb;
    private String pendingTab;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.setBackgroundColor(0xFF0F1720);

        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (!"appassets.androidplatform.net".equals(u.getHost())) return null;
                String path = u.getPath() == null ? "/" : u.getPath();
                if (path.equals("/") || path.endsWith("/")) path += "index.html";
                try {
                    InputStream in = getAssets().open("www" + path);
                    return new WebResourceResponse(mime(path), "utf-8", in);
                } catch (Exception e) {
                    return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, null);
                }
            }

            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }

            @Override public void onPageFinished(WebView v, String url) {
                if (pendingTab != null) { openTab(pendingTab); pendingTab = null; }
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                try { startActivityForResult(p.createIntent(), REQ_FILE); }
                catch (Exception e) { fileCb = null; return false; }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(this), "PulseNative");

        HrService.loadConfig(this);
        HrService.listener = new HrService.Listener() {
            @Override public void onSample(Sample x) { js("window.__pwSample&&__pwSample(" + x.t + "," + x.hr + ",[" + x.rrString().replace(' ', ',') + "])"); }
            @Override public void onStatus(String json) { js("window.__pwStatus&&__pwStatus(" + json + ")"); }
            @Override public void onAlert(String kind, String text) { js("window.__pwAlert&&__pwAlert(" + JSONObject.quote(kind) + "," + JSONObject.quote(text) + ")"); }
            @Override public void onEvent() { js("window.__pwSync&&__pwSync()"); }
        };

        pendingTab = getIntent().getStringExtra("tab");
        web.loadUrl(ORIGIN + "/index.html");
        requestPerms();
        // Resume recording after an app update or phone restart if it was on before.
        if (HrService.prefs(this).getBoolean("want", false) && HrService.instance == null && hasBtPermission()) startRecording();
    }

    void startRecording() {
        startForegroundService(new Intent(this, HrService.class).setAction(HrService.ACT_START));
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        String tab = i.getStringExtra("tab");
        if (tab != null) openTab(tab);
    }

    private void openTab(String tab) { js("window.__pwOpen&&__pwOpen(" + JSONObject.quote(tab) + ")"); }

    @Override protected void onResume() {
        super.onResume();
        web.onResume();
        js("window.__pwSync&&__pwSync()");
    }

    @Override protected void onPause() { web.onPause(); super.onPause(); }

    @Override protected void onDestroy() {
        HrService.listener = null;
        web.destroy();
        super.onDestroy();
    }

    @Override public void onBackPressed() { moveTaskToBack(true); }

    void js(String code) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); }); }

    boolean hasBtPermission() {
        for (String p : Bridge.permissions()) {
            if (p.equals(android.Manifest.permission.POST_NOTIFICATIONS)) continue;
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    void requestPerms() {
        boolean need = false;
        for (String p : Bridge.permissions()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need = true;
        if (need) requestPermissions(Bridge.permissions(), REQ_PERM);
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code != REQ_PERM) return;
        if (hasBtPermission()) {
            if (pendingScan) { pendingScan = false; new Bridge(this).scanNow(); }
            else if (HrService.prefs(this).getBoolean("want", false) && HrService.instance == null) startRecording();
        } else if (pendingScan) {
            pendingScan = false;
            js("__pwDevices([], 'Pulse Watch needs the Nearby devices permission to find your strap. Allow it in Android Settings → Apps → Pulse Watch → Permissions.')");
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE && fileCb != null) {
            fileCb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            fileCb = null;
        }
    }

    private static String mime(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".js")) return "application/javascript";
        if (path.endsWith(".json")) return "application/json";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".css")) return "text/css";
        if (path.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }
}
