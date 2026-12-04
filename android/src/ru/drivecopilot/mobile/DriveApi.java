package ru.drivecopilot.mobile;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Blocking client for the Drive Copilot API. Call from a worker thread. */
class DriveApi implements NativeMapNetwork.Tiles {
    interface DeviceProvider {
        DriveApi openDevice();
    }
    private static final int JSON_LIMIT = 20_000_000;
    private static final int AUDIO_LIMIT = 2_000_000;
    private static final int LOG_LIMIT = 32_000_000;
    private static final int TRANSCRIBE_LIMIT = 4_000_000;
    private static final int ARCHIVE_LIMIT = 256_000_000;
    private static final int READ_TIMEOUT = 20_000;
    private static final int BOOTSTRAP_TIMEOUT = 60_000;
    private static final int IMPORT_TIMEOUT = 180_000;
    private static final Pattern SESSION_COOKIE =
            Pattern.compile("^(drive_access|drive_session)=([a-zA-Z0-9_-]{16,128})(?:;|$)");
    private static final Pattern SPEECH_ID = Pattern.compile("(?:scene-)?[a-f0-9]{32}");
    private static final String JSON = "application/json";
    private static final String WAV = "audio/wav";

    private final String base;
    private final SharedPreferences preferences;
    private final String sessionKey;
    private final Object sessionLock = new Object();
    private volatile Session session;

    DriveApi(String baseHttps) {
        this(baseHttps, null);
    }

