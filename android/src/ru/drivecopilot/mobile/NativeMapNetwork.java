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
    private static final String USER_AGENT = "DriveCopilot-Android (+https://github.com/aekakera/drive-copilot)";
    private static final String TILES = "https://tile.openstreetmap.org";
    private static final String ROUTER = "https://routing.openstreetmap.de/routed-car/route/v1/driving/";
    private static final long ROUTE_INTERVAL_MS = 1100;
    static final ThreadPoolExecutor TILE_WORKERS = new ThreadPoolExecutor(3, 3, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(36), task -> new Thread(task, "DriveMapTile"));
    static final ExecutorService ROUTE_WORKER = Executors.newSingleThreadExecutor(task -> new Thread(task, "DriveRoute"));
    private static final LruCache<String, Bitmap> tiles = new LruCache<String, Bitmap>(20 * 1024) {
        @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getAllocationByteCount() / 1024; }
    };
    private static boolean cacheInitialized;
    private static long nextRoute;

    static Bitmap cachedTile(DriveApi source, String key) { return tiles.get(tileCacheKey(source, key)); }

    static Bitmap loadTile(Context context, DriveApi source, String key) throws IOException {
        String cacheKey = tileCacheKey(source, key);
        Bitmap existing = tiles.get(cacheKey);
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
        tiles.put(cacheKey, bitmap);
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

    private static String tileCacheKey(DriveApi source, String key) {
        return (source == null ? "osm" : "2gis@" + source.baseUrl()) + "/" + key;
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

    static Road route(Point start, Point end) throws IOException, JSONException {
        checkRouteInterval();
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

    private static synchronized void checkRouteInterval() throws IOException {
        long now = SystemClock.elapsedRealtime();
        if (now < nextRoute) throw new IOException("Route rate limit");
        nextRoute = now + ROUTE_INTERVAL_MS;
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

    private static byte[] read(HttpURLConnection connection, int maxBytes) throws IOException {
        if (connection.getResponseCode() != 200 || connection.getContentLength() > maxBytes) {
            throw new IOException("Map service unavailable");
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

        Road(List<Point> points, double distance, double duration) {
            this.points = points;
            this.distance = distance;
            this.duration = duration;
        }
    }
}
