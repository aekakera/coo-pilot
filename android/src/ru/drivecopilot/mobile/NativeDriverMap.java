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
import ru.drivecopilot.mobile.NativeMapNetwork.Router;
import ru.drivecopilot.mobile.NativeMapNetwork.Tiles;

public final class NativeDriverMap extends FrameLayout {
    private static final Point YAKUTSK = Point.valid(62.027, 129.733);
    private static final Locale RUSSIAN = Locale.forLanguageTag("ru-RU");
    private final DriverLocale language;
    private final boolean compact;
    private final int panel, ink, muted, green, blue, paper, chip;
    private final MapSurface surface;
    private final TextView modeButton, openButton, locateButton, routeButton, message;
    private final TextView attribution, fix, tileStatus;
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
    private final boolean driverChrome;
    private int driverTopInset, driverBottomInset;
    private boolean fitDriverStops, hideDriverControls;
    private int tileStatusLabel;
    private boolean driving;
    private float demoProgress = -1;
    private float fromProgress = -1;
    private long progressTime;
    private boolean followCar;
    private boolean demoRoute, demoOffline;
    private volatile boolean closed;
    private volatile int routeVersion;
    private volatile int tileVersion;
    private Tiles tilesSource;
    private Router routeSource;

    public NativeDriverMap(Context context, boolean dark, boolean compact, DriveApi tilesSource) {
        this(context,dark,compact,tilesSource,false);
    }

