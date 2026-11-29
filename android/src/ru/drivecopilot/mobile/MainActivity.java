package ru.drivecopilot.mobile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.webkit.*;
import android.widget.*;
import java.net.URI;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.util.Arrays;

public final class MainActivity extends Activity {
    private static final int AUDIO = 20, LOCATION = 21, PICK_ARCHIVE = 22, SAVE_LOG = 23;
    private ValueCallback<Uri[]> archiveCallback;
    private String logEndpoint;
    private FrameLayout frame;
    private WebView browser;
    private String server;
    private PermissionRequest pendingAudio;
    private GeolocationPermissions.Callback pendingLocation;
    private String locationOrigin;
    private final AndroidMicrophone microphone = new AndroidMicrophone(this);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.WHITE);
        frame.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        setContentView(frame);
        server = getPreferences(MODE_PRIVATE).getString("server", getString(R.string.default_server));
        if (server.isEmpty()) showSettings(""); else openSite();
    }

    // Store only a canonical HTTPS origin. A port is allowed for self-hosted deployments.
    static String origin(String url) {
        try {
            URI uri = new URI(url.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getPort() > 65535 || uri.getPort() == 0) return "";
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            return "https://" + host + (uri.getPort() < 0 || uri.getPort() == 443 ? "" : ":" + uri.getPort());
        } catch (Exception e) { return ""; }
    }

    private int dp(int size) { return Math.round(size * getResources().getDisplayMetrics().density); }
    private void closeBrowser() {
        microphone.disconnect();
        if (pendingAudio != null) { pendingAudio.deny(); pendingAudio = null; }
        cancelLocation();
        if (archiveCallback != null) { archiveCallback.onReceiveValue(null); archiveCallback = null; }
        frame.removeAllViews();
        if (browser != null) { browser.stopLoading(); browser.destroy(); browser = null; }
    }

    private void showSettings(String message) {
        closeBrowser();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(24), dp(16), dp(24), dp(16));
        frame.addView(panel);
        TextView title = new TextView(this);
        title.setText("Подключение к смене");
        title.setTextSize(26);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        panel.addView(title);
        TextView description = new TextView(this);
        description.setText(message.isEmpty() ? "Введите HTTPS-адрес сервера Drive Copilot." : message);
        description.setPadding(0, dp(10), 0, dp(15));
        panel.addView(description);
        EditText address = new EditText(this);
        address.setSingleLine(true);
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        address.setHint("https://");
        address.setText(server);
        panel.addView(address);
        Button connect = new Button(this);
        connect.setText("Подключиться");
        connect.setAllCaps(false);
        panel.addView(connect);
        connect.setOnClickListener(v -> {
            String input = address.getText().toString().trim();
            String value = origin(input);
            if (value.isEmpty()) { address.setError("Нужен действительный HTTPS-адрес"); return; }
            server = value;
            getPreferences(MODE_PRIVATE).edit().putString("server", server).apply();
            ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(address.getWindowToken(), 0);
            openSite();
        });
    }

    private void openSite() {
        closeBrowser();
        browser = new WebView(this);
        frame.addView(browser);
        WebSettings prefs = browser.getSettings();
        prefs.setJavaScriptEnabled(true);
        prefs.setDomStorageEnabled(true);
        prefs.setMediaPlaybackRequiresUserGesture(false);
        prefs.setGeolocationEnabled(true);
        prefs.setAllowFileAccess(false);
        prefs.setAllowContentAccess(false);
        prefs.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        browser.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (browser == view) microphone.disconnect();
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (browser == view && url.equals(view.getUrl()) && server.equals(origin(url))) microphone.connect(view, server);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) return false;
                Uri url = request.getUrl();
                if (server.equals(origin(url.toString()))) return false;
                if (request.hasGesture() && "https".equals(url.getScheme())) {
                    Intent intent = new Intent(Intent.ACTION_VIEW, url);
                    try { startActivity(intent); } catch (android.content.ActivityNotFoundException ignored) { }
                }
                return true;
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError error) {
                if (req.isForMainFrame()) showConnectionError(view, "Сервер недоступен. Проверьте подключение и адрес.");
            }
            @Override public void onReceivedHttpError(WebView view, WebResourceRequest req, WebResourceResponse response) {
                if (req.isForMainFrame() && response.getStatusCode() >= 500)
                    showConnectionError(view, "Сервер временно недоступен (HTTP " + response.getStatusCode() + "). Попробуйте подключиться снова.");
            }
        });
        browser.setDownloadListener((url, userAgent, disposition, type, length) -> {
            if (!url.equals(server + "/api/log.csv")) return;
            logEndpoint = url;
            Intent choose = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/csv").putExtra(Intent.EXTRA_TITLE, "log.csv");
            startActivityForResult(choose, SAVE_LOG);
        });
        browser.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (archiveCallback != null) archiveCallback.onReceiveValue(null);
                archiveCallback = callback;
                Intent choose = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed"});
                startActivityForResult(choose, PICK_ARCHIVE);
                return true;
            }
            @Override public void onPermissionRequest(PermissionRequest req) {
                if (!server.equals(origin(req.getOrigin().toString())) || pendingAudio != null
                        || !Arrays.asList(req.getResources()).contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                    req.deny(); return;
                }
                if (allowed(Manifest.permission.RECORD_AUDIO)) req.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                else { pendingAudio = req; requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO); }
            }
            @Override public void onPermissionRequestCanceled(PermissionRequest req) {
                if (pendingAudio == req) pendingAudio = null;
            }
            @Override public void onGeolocationPermissionsShowPrompt(String url, GeolocationPermissions.Callback callback) {
                if (!server.equals(origin(url))) { callback.invoke(url, false, false); return; }
                if (allowed(Manifest.permission.ACCESS_COARSE_LOCATION)) callback.invoke(url, true, false);
                else {
                    cancelLocation();
                    pendingLocation = callback;
                    locationOrigin = url;
                    requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION}, LOCATION);
                }
            }
            @Override public void onGeolocationPermissionsHidePrompt() { cancelLocation(); }
        });
        browser.loadUrl(server + "/app");
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        Uri uri = result == RESULT_OK && data != null ? data.getData() : null;
        if (code == PICK_ARCHIVE && archiveCallback != null) {
            archiveCallback.onReceiveValue(uri == null ? null : new Uri[]{uri});
            archiveCallback = null;
        }
        if (code == SAVE_LOG && uri != null && (server + "/api/log.csv").equals(logEndpoint)) {
            String url = logEndpoint;
            logEndpoint = null;
            String cookie = CookieManager.getInstance().getCookie(url);
            new Thread(() -> exportLog(url, cookie, uri)).start();
        }
    }

    private void exportLog(String url, String cookie, Uri destination) {
        HttpsURLConnection conn = null;
        String message;
        try {
            conn = (HttpsURLConnection)new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            if (cookie != null) conn.setRequestProperty("Cookie", cookie);
            if (conn.getResponseCode() != 200 || conn.getContentType() == null || !conn.getContentType().contains("csv"))
                throw new IOException("Missing CSV");
            try (InputStream in = conn.getInputStream(); OutputStream out = getContentResolver().openOutputStream(destination, "w")) {
                if (out == null) throw new IOException("Missing destination");
                byte[] buf = new byte[8192];
                int read;
                while ((read = in.read(buf)) >= 0) out.write(buf, 0, read);
            }
            message = "Журнал сохранён";
        } catch (IOException ex) { message = "Не удалось сохранить журнал"; }
        finally { if (conn != null) conn.disconnect(); }
        final String result = message;
        runOnUiThread(() -> Toast.makeText(this, result, Toast.LENGTH_LONG).show());
    }

    private void showConnectionError(WebView view, String message) {
        view.post(() -> { if (browser == view) showSettings(message); });
    }

    private boolean allowed(String permission) { return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED; }
    private void cancelLocation() {
        if (pendingLocation != null) { pendingLocation.invoke(locationOrigin, false, false); pendingLocation = null; }
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code == AndroidMicrophone.PERMISSION_REQUEST) microphone.onPermissionResult();
        if (code == AUDIO && pendingAudio != null) {
            if (allowed(Manifest.permission.RECORD_AUDIO)) pendingAudio.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            else pendingAudio.deny();
            pendingAudio = null;
        }
        if (code == LOCATION && pendingLocation != null) {
            pendingLocation.invoke(locationOrigin, allowed(Manifest.permission.ACCESS_COARSE_LOCATION), false);
            pendingLocation = null;
        }
    }

    @Override public void onBackPressed() {
        if (browser == null) { super.onBackPressed(); return; }
        if (browser.canGoBack()) { browser.goBack(); return; }
        new AlertDialog.Builder(this).setTitle("Drive Copilot")
                .setItems(new String[]{"Вернуться к смене", "Изменить сервер", "Закрыть приложение"}, (dialog, selection) -> {
                    if (selection == 1) showSettings("");
                    if (selection == 2) finish();
                }).show();
    }
    @Override protected void onPause() { microphone.pause(); if (browser != null) browser.onPause(); super.onPause(); }
    @Override protected void onResume() { super.onResume(); if (browser != null) browser.onResume(); microphone.resume(); }
    @Override protected void onDestroy() { closeBrowser(); super.onDestroy(); }
}


