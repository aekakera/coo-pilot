package ru.drivecopilot.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class OfflineDriveApi extends DriveApi {
    private static final int ARCHIVE_LIMIT = 256 * 1024 * 1024;
    private static final URI ASSISTANT_ORIGIN = URI.create("https://drive-copilot.onrender.com");
    private final Context context;
    private final OfflineSpeech speech;
    private final SharedPreferences mapSettings;
    private PyObject replay;

    OfflineDriveApi(Context context) {
        super("https://localhost");
        this.context = context;
        this.speech = new OfflineSpeech(context);
        this.mapSettings = context.getSharedPreferences("map-settings", Context.MODE_PRIVATE);
    }

    @Override boolean isLocal() { return true; }
    @Override void prepareSpeech(boolean withVoice) { speech.prepareInBackground(withVoice); }
    @Override boolean hasMapKey() { return !mapSettings.getString("raster-key", "").isEmpty(); }
    @Override void setMapKey(String key) { mapSettings.edit().putString("raster-key", key).apply(); }
    private synchronized PyObject invoke(String operation, Object... values) throws IOException {
        try {
            if (replay == null) {
                if (!Python.isStarted()) Python.start(new AndroidPlatform(context));
                replay = Python.getInstance().getModule("device_replay").callAttr("DeviceReplay",
                        context.getFilesDir().getAbsolutePath());
            }
            return replay.callAttr(operation, values);
        } catch (RuntimeException | LinkageError error) {
            android.util.Log.w("DriveCopilot", "Local simulator failed: " + operation, error);
            throw new IOException(replay == null ? "Не удалось открыть смену на устройстве." :
                    "Не удалось выполнить действие в симуляторе.");
        }
    }

    private JSONObject object(String operation, Object... values) throws IOException {
        try {
            JSONObject value = new JSONObject(invoke(operation, values).toString());
            JSONObject diagnostics = value.optJSONObject("diagnostics");
            if (diagnostics != null && hasMapKey()) diagnostics.put("map_provider", "2gis");
            return value;
        } catch (JSONException error) {
            throw new IOException("Симулятор вернул некорректный результат.");
        }
    }

    @Override JSONObject state() throws IOException { return object("state"); }
    @Override JSONObject command(String text, String orderId, String realTs) throws IOException {
        boolean available = online();
        return object("command", text, orderId, realTs, available, available ? assistantProxy() : "");
    }
    @Override JSONObject scene(String action, JSONObject payload) throws IOException {
        boolean available = online();
        String proxy = available && "command".equals(action) ? assistantProxy() : "";
        JSONObject result = object("scene", action, payload == null ? null : payload.toString(), available, proxy);
        if (result.has("error")) throw new IOException(result.optString("error"));
        return result;
    }
    private boolean online() {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities network = manager == null ? null : manager.getNetworkCapabilities(manager.getActiveNetwork());
        return network != null && network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private String assistantProxy() {
        ProxySelector selector = ProxySelector.getDefault();
        if (selector == null) return "";
        for (Proxy proxy : selector.select(ASSISTANT_ORIGIN)) {
            if (proxy.type() == Proxy.Type.DIRECT) return "";
            if (proxy.type() != Proxy.Type.HTTP || !(proxy.address() instanceof InetSocketAddress)) continue;
            InetSocketAddress address = (InetSocketAddress) proxy.address();
            try {
                return new URI("http", null, address.getHostString(), address.getPort(), null, null, null).toASCIIString();
            } catch (URISyntaxException ignored) {
                // Skip an invalid proxy address.
            }
        }
        return "";
    }
    @Override JSONObject playback(String action, double speed) throws IOException { return object("playback", action, speed); }
    @Override JSONObject profile(JSONObject patch) throws IOException { return object("profile", patch.toString()); }
    @Override JSONObject analytics(String period) throws IOException { return object("analytics", period); }
    @Override JSONObject expenses(String period, JSONObject entry) throws IOException {
        return object("expenses", period, entry.toString());
    }
    @Override JSONArray shifts() throws IOException {
        try { return new JSONArray(invoke("shifts").toString()); }
        catch (JSONException error) { throw new IOException("Не удалось открыть список смен."); }
    }
    @Override JSONObject shift(String dataset, String shiftId) throws IOException { return object("shift", dataset, shiftId); }

    @Override JSONObject model() throws IOException {
        if (!online()) return fields("status", "offline", "error", "Для ответа GigaChat нужен интернет.");
        return object("assistant_status", assistantProxy());
    }

    @Override byte[] exportLog() throws IOException { return invoke("log").toString().getBytes(StandardCharsets.UTF_8); }

    @Override byte[] mapTile(String tile) throws IOException {
        String key = mapSettings.getString("raster-key", "");
        if (key.isEmpty() || !tile.matches("\\d{1,2}/\\d{1,7}/\\d{1,7}")) throw new IOException("Карта 2ГИС недоступна.");
        URL url = new URL("https://tile0.maps.2gis.com/v2/tiles/online_hd/" + tile + ".png?key=" + key);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(6000);
        connection.setRequestProperty("User-Agent", "DriveCopilot-Android/4.5");
        try {
            if (connection.getResponseCode() != 200) throw new IOException("Не удалось загрузить карту 2ГИС.");
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] block = new byte[8192];
                for (int n; (n = input.read(block)) != -1;) {
                    if (n > 512 * 1024 - output.size()) throw new IOException("Слишком большой тайл карты.");
                    output.write(block, 0, n);
                }
                return output.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    @Override JSONObject importArchive(InputStream source, String name) throws IOException {
        File temporary = File.createTempFile("case-", ".zip", context.getCacheDir());
        try {
            try (OutputStream out = Files.newOutputStream(temporary.toPath())) {
                byte[] chunk = new byte[64 * 1024];
                int total = 0;
                for (int n; (n = source.read(chunk)) != -1;) {
                    if (n > ARCHIVE_LIMIT - total) throw new IOException("Архив превышает 256 МБ.");
                    out.write(chunk, 0, n);
                    total += n;
                }
            }
            String title = name == null ? "Данные смены" : name.replaceFirst("(?i)\\.zip$", "");
            return object("import_archive", temporary.getAbsolutePath(), title);
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    @Override String transcribe(byte[] wav, String provider) throws IOException { return speech.transcribe(wav); }
    @Override String commandAfterWake(byte[] wav) throws IOException { return speech.commandAfterWake(wav); }
    @Override byte[] synthesize(String text) throws IOException { return speech.synthesize(text, 0); }
    @Override byte[] synthesize(String text, int speaker) throws IOException { return speech.synthesize(text, speaker); }
    @Override boolean validateSpeech(String id) throws IOException { return invoke("validate_speech", id).toBoolean(); }
    @Override void markSpeechStarted(String id, String at) throws IOException { invoke("mark_speech_started", id, at); }
}