    NativeDriverMap(Context context, boolean dark, boolean compact, DriveApi tilesSource,boolean driverChrome) {
        super(context);
        language = new DriverLocale(context);
        this.compact = compact;
        this.driverChrome=driverChrome;
        this.tilesSource = tilesSource;
        if (!driverChrome && tilesSource != null && tilesSource.hasMapKey())
            routeSource = (from, to) -> NativeMapNetwork.twoGisRoute(tilesSource.routingKey(),from,to);
        panel = dark ? 0xff2f343d : Color.WHITE;
        ink = dark ? 0xffffffff : 0xff1e1e1e;
        muted = dark ? 0xffc5cad3 : 0xff505864;
        green = dark ? 0xff96ea28 : 0xff146414;
        blue = dark ? 0xff55b7ff : 0xff1c6dba;
        paper = dark ? 0xff454b57 : 0xffedf0f3;
        chip = dark ? 0xff3c4935 : 0xffe7f6d6;
        setBackground(background(paper, 16));
        setClipToOutline(!driverChrome);
        surface = new MapSurface(context, dark);
        addView(surface, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        modeButton = control(msg(R.string.driver_map_area_diagram), 12);
        modeButton.setOnClickListener(v -> {
            if (compact && openAction != null) openAction.run();
            else if (diagram) showRealMap();
            else showZoneDiagram();
        });
        addView(modeButton, position(Gravity.START | Gravity.TOP, 8, 8, 8, 0));

        locateButton = control("⌖", 23);
        locateButton.setContentDescription(msg(R.string.driver_my_location));
        locateButton.setOnClickListener(v -> {
            if (demoRoute && demoProgress >= 0) { followCar = true; surface.invalidate(); }
            else if (current != null) setLocation(current.latitude, current.longitude);
            else if (locateAction != null) locateAction.run();
        });
        addView(locateButton, position(Gravity.END | Gravity.TOP, 0, 8, 8, 0));

        zoomControls = new LinearLayout(context);
        zoomControls.setOrientation(LinearLayout.VERTICAL);
        TextView plus = control("+", 24);
        plus.setContentDescription(msg(R.string.driver_map_zoomin));
        plus.setOnClickListener(v -> surface.zoomBy(1, surface.getWidth() / 2f, surface.getHeight() / 2f));
        zoomControls.addView(plus);
        TextView minus = control("−", 24);
        minus.setContentDescription(msg(R.string.driver_map_zoomout));
        minus.setOnClickListener(v -> surface.zoomBy(-1, surface.getWidth() / 2f, surface.getHeight() / 2f));
        LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT);
        spacing.topMargin = dp(6);
        zoomControls.addView(minus, spacing);
        addView(zoomControls, position(Gravity.END | Gravity.TOP, 0, 62, 8, 0));

        routeControls = new LinearLayout(context);
        routeControls.setGravity(Gravity.CENTER);
        TextView from = control(msg(R.string.driver_map_from), 13);
        from.setContentDescription(msg(R.string.driver_map_start_here));
        from.setOnClickListener(v -> pickPoint(true));
        routeControls.addView(from);
        TextView to = control(msg(R.string.driver_map_to), 13);
        to.setContentDescription(msg(R.string.driver_map_end_here));
        to.setOnClickListener(v -> pickPoint(false));
        addNext(routeControls, to);
        routeButton = control(msg(R.string.driver_map_route), 13);
        routeButton.setContentDescription(msg(R.string.driver_map_build_route));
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

        openButton = control(msg(R.string.driver_map), 13);
        openButton.setOnClickListener(v -> { if (openAction != null) openAction.run(); });
        addView(openButton, position(Gravity.START | Gravity.BOTTOM, 8, 0, 0, 8));

        credits = new LinearLayout(context);
        credits.setGravity(Gravity.CENTER_VERTICAL);
        credits.setPadding(dp(5), 0, dp(5), 0);
        credits.setBackground(background(panel, 7));
        attribution = label("", 11);
        credits.addView(attribution, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)));
        fix = compact ? null : label(msg(R.string.driver_map_fix), 11);
        if (fix != null) {
            fix.setOnClickListener(v -> openLink("https://www.openstreetmap.org/fixthemap"));
            addNext(credits, fix, dp(30));
        }
        tileStatus=label("",11);
        tileStatus.setMaxWidth(dp(152));
        tileStatus.setSingleLine();
        tileStatus.setEllipsize(TextUtils.TruncateAt.END);
        tileStatus.setVisibility(GONE);
        tileStatus.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        addNext(credits,tileStatus,dp(30));
        addView(credits, position(Gravity.END | Gravity.BOTTOM, 0, 0, 4, 3));
        updateAttribution();
        if(driverChrome)placeDriverControls();
        updateControls();
    }

    private String msg(int id, Object... args) { return language.get(id, args); }

    void setProviders(Tiles tiles, Router router) {
        if (tilesSource != tiles) {
            tilesSource = tiles;
            tileVersion++;
            surface.resetTiles();
            updateAttribution();
        }
        if (routeSource != router) {
            routeSource = router;
            clearRoute();
        }
        updateControls();
        surface.invalidate();
    }

    private void updateAttribution() {
        boolean osm = tilesSource == null;
        attribution.setText(osm ? "© OpenStreetMap" : "© 2ГИС");
        attribution.setContentDescription(osm ? msg(R.string.driver_map_attribution) : null);
        attribution.setOnClickListener(osm ? v -> openLink("https://www.openstreetmap.org/copyright") : null);
        attribution.setClickable(osm && !driving);
        if (fix != null) {
            fix.setVisibility(osm && !immersive ? VISIBLE : GONE);
            fix.setClickable(!driving);
        }
    }

    private void updateTileStatus(int label) {
        if(tileStatusLabel==label)return;
        tileStatusLabel=label;
        // Tile availability is drawn by the map, so update the annotation after this frame.
        post(()->{
            if(tileStatusLabel!=label || closed)return;
            tileStatus.setText(label==0?"":msg(label));
            tileStatus.setVisibility(label==0?GONE:VISIBLE);
        });
    }

    void driving(boolean restricted) {
        driving = restricted;
        updateAttribution();
        updateControls();
    }

    private Runnable exploreAction;
    void setExploreAction(Runnable action){ exploreAction=action; }
    private void exploring(){
        fitDriverStops=false;
        if(exploreAction!=null) exploreAction.run();
    }
    public void setOpenAction(Runnable action) {
        openAction = action;
        updateControls();
    }

    public void setLocateAction(Runnable requestLocation) {
        locateAction = requestLocation;
        updateControls();
    }

    private void placeDriverControls() {
        zoomControls.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams minus=(LinearLayout.LayoutParams)zoomControls.getChildAt(1).getLayoutParams();
        minus.topMargin=0;
        minus.setMarginStart(dp(6));
        zoomControls.getChildAt(1).setLayoutParams(minus);
        setDriverHeaderInset(0);
    }

    void setDriverHeaderInset(int top) {
        driverTopInset=dp(top);
        zoomControls.setLayoutParams(position(Gravity.END|Gravity.TOP,0,top+8,62,0));
        locateButton.setLayoutParams(position(Gravity.END|Gravity.TOP,0,top+8,8,0));
        fitOrderMarkers();
    }

    void setDriverBottomInset(int inset) {
        if(driverBottomInset==inset)return;
        driverBottomInset=inset;
        LayoutParams size=(LayoutParams)credits.getLayoutParams();
        size.bottomMargin=dp(4)+inset;
        credits.setLayoutParams(size);
        fitOrderMarkers();
    }

    void showDriverControls(boolean show) {
        if (hideDriverControls==!show) return;
        hideDriverControls=!show;
        updateControls();
        fitOrderMarkers();
    }

    void setDriverStops(double fromLat,double fromLon,double toLat,double toLon) {
        Point start=Point.valid(fromLat,fromLon), end=Point.valid(toLat,toLon);
        if(Point.same(start,pickup) && Point.same(end,destination))return;
        pickup=start;
        destination=end;
        fitDriverStops=start!=null || end!=null;
        fitOrderMarkers();
        surface.invalidate();
    }

    private void fitOrderMarkers() {
        if(!fitDriverStops)return;
        Point a=pickup!=null?pickup:destination;
        Point b=destination!=null?destination:a;
        surface.fit(a,b,Collections.emptyList());
    }

    @Override protected void onSizeChanged(int width,int height,int oldWidth,int oldHeight) {
        super.onSizeChanged(width,height,oldWidth,oldHeight);
        if(driverChrome && (height<dp(154))!=(oldHeight<dp(154)))updateControls();
    }

    void setImmersive(boolean fullScreen) {
        immersive = fullScreen;
        credits.setLayoutParams(fullScreen
                ? position(Gravity.START | Gravity.BOTTOM, 8, 0, 8, 4)
                : position(Gravity.END | Gravity.BOTTOM, 0, 0, 4, 3));
        updateAttribution();
        updateControls();
    }

    public boolean isZoneDiagram() { return diagram; }
    boolean uses2Gis() { return tilesSource != null; }

    private static Road fetchRoad(Router provider, Point from, Point to) throws IOException, JSONException {
        return provider == null ? NativeMapNetwork.route(from, to) : provider.route(from, to);
    }

    void showDemoRoute(boolean connected) {
        demoRoute = true;
        demoOffline = !connected;
        setImmersive(true);
        showRealMap();
        if (connected && pickup != null && destination != null) requestRoute();
        else showMessage(msg(R.string.driver_map_demo_diagram));
    }

    void setDemoProgress(float progress) {
        float target = Math.max(0, Math.min(1, progress));
        if (target == demoProgress) return;
        long now = SystemClock.elapsedRealtime();
        fromProgress = demoProgress < 0 || target < demoProgress || target-demoProgress > .2f
                ? target : displayedProgress(now);
        demoProgress = target;
        progressTime = now;
        surface.invalidate();
    }

    private float displayedProgress(long now) {
        return fromProgress < 0 ? demoProgress : fromProgress + (demoProgress-fromProgress)
                * Math.min(1f, (now-progressTime)/500f);
    }

    void fitDemoRoute() {
        followCar = false;
        fitVisibleRoute();
    }

    private void fitVisibleRoute() {
        if (pickup == null || destination == null) return;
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
        modeButton.setText(diagram ? msg(R.string.driver_map_area_diagram) : msg(R.string.driver_map_geo));
        boolean switchVisible = !driving && !immersive && (!compact || openAction == null);
        modeButton.setVisibility(switchVisible ? VISIBLE : GONE);
        modeButton.setClickable(switchVisible);
        modeButton.setFocusable(switchVisible);
        modeButton.setContentDescription(switchVisible
                ? diagram ? msg(R.string.driver_map_switch_geo) : msg(R.string.driver_map_switch_diagram)
                : null);
        locateButton.setVisibility(!driving && !hideDriverControls && locateAction != null && (!compact || !diagram) ? VISIBLE : GONE);
        openButton.setVisibility(!driving && compact && openAction != null ? VISIBLE : GONE);
        boolean tools = !driving && !compact && !diagram;
        zoomControls.setVisibility(tools && !hideDriverControls && (!driverChrome || getHeight()>=dp(154)) ? VISIBLE : GONE);
        routeControls.setVisibility(tools && !driverChrome && !immersive && !demoRoute ? VISIBLE : GONE);
        credits.setVisibility(diagram || demoOffline ? GONE : VISIBLE);
        routeButton.setText(routing ? msg(R.string.driver_map_building) : msg(R.string.driver_map_route));
        routeButton.setEnabled(!routing && start() != null && end() != null);
        routeButton.setAlpha(routeButton.isEnabled() ? 1f : .62f);
        message.setVisibility(!diagram && message.length()>0 && (exploreAction==null || !demoRoute) ? VISIBLE : GONE);
        String description = tilesSource == null ? msg(R.string.driver_map_openstreetmap) : msg(R.string.driver_map_2gis);
        if (demoOffline) description = msg(R.string.driver_map_demo_offline);
        if (diagram) {
            StringBuilder summary = new StringBuilder(msg(R.string.driver_map_demand_diagram));
            int count = 0;
            for (Zone zone : zones) {
                if (zone.orders < 0) continue;
                summary.append(". ").append(msg(R.string.driver_map_demand_zone, zone.name)).append(", ")
                    .append(msg(R.string.driver_map_demand_order_count, zone.orders));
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
        if (start() == null || end() == null) showMessage(startPoint ? msg(R.string.driver_map_choose_destination) : msg(R.string.driver_map_choose_start));
        else showMessage(msg(R.string.driver_map_selected_both));
        surface.invalidate();
    }

    private void clearRoute() {
        road = null;
        routing = false;
        routeVersion++;
        showMessage("");
    }

    private void requestRoute() {
        if(driverChrome)return;
        Point from = start(), to = end();
        if (from == null || to == null || routing || closed) return;
        if (Point.same(from, to)) {
            showMessage(demoRoute ? msg(R.string.driver_you_here) : msg(R.string.driver_map_choose_different));
            return;
        }
        routing = true;
        int version = ++routeVersion;
        Router provider=routeSource;
        updateControls();
        NativeMapNetwork.ROUTE_WORKER.execute(() -> {
            if (closed || version != routeVersion) return;
            Road result = null;
            try { result = fetchRoad(provider,from,to); }
            catch (IOException | JSONException error) {
                String kind = error.getClass().getSimpleName();
                if (error.getMessage() != null && error.getMessage().matches("HTTP [0-9]{3}")) kind = error.getMessage();
                android.util.Log.i("DriverMap","Route unavailable: " + kind);
            }
            Road completed = result;
            post(() -> {
                if (closed || version != routeVersion) return;
                routing = false;
                road = completed;
                if (road == null) {
                    showMessage(msg(R.string.driver_map_route_unavailable));
                } else {
                    String distance = road.distance < 1000 ? Math.round(road.distance) + " м"
                            : String.format(RUSSIAN, "%.1f км", road.distance / 1000);
                    showMessage(msg(R.string.driver_distance_time, distance, Math.max(1, Math.round(road.duration / 60))));
                    if (demoRoute) {
                        if (followCar) fitVisibleRoute();
                    } else surface.fit(from, to, road.points);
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
        private double bearing, lastAngle;

        MapSurface(Context context, boolean dark) {
            super(context);
            appContext = context.getApplicationContext();
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            ColorMatrix colors = new ColorMatrix();
            if(dark && driverChrome) {
                // Equivalent to the web map's desaturation, inversion and contrast.
                colors.set(new float[]{
                    .05318f,-.73816f,-.09822f,0,215.016f,
                    -.22840f,-.48551f,-.06929f,0,215.016f,
                    -.20618f,-.77232f,.19530f,0,215.016f,
                    0,0,0,1,0
                });
            } else {
                colors.setSaturation(dark ? .4f : .65f);
                if(dark)colors.postConcat(new ColorMatrix(new float[]{
                    -.38f,0,0,0,123,0,-.38f,0,0,129,0,0,-.38f,0,143,0,0,0,1,0}));
            }
            tileColors = new ColorMatrixColorFilter(colors);
            gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent event) { return true; }
                @Override public boolean onScroll(MotionEvent first, MotionEvent last, float dx, float dy) {
                    if (multitouch) return false;
                    exploring();
                    followCar = false;
                    x = wrap(x + (dx*Math.cos(bearing) + dy*Math.sin(bearing)) / world());
                    y = clamp(y + (dy*Math.cos(bearing) - dx*Math.sin(bearing)) / world(), 0, 1);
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
            if (diagram || compact || closed || driving) return false;
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                multitouch = false;
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            if (event.getPointerCount() == 2) {
                exploring();
                multitouch = true;
                double angle = Math.atan2(event.getY(1)-event.getY(0), event.getX(1)-event.getX(0));
                if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    bearing = Math.IEEEremainder(bearing + angle-lastAngle, 2*Math.PI);
                    invalidate();
                }
                lastAngle = angle;
            }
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
            if (driverChrome && fitDriverStops && w>0 && h>0) fitOrderMarkers();
            else if (fitStart != null && fitEnd != null && oldw == 0) fit(fitStart, fitEnd, Collections.emptyList());
        }

        void centerOn(Point point, double level) {
            fitStart = fitEnd = null;
            x = mercatorX(point);
            y = mercatorY(point);
            zoom = level;
            if(driverChrome)y+=(driverBottomInset-driverTopInset)/(2*world());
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
            int visibleTop=driverTopInset+(hideDriverControls || driving ? 0 : dp(34));
            double height = Math.max(dp(46), getHeight() - (driverChrome
                ? visibleTop+driverBottomInset+dp(74) : dp(compact ? 94 : 170)));
            zoom = clamp(log2(Math.min(width / Math.max(maxX - minX, 1e-9),
                    height / Math.max(maxY - minY, 1e-9)) / dp(256)), 3, 16);
            if(driverChrome)y+=(driverBottomInset-visibleTop)/(2*world());
            invalidate();
        }

        void zoomBy(double delta, float anchorX, float anchorY) {
            exploring();
            double scale = world();
            zoom = clamp(zoom + delta, 3, 19);
            double adjustment = 1 / scale - 1 / world();
            double dx = anchorX-getWidth()/2d, dy = anchorY-getHeight()/2d;
            x = wrap(x + (dx*Math.cos(bearing) + dy*Math.sin(bearing))*adjustment);
            y = clamp(y + (dy*Math.cos(bearing) - dx*Math.sin(bearing))*adjustment, 0, 1);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(paper);
            if (closed) return;
            if (diagram) drawDiagram(canvas);
            else {
                long now = SystemClock.elapsedRealtime();
                if (followCar && pickup != null && destination != null && demoProgress >= 0) {
                    double index = road == null ? displayedProgress(now) : road.pointIndex(displayedProgress(now));
                    Point a = road == null ? pickup : road.points.get((int)Math.floor(index));
                    Point b = road == null ? destination : road.points.get((int)Math.ceil(index));
                    double part = road == null ? index : index-Math.floor(index);
                    x = mercatorX(a) + part*deltaX(mercatorX(b), mercatorX(a));
                    y = mercatorY(a) + part*(mercatorY(b)-mercatorY(a));
                }
                canvas.save();
                canvas.rotate((float)Math.toDegrees(bearing), getWidth()/2f, getHeight()/2f);
                if (demoOffline) drawDemoGrid(canvas);
                else drawTiles(canvas);
                drawMapData(canvas);
                canvas.restore();
                if (fromProgress >= 0 && now-progressTime < 500) postInvalidateOnAnimation();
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
                text(canvas, msg(R.string.driver_map_no_zone_data), getWidth() / 2f, getHeight() / 2f, 14, muted, true);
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
                text(canvas, msg(R.string.driver_map_demand_zone, zone.name), cx,
                    cy - (zone.orders >= 0 ? dp(5) : -dp(5)), 12, ink, true);
                if (zone.orders >= 0) text(canvas, String.valueOf(zone.orders), cx, cy + dp(13), 13, green, true);
            }
            if (!compact) {
                text(canvas, msg(R.string.driver_map_latest_orders), getWidth() / 2f, getHeight() - dp(20), 12, muted, true);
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
            double c = Math.abs(Math.cos(bearing)), s = Math.abs(Math.sin(bearing));
            double halfW = (getWidth()*c + getHeight()*s)/2, halfH = (getWidth()*s + getHeight()*c)/2;
            final int firstX = (int)Math.floor((x*size-halfW)/tileSize), lastX = (int)Math.ceil((x*size+halfW)/tileSize);
            final int firstY = Math.max(0, (int)Math.floor((y*size-halfH)/tileSize));
            final int lastY = Math.min(columns, (int)Math.ceil((y*size+halfH)/tileSize));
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
            updateTileStatus(usableTile ? 0 : waiting ? R.string.driver_map_loading : R.string.driver_map_tiles_unavailable);
        }

        private void requestTile(String key) {
            if (!pending.add(key)) return;
            Tiles provider=tilesSource;
            int version=tileVersion;
            try {
                NativeMapNetwork.TILE_WORKERS.execute(() -> {
                    boolean unavailable = false;
                    if (!closed && version==tileVersion && visible.contains(key)) {
                        try { NativeMapNetwork.loadTile(appContext, provider, key); }
                        catch (IOException problem) { unavailable = true; }
                    }
                    final boolean blocked = unavailable;
                    post(() -> {
                        if(version!=tileVersion)return;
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

        private void resetTiles() {
            pending.clear();
            failed.clear();
            visible=Collections.emptySet();
        }

        private void drawMapData(Canvas canvas) {
            if(driverChrome){
                marker(canvas,current,blue,msg(R.string.driver_you));
                marker(canvas,pickup,blue,msg(R.string.driver_pickup));
                marker(canvas,destination,green,msg(R.string.driver_destination));
                return;
            }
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
            marker(canvas, prospectPoint, 0xff96ea28, msg(R.string.driver_map_demand));
            if (road != null || demoProgress >= 0)
                drawLeg(canvas,road,start(),end(),green);
            marker(canvas,start(),blue,msg(R.string.driver_pickup));
            marker(canvas,end(),green,msg(R.string.driver_destination));
            if (demoProgress < 0) marker(canvas,current,blue,msg(R.string.driver_you));
            if (demoProgress >= 0 && pickup != null && destination != null) {
                List<Point> points = road == null ? java.util.Arrays.asList(pickup, destination) : road.points;
                double progress = displayedProgress(SystemClock.elapsedRealtime());
                double index = road == null ? progress : road.pointIndex(progress);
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

        private void drawLeg(Canvas canvas, Road leg, Point from, Point to, int color) {
            if (from==null || to==null || Point.same(from,to)) return;
            path.reset();
            if (leg==null) {
                path.moveTo(screenX(from),screenY(from));
                path.lineTo(screenX(to),screenY(to));
                paint.setPathEffect(new android.graphics.DashPathEffect(new float[]{dp(6),dp(6)},0));
            } else {
                boolean first = true;
                for (Point point : leg.points) {
                    if (first) path.moveTo(screenX(point), screenY(point));
                    else path.lineTo(screenX(point), screenY(point));
                    first = false;
                }
            }
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(panel);
            paint.setStrokeWidth(dp(7));
            canvas.drawPath(path, paint);
            paint.setColor(color);
            paint.setStrokeWidth(dp(leg==null?3:4));
            canvas.drawPath(path, paint);
            paint.setPathEffect(null);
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
                float labelY = py < dp(45) ? py + dp(34) : py - dp(15);
                paint.setTypeface(mapText);
                paint.setTextSize(dp(11));
                float half = paint.measureText(caption) / 2 + dp(7);
                float margin=Math.min(half+dp(3),getWidth()/2f);
                float labelX=clampFloat(px,margin,getWidth()-margin);
                if(driverChrome && !hideDriverControls && !driving
                        && labelY+dp(5)>driverTopInset+dp(8) && labelY-dp(14)<driverTopInset+dp(56)) {
                    float buttonEdge=zoomControls.getLeft()-dp(4);
                    if(buttonEdge-half>=margin)labelX=Math.min(labelX,buttonEdge-half);
                }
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
