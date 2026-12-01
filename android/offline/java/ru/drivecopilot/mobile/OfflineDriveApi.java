package ru.drivecopilot.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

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
import java.net.URL;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class OfflineDriveApi extends DriveApi {
    private static final int ARCHIVE_LIMIT = 256 * 1024 * 1024;
    private static final String ASSISTANT_CREDENTIAL = "gigachat-authorization";
    private final Context context;
    private final OfflineSpeech speech;
    private final SharedPreferences mapSettings;
    private final SharedPreferences assistantSettings;
    private PyObject replay;

    OfflineDriveApi(Context context) {
        super("https://localhost");
        this.context = context;
        this.speech = new OfflineSpeech(context);
        this.mapSettings = context.getSharedPreferences("map-settings", Context.MODE_PRIVATE);
        this.assistantSettings = context.getSharedPreferences("assistant-settings", Context.MODE_PRIVATE);
    }

    @Override boolean isLocal() { return true; }
    @Override void prepareSpeech(boolean withVoice) { speech.prepareInBackground(withVoice); }
    @Override boolean hasMapKey() { return !mapSettings.getString("raster-key", "").isEmpty(); }
    @Override void setMapKey(String key) { mapSettings.edit().putString("raster-key", key).apply(); }
    @Override boolean hasAssistantKey() { return assistantSettings.contains(ASSISTANT_CREDENTIAL); }

    private SecretKey assistantSecret(boolean create) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ASSISTANT_CREDENTIAL)) return (SecretKey) store.getKey(ASSISTANT_CREDENTIAL, null);
        if (!create) throw new GeneralSecurityException("Missing Android keystore entry");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ASSISTANT_CREDENTIAL,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private String readAssistantKey() {
        String saved = assistantSettings.getString(ASSISTANT_CREDENTIAL, "");
        if (saved.isEmpty()) return "";
        try {
            String[] parts = saved.split(":", 2);
            if (parts.length != 2) throw new GeneralSecurityException("Incomplete credential");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, assistantSecret(false),
                    new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
            return new String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (IOException | GeneralSecurityException | IllegalArgumentException error) {
            assistantSettings.edit().remove(ASSISTANT_CREDENTIAL).apply();
            return "";
        }
    }

    @Override synchronized void setAssistantKey(String key) throws IOException {
        SharedPreferences.Editor settings = assistantSettings.edit();
        if (key.isEmpty()) settings.remove(ASSISTANT_CREDENTIAL);
        else {
            try {
                String decoded = new String(Base64.decode(key, Base64.NO_WRAP), StandardCharsets.UTF_8);
                if (!decoded.matches("[0-9A-Fa-f-]{36}:[0-9A-Fa-f-]{36}")) throw new IllegalArgumentException();
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, assistantSecret(true));
                String saved = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":" +
                        Base64.encodeToString(cipher.doFinal(key.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
                settings.putString(ASSISTANT_CREDENTIAL, saved);
            } catch (IllegalArgumentException error) {
                throw new IOException("Проверьте ключ авторизации GigaChat.");
            } catch (GeneralSecurityException error) {
                throw new IOException("Телефон не смог сохранить ключ GigaChat.", error);
            }
        }
        if (!settings.commit()) throw new IOException("Телефон не смог сохранить ключ GigaChat.");
        invoke("configure_assistant", key);
    }

    private synchronized PyObject invoke(String operation, Object... values) throws IOException {
        try {
            if (replay == null) {
                if (!Python.isStarted()) Python.start(new AndroidPlatform(context));
                replay = Python.getInstance().getModule("device_replay").callAttr("DeviceReplay",
                        context.getFilesDir().getAbsolutePath());
                replay.callAttr("configure_assistant", readAssistantKey());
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
        return object("command", text, orderId, realTs, online());
    }
    @Override JSONObject scene(String action, JSONObject payload) throws IOException {
        JSONObject result = object("scene", action, payload == null ? null : payload.toString(), online());
        if (result.has("error")) throw new IOException(result.optString("error"));
        return result;
    }
    private boolean online() {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities network = manager == null ? null : manager.getNetworkCapabilities(manager.getActiveNetwork());
        return network != null && network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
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
        if (hasAssistantKey()) return object("assistant_status");
        JSONObject status = new JSONObject();
        try {
            status.put("status", "ready").put("model", "Команды на устройстве · Vosk и Supertonic 3");
        } catch (JSONException impossible) { throw new AssertionError(impossible); }
        return status;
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
