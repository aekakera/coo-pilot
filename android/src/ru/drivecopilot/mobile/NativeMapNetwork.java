package ru.drivecopilot.mobile;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.http.HttpResponseCache;
import android.os.SystemClock;
import android.util.LruCache;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.ResponseCache;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class NativeMapNetwork {
    interface Tiles {
        String tileCacheScope();
        byte[] mapTile(String key) throws IOException;
    }

    interface Router {
        Road route(Point from, Point to) throws IOException, JSONException;
    }

    private static final String USER_AGENT = "DriveCopilot-Android (+https://github.com/aekakera/drive-copilot)";
    private static final String TILES = "https://tile.openstreetmap.org";
    private static final String ROUTER = "https://routing.openstreetmap.de/routed-car/route/v1/driving/";
    private static final long ROUTE_INTERVAL_MS = 1100;
    static final ThreadPoolExecutor TILE_WORKERS = new ThreadPoolExecutor(3, 3, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(36), task -> new Thread(task, "DriveMapTile"));
    static final ExecutorService ROUTE_WORKER = Executors.newSingleThreadExecutor(task -> new Thread(task, "DriveRoute"));
    private static final class TileCache {
        static final LruCache<String, Bitmap> images = new LruCache<String, Bitmap>(20 * 1024) {
            @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getAllocationByteCount() / 1024; }
        };
    }
    private static boolean cacheInitialized;
    private static long nextRoute;

    static byte[] twoGisTile(String tile, String key) throws IOException {
        if (key.isEmpty() || !tile.matches("\\d{1,2}/\\d{1,7}/\\d{1,7}")) throw new IOException("Карта 2ГИС недоступна.");
        HttpURLConnection connection = connect("https://tile0.maps.2gis.com/v2/tiles/online_hd/"
            + tile + ".png?key=" + android.net.Uri.encode(key), false);
        try {
            return read(connection, 512 * 1024);
        } finally {
            connection.disconnect();
        }
    }

    static Bitmap cachedTile(Tiles source, String key) { return TileCache.images.get(tileCacheKey(source, key)); }

    static Bitmap loadTile(Context context, Tiles source, String key) throws IOException {
        String cacheKey = tileCacheKey(source, key);
        Bitmap existing = TileCache.images.get(cacheKey);
        if (existing != null) return existing;
        byte[] image = source == null ? osmTile(context, key) : source.mapTile(key);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, options);
        if (options.outWidth != options.outHeight || (options.outWidth != 256 && (source == null || options.outWidth != 512)))
            throw new IOException("Unexpected tile dimensions");
        options.inJustDecodeBounds = false;
        Bitmap bitmap = BitmapFactory.decodeByteArray(image, 0, image.length, options);
        if (bitmap == null) throw new IOException("Invalid tile");
        TileCache.images.put(cacheKey, bitmap);
        return bitmap;
    }

    private static byte[] osmTile(Context context, String key) throws IOException {
        installCache(context);
        HttpURLConnection connection = connect(TILES + "/" + key + ".png", true);
        try {
            return read(connection, 2_000_000);
        } finally {
            connection.disconnect();
        }
    }

    private static String tileCacheKey(Tiles source, String key) {
        return (source == null ? "osm" : source.tileCacheScope()) + "/" + key;
    }

    private static synchronized void installCache(Context context) {
        if (cacheInitialized) return;
        if (ResponseCache.getDefault() == null) {
            try {
                HttpResponseCache.install(new File(context.getCacheDir(), "map-http"), 48L * 1024 * 1024);
            } catch (IOException ignored) { }
        }
        cacheInitialized = true;
    }

    static Road twoGisRoute(String key, Point start, Point end) throws IOException, JSONException {
        if (key.isEmpty()) throw new IOException("Missing 2GIS credentials");
        HttpURLConnection connection = connect("https://routing.api.2gis.com/routing/7.0.0/global?key="
                + android.net.Uri.encode(key), false);
        try {
            JSONArray points = mapPoints(start, end);
            points.getJSONObject(0).put("type", "stop").put("start", true);
            points.getJSONObject(1).put("type", "stop").put("start", false);
            byte[] body = new JSONObject().put("points", points).put("transport", "driving")
                    .put("output", "detailed").put("route_mode", "fastest").put("traffic_mode", "jam")
                    .put("locale", "ru").put("alternative", 0).toString().getBytes(StandardCharsets.UTF_8);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setFixedLengthStreamingMode(body.length);
            try (java.io.OutputStream out = connection.getOutputStream()) { out.write(body); }
            return parseTwoGis(new JSONObject(new String(read(connection, 2_000_000), StandardCharsets.UTF_8)));
        } finally {
            connection.disconnect();
        }
    }

    static JSONArray mapPoints(Point start, Point end) throws JSONException {
        return new JSONArray().put(new JSONObject().put("lat", start.latitude).put("lon", start.longitude))
            .put(new JSONObject().put("lat", end.latitude).put("lon", end.longitude));
    }

    static Road parseTwoGis(JSONObject response) throws IOException, JSONException {
        if (!"OK".equals(response.optString("status"))) throw new IOException("No 2GIS route");
        JSONObject route = response.getJSONArray("result").getJSONObject(0);
        JSONArray maneuvers = route.getJSONArray("maneuvers");
        List<Point> line = new ArrayList<>();
        for (int i = 0; i < maneuvers.length(); i++) {
            JSONObject path = maneuvers.getJSONObject(i).optJSONObject("outcoming_path");
            JSONArray segments = path == null ? null : path.optJSONArray("geometry");
            if (segments == null) continue;
            for (int j = 0; j < segments.length(); j++)
                addWkt(line, segments.getJSONObject(j).getString("selection"));
        }
        return validatedRoad(line, route.getDouble("total_distance"), route.getDouble("total_duration"));
    }

    private static void addWkt(List<Point> target, String input) throws IOException {
        String wkt = input.trim();
        int start = wkt.indexOf('(');
        if (start < 0 || !wkt.endsWith(")") || !wkt.substring(0,start).trim().matches("(?i)LINESTRING( Z)?"))
            throw new IOException("Invalid geometry");
        try {
            for (String coord : wkt.substring(start+1,wkt.length()-1).split(",")) {
                String[] axes = coord.trim().split("\\s+");
                if (axes.length < 2) throw new IOException("Invalid coordinate");
                appendPoint(target, Double.parseDouble(axes[1]), Double.parseDouble(axes[0]));
            }
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid coordinate", invalid);
        }
    }

    static Road proxyRoad(JSONObject data) throws IOException, JSONException {
        if (!"2gis".equals(data.optString("provider"))) throw new IOException("Unexpected map provider");
        JSONArray source = data.getJSONArray("points");
        List<Point> line = new ArrayList<>();
        for (int i=0;i<source.length();i++) {
            JSONArray point=source.getJSONArray(i);
            appendPoint(line, point.getDouble(0), point.getDouble(1));
        }
        return validatedRoad(line, data.getDouble("distance_m"), data.getDouble("duration_s"));
    }

    private static void appendPoint(List<Point> line, double lat, double lon) throws IOException {
        Point point = Point.valid(lat, lon);
        if (point == null || line.size() >= 30_000) throw new IOException("Invalid route geometry");
        if (line.isEmpty() || !Point.same(line.get(line.size()-1), point)) line.add(point);
    }

    private static Road validatedRoad(List<Point> line, double meters, double seconds) throws IOException {
        if (line.size() < 2 || !Double.isFinite(meters) || meters <= 0
                || !Double.isFinite(seconds) || seconds < 0) throw new IOException("Incomplete route");
        return new Road(line, meters, seconds);
    }

    static Road route(Point start, Point end) throws IOException, JSONException {
        long delay = reserveRouteSlot();
        if (delay > 0) {
            try { Thread.sleep(delay); }
            catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IOException("Route cancelled");
            }
        }
        String coordinates = String.format(Locale.US, "%.6f,%.6f;%.6f,%.6f",
                start.longitude, start.latitude, end.longitude, end.latitude);
        HttpURLConnection connection = connect(ROUTER + coordinates
                + "?overview=simplified&geometries=geojson&generate_hints=false", false);
        try {
            JSONObject response = new JSONObject(new String(read(connection, 2_000_000), StandardCharsets.UTF_8));
            if (!"Ok".equals(response.optString("code"))) throw new IOException("No route");
            JSONObject route = response.getJSONArray("routes").getJSONObject(0);
            double distance = route.getDouble("distance");
            double duration = route.getDouble("duration");
            if (!Double.isFinite(distance) || !Double.isFinite(duration) || distance <= 0 || duration < 0) {
                throw new IOException("Invalid distance or duration");
            }
            JSONArray coordinatesList = route.getJSONObject("geometry").getJSONArray("coordinates");
            if (coordinatesList.length() < 2 || coordinatesList.length() > 30_000) {
                throw new IOException("Invalid route geometry");
            }
            List<Point> points = new ArrayList<>(coordinatesList.length());
            for (int index = 0; index < coordinatesList.length(); index++) {
                JSONArray point = coordinatesList.getJSONArray(index);
                Point value = Point.valid(point.getDouble(1), point.getDouble(0));
                if (value == null) throw new IOException("Invalid route point");
                points.add(value);
            }
            return new Road(points, distance, duration);
        } finally {
            connection.disconnect();
        }
    }

    private static synchronized long reserveRouteSlot() {
        long now = SystemClock.elapsedRealtime();
        long scheduled = Math.max(now, nextRoute);
        nextRoute = scheduled + ROUTE_INTERVAL_MS;
        return scheduled - now;
    }

    private static HttpURLConnection connect(String address, boolean useCache) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setUseCaches(useCache);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        connection.setConnectTimeout(6500);
        connection.setReadTimeout(10000);
        return connection;
    }

    static byte[] read(HttpURLConnection connection, int maxBytes) throws IOException {
        if (connection.getResponseCode() != 200 || connection.getContentLength() > maxBytes) {
            throw new IOException("HTTP " + connection.getResponseCode());
        }
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] block = new byte[8192];
            int count;
            while ((count = input.read(block)) != -1) {
                if (output.size() + count > maxBytes) throw new IOException("Map response too large");
                output.write(block, 0, count);
            }
            return output.toByteArray();
        }
    }

    static final class Point {
        final double latitude;
        final double longitude;

        private Point(double latitude, double longitude) {
            this.latitude = latitude;
            this.longitude = longitude;
        }

        static Point valid(double latitude, double longitude) {
            return Double.isFinite(latitude) && Double.isFinite(longitude)
                    && Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180
                    ? new Point(latitude, longitude) : null;
        }

        static boolean same(Point left, Point right) {
            return left == right || left != null && right != null
                    && left.latitude == right.latitude && left.longitude == right.longitude;
        }
    }

    static final class Road {
        final List<Point> points;
        final double distance;
        final double duration;
        final double[] cumulative;

        Road(List<Point> points, double distance, double duration) {
            this.points = points;
            this.distance = distance;
            this.duration = duration;
            cumulative = new double[points.size()];
            for (int i = 1; i < points.size(); i++) {
                Point a = points.get(i-1), b = points.get(i);
                double dx = (b.longitude - a.longitude) * Math.cos(Math.toRadians((a.latitude + b.latitude) / 2));
                cumulative[i] = cumulative[i-1] + Math.hypot(dx, b.latitude - a.latitude);
            }
        }

        double pointIndex(double fraction) {
            double position = fraction * cumulative[cumulative.length-1];
            int index = java.util.Arrays.binarySearch(cumulative, position);
            if (index >= 0) return index;
            int end = Math.min(cumulative.length-1, -index-1);
            return end-1 + (position-cumulative[end-1]) / (cumulative[end]-cumulative[end-1]);
        }
    }
}
