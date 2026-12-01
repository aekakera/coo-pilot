package ru.drivecopilot.mobile;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import ru.drivecopilot.mobile.NativeMapNetwork.Point;
import ru.drivecopilot.mobile.NativeMapNetwork.Road;

public final class NativeDriverMap extends FrameLayout {
    private static final Point YAKUTSK = Point.valid(62.027, 129.733);
    private static final Locale RUSSIAN = Locale.forLanguageTag("ru-RU");
    private final boolean compact;
    private final int panel, ink, muted, green, paper, chip;
    private final MapSurface surface;
    private final TextView modeButton, openButton, locateButton, routeButton, message;
    private final LinearLayout zoomControls, routeControls, credits;
    private List<Zone> zones = Collections.emptyList();
    private final List<Point> nearbyOrders = new ArrayList<>();
    private String activeShift = "";
    private String pickupZone = "", destinationZone = "";
    private Point pickup, destination, current, manualStart, manualEnd, zoneAnchor;
    private Point prospectPoint;
    private Road road;
    private Runnable openAction, locateAction;
    private boolean diagram = true, explicitMode, manual, routing;
    private boolean immersive;
    private float demoProgress = -1;
    private boolean demoRoute, demoOffline;
    private volatile boolean closed;
    private volatile int routeVersion;
    private final DriveApi tilesSource;