    DriveApi(String baseHttps, SharedPreferences preferences) {
        try {
            URI url = new URI(baseHttps == null ? "" : baseHttps.trim());
            if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                    || url.getRawUserInfo() != null || url.getPort() == 0 || url.getPort() > 65535) {
                throw new IllegalArgumentException("Укажите HTTPS-адрес сервера.");
            }
            int port = url.getPort() == 443 ? -1 : url.getPort();
            base = new URI("https", null, url.getHost().toLowerCase(Locale.ROOT), port, null, null, null).toASCIIString();
        } catch (URISyntaxException error) {
            throw new IllegalArgumentException("Укажите HTTPS-адрес сервера.", error);
        }
        this.preferences = preferences;
        sessionKey = "drive_api_session:" + base;
    }

    String baseUrl() {
        return base;
    }

    boolean isLocal() { return false; }
    void prepareSpeech(boolean withVoice) { }
    String commandAfterWake(byte[] wav, String name) throws IOException { return null; }
    byte[] synthesize(String text, int speaker) throws IOException { return synthesize(text); }
    String routingKey() { return preferences == null ? "" : preferences.getString("raster-key", ""); }
    boolean hasMapKey() { return !routingKey().isEmpty(); }
    void setMapKey(String key) { preferences.edit().putString("raster-key", key).apply(); }

    JSONObject state() throws IOException {
        synchronized (sessionLock) {
            if (session == null) return bootstrap();
        }
        return jsonRequest("state", null);
    }

    JSONObject command(String text, String orderId, String realTs) throws IOException {
        return jsonRequest("command", fields("text", text, "order_id", orderId, "real_ts", realTs));
    }

    JSONObject scene(String action, JSONObject payload) throws IOException {
        switch (action) {
            case "state": return jsonRequest("scene", null);
            case "start": return jsonRequest("scene/start", new JSONObject());
            case "voice":
            case "accept":
            case "command": return jsonRequest("scene/" + action, payload);
            default: throw new IOException("Неизвестное действие тренировки.");
        }
    }

    JSONObject playback(String action, double speed) throws IOException {
        return jsonRequest("playback", fields("action", action, "speed", speed));
    }

    JSONObject profile(JSONObject patch) throws IOException {
        return jsonRequest("profile", patch);
    }

    JSONObject analytics(String period) throws IOException {
        return jsonRequest("analytics?period=" + period, null);
    }

    JSONObject expenses(String period, JSONObject entry) throws IOException {
        return jsonRequest("analytics/expenses?period=" + period, entry);
    }

    JSONArray shifts() throws IOException {
        JSONArray items = jsonRequest("shifts", null).optJSONArray("shifts");
        if (items == null) throw new IOException("Сервер не вернул список смен.");
        return items;
    }

    JSONObject shift(String dataset, String shiftId) throws IOException {
        return jsonRequest("shift", fields("dataset", dataset, "shift_id", shiftId));
    }

    JSONObject model() throws IOException {
        return jsonRequest("model", null);
    }

    @Override public String tileCacheScope() {
        String directKey = routingKey();
        return directKey.isEmpty() ? "2gis-proxy@" + base : "2gis-device@" + base + "/" + directKey.hashCode();
    }

    @Override public byte[] mapTile(String key) throws IOException {
        if (hasMapKey()) return NativeMapNetwork.twoGisTile(key, routingKey());
        return request("map/tiles/" + key + ".png?hd=1", null, "image/png", 512 * 1024, 10_000).body;
    }

    byte[] exportLog() throws IOException {
        return request("log.csv", null, "text/csv", LOG_LIMIT, READ_TIMEOUT).body;
    }

    JSONObject competition(String action, JSONObject body) throws IOException {
        throw new IOException("Режим полуфинала доступен в автономной сборке.");
    }

    JSONObject importCompetition(InputStream source) throws IOException {
        throw new IOException("Режим полуфинала доступен в автономной сборке.");
    }

    byte[] competitionLog(String id) throws IOException {
        throw new IOException("Журнал полуфинала недоступен.");
    }

    JSONObject importArchive(InputStream source, String name) throws IOException {
        String filename = name == null ? "shift.zip" : name.replaceAll("[^\\p{L}\\p{N}._ -]", "_").trim();
        if (filename.length() > 96) filename = filename.substring(0, 96);
        if (!filename.toLowerCase(Locale.ROOT).endsWith(".zip")) filename += ".zip";
        Body archive = multipart(filename, "application/zip", null, null, source);
        return parseJson(request("import", archive, JSON, JSON_LIMIT, IMPORT_TIMEOUT).body);
    }

    String transcribe(byte[] wav) throws IOException {
        return transcribe(wav, "auto");
    }

    String transcribe(byte[] wav, String provider) throws IOException {
        if (wav.length > TRANSCRIBE_LIMIT) throw new IOException("Запись слишком длинная.");
        String engine;
        switch (provider == null ? "auto" : provider) {
            case "zipformer":
            case "vosk":
            case "groq":
                engine = provider;
                break;
            default:
                engine = "auto";
        }
        Body audio = multipart("voice.wav", WAV, engine, wav, null);
        return parseJson(request("transcribe", audio, JSON, JSON_LIMIT, READ_TIMEOUT).body).optString("text", "");
    }

    byte[] synthesize(String text) throws IOException {
        return request("tts", jsonBody(fields("text", text, "lang", "ru")), WAV, AUDIO_LIMIT, READ_TIMEOUT).body;
    }

    boolean validateSpeech(String id) throws IOException {
        return jsonRequest(speechPath(id, "check"), new JSONObject()).optBoolean("valid");
    }

    void markSpeechStarted(String id, String at) throws IOException {
        jsonRequest(speechPath(id, "start"), fields("real_ts", at));
    }

    private JSONObject jsonRequest(String path, JSONObject payload) throws IOException {
        return parseJson(request(path, payload == null ? null : jsonBody(payload), JSON, JSON_LIMIT, READ_TIMEOUT).body);
    }

    private Response request(String path, Body body, String mediaType, int limit, int timeout) throws IOException {
        Session opened;
        synchronized (sessionLock) {
            if (session == null) bootstrap();
            opened = session;
        }
        try {
            return exchangeInSession(path, body, mediaType, limit, timeout, opened);
        } catch (HttpError error) {
            if (error.status != 401) throw error;
            synchronized (sessionLock) {
                if (session == opened) saveSession(null);
                // A stream from the Android document picker cannot be replayed after upload.
                if (body != null && body.stream != null) throw error;
                if (session == null) {
                    JSONObject newState = bootstrap();
                    if ("state".equals(path)) return new Response(utf8(newState.toString()), session.cookieHeader);
                }
                opened = session;
            }
            return exchangeInSession(path, body, mediaType, limit, timeout, opened);
        }
    }

    private Response exchangeInSession(String path, Body body, String mediaType, int limit, int timeout, Session opened)
            throws IOException {
        Response response = exchange(path, body, mediaType, limit, timeout, opened.cookieHeader);
        if (!response.cookieHeader.isEmpty() && !opened.cookieHeader.equals(response.cookieHeader)) {
            synchronized (sessionLock) {
                if (session == opened) saveSession(new Session(response.cookieHeader));
            }
        }
        return response;
    }

    // The public preview issues its anonymous access cookie only on GET /api/state.
    // Keep first-use and replacement handshakes serialized so voice and UI share a replay.
    private JSONObject bootstrap() throws IOException {
        String stored = preferences == null ? "" : preferences.getString(sessionKey, "");
        if (!safeCookieHeader(stored)) stored = "";
        Response start;
        try {
            start = exchange("state", null, JSON, JSON_LIMIT, BOOTSTRAP_TIMEOUT, stored);
        } catch (HttpError error) {
            if (error.status != 401 || stored.isEmpty()) throw error;
            saveSession(null);
            stored = "";
            start = exchange("state", null, JSON, JSON_LIMIT, BOOTSTRAP_TIMEOUT, stored);
        }
        JSONObject initialState = parseJson(start.body);
        String established = start.cookieHeader.isEmpty() ? stored : start.cookieHeader;
        if (established.isEmpty()) throw new IOException("Сервер не открыл учебную смену.");
        saveSession(new Session(established));
        return initialState;
    }

    private void saveSession(Session next) {
        session = next;
        if (preferences == null) return;
        SharedPreferences.Editor edit = preferences.edit();
        if (next == null) edit.remove(sessionKey);
        else edit.putString(sessionKey, next.cookieHeader);
        edit.apply();
    }

    private Response exchange(String path, Body body, String mediaType, int limit, int timeout, String cookieHeader)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/api/" + path).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(timeout == BOOTSTRAP_TIMEOUT ? 20_000 : 10_000);
            conn.setReadTimeout(timeout);
            conn.setRequestProperty("Accept", mediaType);
            conn.setRequestProperty("Accept-Encoding", "gzip");
            if (!cookieHeader.isEmpty()) conn.setRequestProperty("Cookie", cookieHeader);
            if (body != null) {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", body.type);
                if (body.stream == null) conn.setFixedLengthStreamingMode(body.length());
                else conn.setChunkedStreamingMode(64 * 1024);
                try (OutputStream output = conn.getOutputStream()) {
                    body.writeTo(output);
                }
            }
            int status = conn.getResponseCode();
            boolean gzip = "gzip".equalsIgnoreCase(conn.getContentEncoding());
            if (status < 200 || status >= 300) {
                throw new HttpError(status, errorMessage(conn, gzip, status));
            }
            String contentType = conn.getContentType();
            if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase(mediaType)) {
                throw new IOException("Сервер вернул неожиданный формат ответа.");
            }
            return new Response(read(conn.getInputStream(), gzip, limit), sessionCookies(conn));
        } finally {
            conn.disconnect();
        }
    }

    private static String errorMessage(HttpURLConnection conn, boolean gzip, int status) {
        try {
            Object detail = parseJson(read(conn.getErrorStream(), gzip, 64 * 1024)).opt("detail");
            if (detail instanceof String && !((String) detail).trim().isEmpty()) return (String) detail;
            if (detail instanceof JSONArray) return "Проверьте введённые данные.";
        } catch (IOException ignored) {
            // Proxies can return HTML error pages.
        }
        if (status == 401) return "Сервер требует вход. Проверьте адрес учебной смены.";
        if (status >= 500) return "Сервер недоступен. Попробуйте ещё раз.";
        return "Сервер отклонил запрос (" + status + ").";
    }

    private static String sessionCookies(HttpURLConnection conn) {
        Map<String, String> found = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> header : conn.getHeaderFields().entrySet()) {
            if (!"Set-Cookie".equalsIgnoreCase(header.getKey())) continue;
            for (String value : header.getValue()) {
                Matcher cookie = SESSION_COOKIE.matcher(value.trim());
                if (cookie.find()) found.put(cookie.group(1), cookie.group(1) + "=" + cookie.group(2));
            }
        }
        return String.join("; ", found.values());
    }

    private static boolean safeCookieHeader(String header) {
        if (header == null || header.isEmpty() || header.length() > 300) return false;
        for (String cookie : header.split("; ", -1)) {
            if (!SESSION_COOKIE.matcher(cookie).matches()) return false;
        }
        return true;
    }

    private static byte[] read(InputStream raw, boolean gzip, int limit) throws IOException {
        if (raw == null) return new byte[0];
        try (InputStream owned = raw;
             InputStream stream = gzip ? new GZIPInputStream(owned) : owned) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = stream.read(buffer)) != -1) {
                if (n > limit - bytes.size()) throw new IOException("Ответ сервера слишком большой.");
                bytes.write(buffer, 0, n);
            }
            return bytes.toByteArray();
        }
    }

    static JSONObject fields(Object... entries) throws IOException {
        JSONObject json = new JSONObject();
        try {
            for (int index = 0; index < entries.length; index += 2) {
                Object value = entries[index + 1];
                if (value != null) json.put((String) entries[index], value);
            }
        } catch (JSONException error) {
            throw new IOException("Не удалось подготовить запрос.", error);
        }
        return json;
    }

    private static JSONObject parseJson(byte[] body) throws IOException {
        try {
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException error) {
            throw new IOException("Не удалось прочитать ответ сервера.", error);
        }
    }

    private static String speechPath(String id, String operation) throws IOException {
        if (id == null || !SPEECH_ID.matcher(id).matches()) throw new IOException("Неверный идентификатор ответа.");
        return "speech/" + id + "/" + operation;
    }

    private static Body jsonBody(JSONObject json) {
        return new Body(JSON + "; charset=utf-8", utf8(json.toString()), null, null, null);
    }

    private static Body multipart(String filename, String mediaType, String provider, byte[] data, InputStream stream) {
        String boundary = "DriveCopilot-" + UUID.randomUUID().toString();
        StringBuilder head = new StringBuilder();
        if (provider != null) {
            addField(head, boundary, "provider", provider);
            addField(head, boundary, "lang", "ru");
        }
        head.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(filename).append("\"\r\n")
                .append("Content-Type: ").append(mediaType).append("\r\n\r\n");
        return new Body("multipart/form-data; boundary=" + boundary, utf8(head.toString()), data, stream,
                utf8("\r\n--" + boundary + "--\r\n"));
    }

    private static void addField(StringBuilder head, String boundary, String name, String value) {
        head.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n")
                .append(value).append("\r\n");
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    static final class HttpError extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;

        HttpError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static final class Session {
        final String cookieHeader;

        Session(String cookieHeader) {
            this.cookieHeader = cookieHeader;
        }
    }

    private static final class Response {
        final byte[] body;
        final String cookieHeader;

        Response(byte[] body, String cookieHeader) {
            this.body = body;
            this.cookieHeader = cookieHeader;
        }
    }

    private static final class Body {
        final String type;
        final byte[] prefix;
        final byte[] data;
        final InputStream stream;
        final byte[] suffix;

        Body(String type, byte[] prefix, byte[] data, InputStream stream, byte[] suffix) {
            this.type = type;
            this.prefix = prefix;
            this.data = data;
            this.stream = stream;
            this.suffix = suffix;
        }

        int length() {
            return prefix.length + (data == null ? 0 : data.length) + (suffix == null ? 0 : suffix.length);
        }

        void writeTo(OutputStream output) throws IOException {
            output.write(prefix);
            if (data != null) output.write(data);
            if (stream != null) {
                int total = 0;
                int n;
                byte[] buffer = new byte[64 * 1024];
                while ((n = stream.read(buffer)) != -1) {
                    if (n > ARCHIVE_LIMIT - total) throw new IOException("Архив больше 256 МБ.");
                    output.write(buffer, 0, n);
                    total += n;
                }
            }
            if (suffix != null) output.write(suffix);
        }
    }
}