    public NativeDriverMap(Context context, boolean dark, boolean compact, DriveApi tilesSource) {
        super(context);
        this.compact = compact;
        this.tilesSource = tilesSource;
        panel = dark ? 0xff2f343d : Color.WHITE;
        ink = dark ? 0xffffffff : 0xff1e1e1e;
        muted = dark ? 0xffc5cad3 : 0xff505864;
        green = dark ? 0xff96ea28 : 0xff146414;
        paper = dark ? 0xff454b57 : 0xffedf0f3;
        chip = dark ? 0xff3c4935 : 0xffe7f6d6;
        setBackground(background(paper, 16));
        setClipToOutline(true);
        surface = new MapSurface(context, dark);
        addView(surface, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        modeButton = control("Схема зон", 12);
        modeButton.setOnClickListener(v -> {
            if (compact && openAction != null) openAction.run();
            else if (diagram) showRealMap();
            else showZoneDiagram();
        });
        addView(modeButton, position(Gravity.START | Gravity.TOP, 8, 8, 8, 0));

        locateButton = control("⌖", 23);
        locateButton.setContentDescription("Моё местоположение");
        locateButton.setOnClickListener(v -> {
            if (current != null) setLocation(current.latitude, current.longitude);
            else if (locateAction != null) locateAction.run();
        });
        addView(locateButton, position(Gravity.END | Gravity.TOP, 0, 8, 8, 0));

        zoomControls = new LinearLayout(context);
        zoomControls.setOrientation(LinearLayout.VERTICAL);
        TextView plus = control("+", 24);
        plus.setContentDescription("Приблизить карту");
        plus.setOnClickListener(v -> surface.zoomBy(1, surface.getWidth() / 2f, surface.getHeight() / 2f));
        zoomControls.addView(plus);
        TextView minus = control("−", 24);
        minus.setContentDescription("Отдалить карту");
        minus.setOnClickListener(v -> surface.zoomBy(-1, surface.getWidth() / 2f, surface.getHeight() / 2f));
        LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT);
        spacing.topMargin = dp(6);
        zoomControls.addView(minus, spacing);
        addView(zoomControls, position(Gravity.END | Gravity.TOP, 0, 62, 8, 0));

        routeControls = new LinearLayout(context);
        routeControls.setGravity(Gravity.CENTER);
        TextView from = control("Отсюда", 13);
        from.setContentDescription("Поставить начало маршрута в центре карты");
        from.setOnClickListener(v -> pickPoint(true));
        routeControls.addView(from);
        TextView to = control("Сюда", 13);
        to.setContentDescription("Поставить конец маршрута в центре карты");
        to.setOnClickListener(v -> pickPoint(false));
        addNext(routeControls, to);
        routeButton = control("Маршрут", 13);
        routeButton.setContentDescription("Построить маршрут через OSRM");
        routeButton.setOnClickListener(v -> requestRoute());
        addNext(routeControls, routeButton);
        addView(routeControls, position(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 6, 0, 6, 34));

        message = label("", 12);
        message.setMaxLines(2);
        message.setEllipsize(TextUtils.TruncateAt.END);
        message.setPadding(dp(9), dp(4), dp(9), dp(4));
        message.setBackground(background(panel, 9));
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(message, position(Gravity.BOTTOM | Gravity.START, 8, 0, 8, compact ? 52 : 90));

        openButton = control("Карта", 13);
        openButton.setOnClickListener(v -> { if (openAction != null) openAction.run(); });
        addView(openButton, position(Gravity.START | Gravity.BOTTOM, 8, 0, 0, 8));

        credits = new LinearLayout(context);
        credits.setGravity(Gravity.CENTER_VERTICAL);
        credits.setPadding(dp(5), 0, dp(5), 0);
        credits.setBackground(background(panel, 7));
        TextView attribution = label(tilesSource == null ? "© OpenStreetMap" : "© 2ГИС", 11);
        if (tilesSource == null) {
            attribution.setContentDescription("Авторы и лицензия OpenStreetMap");
            attribution.setOnClickListener(v -> openLink("https://www.openstreetmap.org/copyright"));
        }
        credits.addView(attribution, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)));
        if (!compact && tilesSource == null) {
            TextView fix = label("Исправить карту", 11);
            fix.setOnClickListener(v -> openLink("https://www.openstreetmap.org/fixthemap"));
            addNext(credits, fix, dp(30));
        }
        addView(credits, position(Gravity.END | Gravity.BOTTOM, 0, 0, 4, 3));
        updateControls();
    }

    public void setOpenAction(Runnable action) {
        openAction = action;
        updateControls();
    }

    public void setLocateAction(Runnable requestLocation) {
        locateAction = requestLocation;
        updateControls();
    }

    void setImmersive(boolean fullScreen) {
        immersive = fullScreen;
        credits.setLayoutParams(fullScreen
                ? position(Gravity.START | Gravity.TOP, 14, 62, 0, 0)
                : position(Gravity.END | Gravity.BOTTOM, 0, 0, 4, 3));
        updateControls();
    }

    public boolean isZoneDiagram() { return diagram; }
    boolean uses2Gis() { return tilesSource != null; }

    void showDemoRoute(boolean connected) {
        demoRoute = true;
        demoOffline = !connected;
        setImmersive(true);
        showRealMap();
        if (connected && pickup != null && destination != null) requestRoute();
        else showMessage("Демо · схема маршрута");
    }

    void setDemoProgress(float progress) {
        demoProgress = Math.max(0, Math.min(1, progress));
        surface.invalidate();
    }

    void fitDemoRoute() {
        if (pickup != null && destination != null)
            surface.fit(pickup, destination, road == null ? Collections.emptyList() : road.points);
    }

    public void showRealMap() {
        explicitMode = true;
        switchMode(false);
    }

    public void showZoneDiagram() {
        explicitMode = true;
        switchMode(true);
    }

    public void setLocation(double latitude, double longitude) {
        Point point = Point.valid(latitude, longitude);
        if (point == null || closed) return;
        current = point;
        showRealMap();
        surface.centerOn(point, 16);
        updateControls();
    }

    public void setProjection(JSONObject state, JSONObject order) {
        if (closed) return;
        JSONObject shift = state == null ? null : state.optJSONObject("shift");
        String shiftKey = shift == null ? "" : shift.optString("dataset") + "/" + shift.optString("shift_id");
        boolean changeShift = !activeShift.equals(shiftKey);
        if (changeShift) {
            activeShift = shiftKey;
            manual = false;
            manualStart = manualEnd = zoneAnchor = null;
        }
        List<Zone> updated = new ArrayList<>();
        JSONArray demand = state == null ? null : state.optJSONArray("demand");
        JSONObject cockpit = state == null ? null : state.optJSONObject("cockpit");
        JSONObject prospect = cockpit == null ? null : cockpit.optJSONObject("zone");
        String suggestedZone = prospect == null ? "" : prospect.optString("zone");
        Point firstZone = null;
        prospectPoint = null;
        if (demand != null) {
            for (int i = 0; i < demand.length(); i++) {
                JSONObject row = demand.optJSONObject(i);
                if (row == null || row.isNull("zone")) continue;
                Point center = point(row, "zone_lat", "zone_lon");
                if (row.optString("zone").equals(suggestedZone)) prospectPoint = center;
                int orders = row.optInt("orders", -1);
                if (firstZone == null && center != null && orders >= 0) firstZone = center;
                updated.add(new Zone(row.optString("zone"), orders, center));
            }
        }
        zones = updated;
        nearbyOrders.clear();
        JSONArray orders = state == null ? null : state.optJSONArray("orders");
        if (orders != null) {
            for (int i = 0; i < orders.length() && nearbyOrders.size() < 6; i++) {
                JSONObject other = orders.optJSONObject(i);
                if (other == null || !other.isNull("decision")
                        || (order != null && order.optString("order_id").equals(other.optString("order_id")))) continue;
                Point pickupPoint = point(other, "pickup_lat", "pickup_lon");
                if (pickupPoint != null) nearbyOrders.add(pickupPoint);
            }
        }
        pickupZone = order == null ? "" : order.optString("from_zone", "");
        destinationZone = order == null ? "" : order.optString("to_zone", "");
        Point from = point(order, "pickup_lat", "pickup_lon");
        Point to = point(order, "destination_lat", "destination_lon");
        boolean changed = !Point.same(pickup, from) || !Point.same(destination, to);
        pickup = from;
        destination = to;
        if (!manual && (changed || changeShift)) {
            clearRoute();
            if (from != null && to != null) surface.fit(from, to, Collections.emptyList());
            else if (from != null || to != null) surface.centerOn(from != null ? from : to, 15);
        }
        if (from == null && to == null && firstZone != null && zoneAnchor == null && !manual && current == null) {
            zoneAnchor = prospectPoint != null ? prospectPoint : firstZone;
            surface.centerOn(zoneAnchor, 13);
        }
        if (!explicitMode) switchMode(from == null && to == null && firstZone == null);
        updateControls();
        surface.invalidate();
    }

    public void close() {
        closed = true;
        routeVersion++;
        surface.visible = Collections.emptySet();
    }

    private void switchMode(boolean value) {
        if (diagram == value) return;
        diagram = value;
        if (diagram) surface.visible = Collections.emptySet();
        updateControls();
        surface.invalidate();
    }

    private void updateControls() {
        modeButton.setText(diagram ? "Схема зон" : "Геокарта");
        boolean switchVisible = !immersive && (!compact || openAction == null);
        modeButton.setVisibility(switchVisible ? VISIBLE : GONE);
        modeButton.setClickable(switchVisible);
        modeButton.setFocusable(switchVisible);
        modeButton.setContentDescription(switchVisible
                ? diagram ? "Схема зон. Переключить на геокарту" : "Геокарта. Переключить на схему зон"
                : null);
        locateButton.setVisibility(!immersive && locateAction != null && (!compact || !diagram) ? VISIBLE : GONE);
        openButton.setVisibility(compact && openAction != null ? VISIBLE : GONE);
        boolean tools = !compact && !diagram;
        zoomControls.setVisibility(tools ? VISIBLE : GONE);
        routeControls.setVisibility(tools && !demoRoute ? VISIBLE : GONE);
        credits.setVisibility(diagram || demoOffline ? GONE : VISIBLE);
        routeButton.setText(routing ? "Строим…" : "Маршрут");
        routeButton.setEnabled(!routing && start() != null && end() != null);
        routeButton.setAlpha(routeButton.isEnabled() ? 1f : .62f);
        message.setVisibility(!diagram && message.length() > 0 ? VISIBLE : GONE);
        String description = tilesSource == null ? "Карта OpenStreetMap" : "Карта 2ГИС";
        if (demoOffline) description = "Схема демо-маршрута без сети";
        if (diagram) {
            StringBuilder summary = new StringBuilder("Схема зон спроса");
            int count = 0;
            for (Zone zone : zones) {
                if (zone.orders < 0) continue;
                summary.append(". Зона ").append(zone.name).append(", число заказов ").append(zone.orders);
                if (++count == 3) break;
            }
            description = summary.toString();
        }
        if (!TextUtils.equals(surface.getContentDescription(), description)) surface.setContentDescription(description);
    }

    private Point start() { return manual ? manualStart : pickup; }
    private Point end() { return manual ? manualEnd : destination; }

    void showOrderRoute() {
        if (!compact && !manual && pickup != null && destination != null) requestRoute();
    }

    private void pickPoint(boolean startPoint) {
        if (!manual) {
            manualStart = pickup;
            manualEnd = destination;
            manual = true;
        }
        if (startPoint) manualStart = surface.centerPoint();
        else manualEnd = surface.centerPoint();
        clearRoute();
        if (start() == null || end() == null) showMessage(startPoint ? "Выберите конец маршрута" : "Выберите начало маршрута");
        else showMessage("Две точки передадим в OSRM при построении");
        surface.invalidate();
    }

    private void clearRoute() {
        road = null;
        routing = false;
        routeVersion++;
        showMessage("");
    }

    private void requestRoute() {
        Point from = start(), to = end();
        if (from == null || to == null || routing || closed) return;
        if (Point.same(from, to)) {
            showMessage("Выберите разные точки маршрута");
            return;
        }
        routing = true;
        int version = ++routeVersion;
        updateControls();
        NativeMapNetwork.ROUTE_WORKER.execute(() -> {
            if (closed || version != routeVersion) return;
            Road result = null;
            try { result = NativeMapNetwork.route(from, to); }
            catch (IOException | JSONException ignored) { }
            Road completed = result;
            post(() -> {
                if (closed || version != routeVersion) return;
                routing = false;
                road = completed;
                if (road == null) {
                    showMessage("Маршрут недоступен. Проверьте связь и точки.");
                } else {
                    String distance = road.distance < 1000 ? Math.round(road.distance) + " м"
                            : String.format(RUSSIAN, "%.1f км", road.distance / 1000);
                    showMessage(distance + " · " + Math.max(1, Math.round(road.duration / 60)) + " мин · OSRM");
                    surface.fit(from, to, road.points);
                }
                surface.invalidate();
            });
        });
    }

    private void showMessage(String value) {
        message.setText(value);
        updateControls();
    }

    private void openLink(String address) {
        try { getContext().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(address))); }
        catch (ActivityNotFoundException ignored) { }
    }

    private static Point point(JSONObject row, String lat, String lon) {
        return row == null ? null : Point.valid(row.optDouble(lat, Double.NaN), row.optDouble(lon, Double.NaN));
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private GradientDrawable background(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private TextView label(String text, int size) {
        TextView label = new TextView(getContext());
        label.setText(text);
        label.setTextColor(ink);
        label.setTextSize(size);
        label.setGravity(Gravity.CENTER);
        label.setFontFeatureSettings("tnum");
        return label;
    }

    private TextView control(String text, int size) {
        TextView button = label(text, size);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setMinWidth(dp(48));
        button.setMinHeight(dp(48));
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x287d9b87), background(panel, 12), null));
        button.setFocusable(true);
        return button;
    }

    private LayoutParams position(int gravity, int left, int top, int right, int bottom) {
        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, gravity);
        lp.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return lp;
    }

    private void addNext(LinearLayout row, View view) { addNext(row, view, LayoutParams.WRAP_CONTENT); }

    private void addNext(LinearLayout row, View view, int height) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, height);
        lp.leftMargin = dp(6);
        row.addView(view, lp);
    }

    private static final class Zone {
        final String name;
        final int orders;
        final Point center;

        Zone(String name, int orders, Point center) {
            this.name = name;
            this.orders = orders;
            this.center = center;
        }
    }

    private final class MapSurface extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Typeface mapText = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        private final RectF rect = new RectF();
        private final Path path = new Path();
        private final Set<String> pending = new HashSet<>();
        private final Map<String, Long> failed = new HashMap<>();
        private final ColorMatrixColorFilter tileColors;
        private final GestureDetector gestures;
        private final ScaleGestureDetector scaleDetector;
        private final Context appContext;
        private volatile Set<String> visible = Collections.emptySet();
        private double x = mercatorX(YAKUTSK), y = mercatorY(YAKUTSK), zoom = 13;
        private Point fitStart, fitEnd;
        private boolean multitouch;

        MapSurface(Context context, boolean dark) {
            super(context);
            appContext = context.getApplicationContext();
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            ColorMatrix colors = new ColorMatrix();
            colors.setSaturation(dark ? .4f : .65f);
            if (dark) colors.postConcat(new ColorMatrix(new float[]{
                    -.38f, 0, 0, 0, 123, 0, -.38f, 0, 0, 129, 0, 0, -.38f, 0, 143, 0, 0, 0, 1, 0}));
            tileColors = new ColorMatrixColorFilter(colors);
            gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent event) { return true; }
                @Override public boolean onScroll(MotionEvent first, MotionEvent last, float dx, float dy) {
                    if (multitouch) return false;
                    x = wrap(x + dx / world());
                    y = clamp(y + dy / world(), 0, 1);
                    invalidate();
                    return true;
                }
                @Override public boolean onDoubleTap(MotionEvent event) {
                    zoomBy(1, event.getX(), event.getY());
                    return true;
                }
            });
            scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector gesture) {
                    zoomBy(log2(gesture.getScaleFactor()), gesture.getFocusX(), gesture.getFocusY());
                    return true;
                }
            });
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (diagram || compact || closed) return false;
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                multitouch = false;
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            if (event.getPointerCount() > 1) multitouch = true;
            scaleDetector.onTouchEvent(event);
            gestures.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_UP || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
            return true;
        }

        @Override protected void onDetachedFromWindow() {
            visible = Collections.emptySet();
            super.onDetachedFromWindow();
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            if (fitStart != null && fitEnd != null && oldw == 0) fit(fitStart, fitEnd, Collections.emptyList());
        }

        void centerOn(Point point, double level) {
            fitStart = fitEnd = null;
            x = mercatorX(point);
            y = mercatorY(point);
            zoom = level;
            invalidate();
        }

        Point centerPoint() { return Point.valid(Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - y * 2)))), x * 360 - 180); }

        void fit(Point from, Point to, List<Point> points) {
            if (getWidth() == 0 || getHeight() == 0) {
                fitStart = from;
                fitEnd = to;
                return;
            }
            fitStart = fitEnd = null;
            double origin = mercatorX(from);
            double minX = Math.min(origin, origin + deltaX(mercatorX(to), origin));
            double maxX = Math.max(origin, origin + deltaX(mercatorX(to), origin));
            double minY = Math.min(mercatorY(from), mercatorY(to));
            double maxY = Math.max(mercatorY(from), mercatorY(to));
            for (Point point : points) {
                double px = origin + deltaX(mercatorX(point), origin), py = mercatorY(point);
                minX = Math.min(minX, px);
                maxX = Math.max(maxX, px);
                minY = Math.min(minY, py);
                maxY = Math.max(maxY, py);
            }
            x = wrap((maxX + minX) / 2);
            y = (maxY + minY) / 2;
            double width = Math.max(dp(64), getWidth() - dp(100));
            double height = Math.max(dp(64), getHeight() - dp(compact ? 94 : 170));
            zoom = clamp(log2(Math.min(width / Math.max(maxX - minX, 1e-9),
                    height / Math.max(maxY - minY, 1e-9)) / dp(256)), 3, 16);
            invalidate();
        }

        void zoomBy(double delta, float anchorX, float anchorY) {
            double scale = world();
            zoom = clamp(zoom + delta, 3, 19);
            double adjustment = 1 / scale - 1 / world();
            x = wrap(x + (anchorX - getWidth() / 2d) * adjustment);
            y = clamp(y + (anchorY - getHeight() / 2d) * adjustment, 0, 1);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(paper);
            if (closed) return;
            if (diagram) drawDiagram(canvas);
            else {
                if (demoOffline) drawDemoGrid(canvas);
                else drawTiles(canvas);
                drawMapData(canvas);
            }
        }

        private void drawDemoGrid(Canvas canvas) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(50, Color.red(muted), Color.green(muted), Color.blue(muted)));
            int gap = dp(18);
            for (int x = gap / 2; x < getWidth(); x += gap)
                for (int y = gap / 2; y < getHeight(); y += gap)
                    canvas.drawCircle(x, y, dp(1), paint);
        }

        private void drawDiagram(Canvas canvas) {
            List<Zone> ordered = new ArrayList<>();
            includeZone(ordered, pickupZone);
            includeZone(ordered, destinationZone);
            int limit = compact ? 3 : 9;
            for (Zone zone : zones) {
                if (ordered.size() >= limit) break;
                includeZone(ordered, zone.name);
            }
            if (ordered.isEmpty()) {
                text(canvas, "Пока нет данных по зонам", getWidth() / 2f, getHeight() / 2f, 14, muted, true);
                return;
            }

            float width = getWidth() / 3f;
            int rows = (ordered.size() + 2) / 3;
            float height = Math.min(dp(108), (getHeight() - dp(122)) / (float) rows);
            height = Math.max(height, dp(46));
            float top = Math.max(dp(54), (getHeight() - rows * height) / 2f);
            int max = 1;
            for (Zone zone : ordered) max = Math.max(max, zone.orders);
            for (int i = 0; i < ordered.size(); i++) {
                Zone zone = ordered.get(i);
                float cx = (i % 3 + .5f) * width, cy = top + (i / 3 + .5f) * height;
                float rx = Math.max(dp(18), width / 2f - dp(6)), ry = height / 2f - dp(4);
                path.reset();
                path.moveTo(cx - rx, cy);
                path.lineTo(cx - .71f * rx, cy - ry);
                path.lineTo(cx + .65f * rx, cy - ry);
                path.lineTo(cx + rx, cy);
                path.lineTo(cx + .71f * rx, cy + ry);
                path.lineTo(cx - .65f * rx, cy + ry);
                path.close();
                paint.setColor(zone.name.equals(pickupZone) || zone.name.equals(destinationZone) ? chip : panel);
                canvas.drawPath(path, paint);
                paint.setColor(Color.argb(zone.orders < 0 ? 0 : 20 + 56 * zone.orders / max,
                        Color.red(green), Color.green(green), Color.blue(green)));
                canvas.drawPath(path, paint);
                text(canvas, "Зона " + zone.name, cx, cy - (zone.orders >= 0 ? dp(5) : -dp(5)), 12, ink, true);
                if (zone.orders >= 0) text(canvas, String.valueOf(zone.orders), cx, cy + dp(13), 13, green, true);
            }
            if (!compact) {
                text(canvas, "Заказы за последний интервал", getWidth() / 2f, getHeight() - dp(20), 12, muted, true);
            }
        }

        private void includeZone(List<Zone> target, String name) {
            if (name.isEmpty() || "null".equals(name)) return;
            for (Zone zone : target) if (zone.name.equals(name)) return;
            for (Zone zone : zones) {
                if (zone.name.equals(name)) {
                    target.add(zone);
                    return;
                }
            }
            target.add(new Zone(name, -1, null));
        }

        private void drawTiles(Canvas canvas) {
            final int level = (int) zoom;
            final int columns = 1 << level;
            final double size = world();
            final double tileSize = size / columns;
            final double left = x * size - getWidth() / 2d, top = y * size - getHeight() / 2d;
            final int firstX = (int) Math.floor(left / tileSize), lastX = (int) Math.ceil((left + getWidth()) / tileSize);
            final int firstY = Math.max(0, (int) Math.floor(top / tileSize));
            final int lastY = Math.min(columns, (int) Math.ceil((top + getHeight()) / tileSize));
            Set<String> currentTiles = new HashSet<>();
            List<String> missing = new ArrayList<>();
            boolean usableTile = false;
            boolean waiting = false;
            long now = SystemClock.elapsedRealtime();
            failed.values().removeIf(retry -> retry <= now);
            paint.setColor(Color.WHITE);
            paint.setColorFilter(tileColors);
            for (int ty = firstY; ty < lastY; ty++) {
                for (int tx = firstX; tx < lastX; tx++) {
                    String key = level + "/" + Math.floorMod(tx, columns) + "/" + ty;
                    currentTiles.add(key);
                    Bitmap tile = NativeMapNetwork.cachedTile(tilesSource, key);
                    if (tile == null) {
                        if (!failed.containsKey(key)) {
                            waiting = true;
                            if (!pending.contains(key)) missing.add(key);
                        }
                        continue;
                    }
                    usableTile = true;
                    float px = (float) (tx * tileSize - left), py = (float) (ty * tileSize - top);
                    rect.set(px, py, px + (float) tileSize + .5f, py + (float) tileSize + .5f);
                    canvas.drawBitmap(tile, null, rect, paint);
                }
            }
            paint.setColorFilter(null);
            visible = currentTiles;
            for (String key : missing) requestTile(key);
            if (!usableTile) text(canvas, waiting ? "Загружаем карту…" : "Подложка карты недоступна",
                    getWidth() / 2f, getHeight() / 2f - dp(16), 13, muted, true);
        }

        private void requestTile(String key) {
            if (!pending.add(key)) return;
            try {
                NativeMapNetwork.TILE_WORKERS.execute(() -> {
                    boolean unavailable = false;
                    if (!closed && visible.contains(key)) {
                        try { NativeMapNetwork.loadTile(appContext, tilesSource, key); }
                        catch (IOException problem) { unavailable = true; }
                    }
                    final boolean blocked = unavailable;
                    post(() -> {
                        pending.remove(key);
                        if (blocked) {
                            failed.put(key, SystemClock.elapsedRealtime() + 30_000);
                            if (failed.size() > 128) failed.keySet().retainAll(visible);
                        }
                        if (!closed && isAttachedToWindow() && !diagram) invalidate();
                    });
                });
            } catch (RejectedExecutionException busy) {
                pending.remove(key);
                postInvalidateDelayed(350);
            }
        }

        private void drawMapData(Canvas canvas) {
            if (!compact) {
                int max = 1;
                for (Zone zone : zones) if (zone.center != null) max = Math.max(max, zone.orders);
                for (Zone zone : zones) {
                    if (zone.center == null || zone.orders < 0) continue;
                    float intensity = zone.orders / (float) max;
                    paint.setColor(Color.argb(42 + Math.round(intensity * 90), Color.red(green), Color.green(green), Color.blue(green)));
                    canvas.drawCircle(screenX(zone.center), screenY(zone.center), dp(9 + 20 * intensity), paint);
                    text(canvas, String.valueOf(zone.orders), screenX(zone.center), screenY(zone.center) + dp(4), 11, ink, true);
                }
            }
            for (Point order : nearbyOrders) {
                paint.setColor(panel);
                canvas.drawCircle(screenX(order), screenY(order), dp(5), paint);
                paint.setColor(ink);
                canvas.drawCircle(screenX(order), screenY(order), dp(3), paint);
            }
            marker(canvas, prospectPoint, 0xff96ea28, "Спрос");
            if (road != null) drawRoad(canvas);
            else if (demoProgress >= 0 && pickup != null && destination != null) {
                paint.setColor(green);
                paint.setStrokeWidth(dp(3));
                paint.setPathEffect(new android.graphics.DashPathEffect(new float[]{dp(6), dp(6)}, 0));
                canvas.drawLine(screenX(pickup), screenY(pickup), screenX(destination), screenY(destination), paint);
                paint.setPathEffect(null);
            }
            marker(canvas, start(), green, "Подача");
            marker(canvas, end(), ink, "Назначение");
            marker(canvas, current, 0xff2464b6, "Вы");
            if (demoProgress >= 0 && pickup != null && destination != null) {
                List<Point> points = road == null ? java.util.Arrays.asList(pickup, destination) : road.points;
                double index = (points.size() - 1) * demoProgress;
                Point from = points.get((int) Math.floor(index)), to = points.get((int) Math.ceil(index));
                double part = index - Math.floor(index);
                Point point = Point.valid(from.latitude + part * (to.latitude - from.latitude),
                        from.longitude + part * (to.longitude - from.longitude));
                if (point != null) drawDemoCar(canvas, point, from, to);
            }
            if (!compact && road == null && !demoRoute) {
                float cx = getWidth() / 2f, cy = getHeight() / 2f;
                paint.setStrokeWidth(dp(2));
                paint.setColor(0x9942594c);
                canvas.drawLine(cx - dp(7), cy, cx + dp(7), cy, paint);
                canvas.drawLine(cx, cy - dp(7), cx, cy + dp(7), paint);
            }
        }

        private void drawDemoCar(Canvas canvas, Point point, Point from, Point to) {
            float px = screenX(point), py = screenY(point);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(px, py, dp(14), paint);
            paint.setColor(0xff96ea28);
            canvas.drawCircle(px, py, dp(12), paint);
            float angle = (float) Math.toDegrees(Math.atan2(screenX(to) - screenX(from), screenY(from) - screenY(to)));
            canvas.save();
            canvas.rotate(angle, px, py);
            path.reset();
            path.moveTo(px, py - dp(7));
            path.lineTo(px + dp(6), py + dp(6));
            path.lineTo(px, py + dp(3));
            path.lineTo(px - dp(6), py + dp(6));
            path.close();
            paint.setColor(0xff146414);
            canvas.drawPath(path, paint);
            canvas.restore();
        }

        private void drawRoad(Canvas canvas) {
            path.reset();
            boolean first = true;
            for (Point point : road.points) {
                if (first) path.moveTo(screenX(point), screenY(point));
                else path.lineTo(screenX(point), screenY(point));
                first = false;
            }
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(panel);
            paint.setStrokeWidth(dp(7));
            canvas.drawPath(path, paint);
            paint.setColor(green);
            paint.setStrokeWidth(dp(4));
            canvas.drawPath(path, paint);
            paint.setStyle(Paint.Style.FILL);
        }

        private void marker(Canvas canvas, Point point, int color, String caption) {
            if (point == null) return;
            float px = screenX(point), py = screenY(point);
            if (px < 0 || py < 0 || px > getWidth() || py > getHeight()) return;
            paint.setColor(panel);
            canvas.drawCircle(px, py, dp(9), paint);
            paint.setColor(color);
            canvas.drawCircle(px, py, dp(6), paint);
            if (!compact && getWidth() >= dp(220)) {
                float labelX = clampFloat(px, dp(49), getWidth() - dp(49));
                float labelY = py < dp(45) ? py + dp(34) : py - dp(15);
                paint.setTextSize(dp(11));
                float half = paint.measureText(caption) / 2 + dp(7);
                rect.set(labelX - half, labelY - dp(14), labelX + half, labelY + dp(5));
                paint.setColor(panel);
                canvas.drawRoundRect(rect, dp(5), dp(5), paint);
                text(canvas, caption, labelX, labelY, 11, ink, true);
            }
        }

        private float screenX(Point p) { return (float) (getWidth() / 2d + deltaX(mercatorX(p), x) * world()); }
        private float screenY(Point p) { return (float) (getHeight() / 2d + (mercatorY(p) - y) * world()); }
        private double world() { return dp(256) * Math.pow(2, zoom); }

        private void text(Canvas canvas, String value, float x, float y, int size, int color, boolean center) {
            paint.setTypeface(mapText);
            paint.setTextAlign(center ? Paint.Align.CENTER : Paint.Align.LEFT);
            paint.setTextSize(dp(size));
            paint.setColor(color);
            canvas.drawText(value, x, y, paint);
        }
    }

    private static double mercatorX(Point p) { return (p.longitude + 180) / 360; }

    private static double mercatorY(Point p) {
        double radians = Math.toRadians(clamp(p.latitude, -85.05112878, 85.05112878));
        return (1 - Math.log(Math.tan(radians) + 1 / Math.cos(radians)) / Math.PI) / 2;
    }

    private static double deltaX(double point, double origin) {
        double distance = point - origin;
        return distance - Math.floor(distance + .5);
    }

    private static double wrap(double value) { return value - Math.floor(value); }
    private static double log2(double value) { return Math.log(value) / Math.log(2); }
    private static double clamp(double value, double lo, double hi) { return Math.max(lo, Math.min(hi, value)); }
    private static float clampFloat(float value, float lo, float hi) { return Math.max(lo, Math.min(hi, value)); }
}
