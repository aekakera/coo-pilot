package ru.drivecopilot.mobile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.text.NumberFormat;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity implements DriverVoice.Listener {
    private static final int MIC_PERMISSION = 10, GPS_PERMISSION = 11, SAVE_LOG = 12, PICK_ARCHIVE = 13;
    private static final int MATCH = DriverUi.MATCH, WRAP = DriverUi.WRAP;
    private static final Locale RU = new Locale("ru", "RU");
    private static final JSONObject EMPTY = new JSONObject();

    private enum Screen { ORDERS, MAP, ASSISTANT, HISTORY, SETTINGS, ORDER, BID, ALERTS, FILTERS, VOICE, SHIFT }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final Runnable pollTask = this::refresh;
    private final LinkedHashSet<String> speechIds = new LinkedHashSet<>();
    private final LocationListener locationListener = new LocationListener() {
        @Override public void onLocationChanged(Location location) { receiveLocation(location); }
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    };

    private SharedPreferences preferences;
    private DriveApi api;
    private DriverVoice voice;
    private DriverVoice.State voiceState = DriverVoice.State.IDLE;
    private DriverUi ui;
    private JSONObject state;
    private Screen screen = Screen.ORDERS, orderBack = Screen.ORDERS;
    private String orderId, mapOrderId;
    private int bid;
    private boolean sound, dark, foreground, destroyed, pending, online, connectedOnce, attempted, resumeMic;
    private boolean polling;
    private String connectionError = "", reply = "", caption = "", captionTitle = "", signature = "";
    private LinearLayout root, header, body, footer, banner, captionRow;
    private ScrollView scroll;
    private TextView captionLabel, captionValue, micLabel, shiftClock;
    private View micIcon;
    private LinearLayout mapDemand;
    private View micButton;
    private NativeDriverMap map;
    private Location lastLocation;
    private LocationManager locationManager;
    private boolean locating;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        preferences = getSharedPreferences("driver", MODE_PRIVATE);
        sound = preferences.getBoolean("sound", true);
        if (saved != null) {
            screen = Screen.valueOf(saved.getString("screen", "ORDERS"));
            orderId = saved.getString("order");
            bid = saved.getInt("bid");
        }
        openServer(preferences.getString("server", getString(R.string.default_server)));
    }

    private void openServer(String server) {
        if (voice != null) voice.shutdown();
        api = new DriveApi(server, preferences);
        voice = new DriverVoice(this, api, this);
        voiceState = DriverVoice.State.IDLE;
        state = null;
        pending = false;
        polling = false;
        connectedOnce = false;
        attempted = false;
        online = false;
        reply = caption = captionTitle = connectionError = "";
        speechIds.clear();
        build();
        if (foreground) refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        if (resumeMic) {
            resumeMic = false;
            voice.start();
        }
        refresh();
    }

    @Override protected void onPause() {
        foreground = false;
        main.removeCallbacks(pollTask);
        voice.stop();
        voice.stopSpeaking();
        cancelLocation();
        super.onPause();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        network.shutdownNow();
        if (map != null) map.close();
        if (voice != null) voice.shutdown();
        cancelLocation();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putString("screen", screen.name());
        out.putString("order", orderId);
        out.putInt("bid", bid);
        super.onSaveInstanceState(out);
    }

    private void refresh() {
        main.removeCallbacks(pollTask);
        if (!foreground || destroyed || polling || pending) return;
        polling = true;
        DriveApi client = api;
        network.execute(() -> {
            try {
                JSONObject projection = client.state();
                main.post(() -> {
                    if (destroyed || api != client) return;
                    polling = false;
                    applyState(projection);
                    schedulePoll();
                });
            } catch (Exception problem) {
                main.post(() -> {
                    if (destroyed || api != client) return;
                    polling = false;
                    attempted = true;
                    online = false;
                    connectionError = message(problem, "Проверьте подключение к интернету.");
                    refreshBanner();
                    updateContent(false);
                    schedulePoll();
                });
            }
        });
    }

    private void schedulePoll() {
        main.removeCallbacks(pollTask);
        if (foreground && !destroyed)
            main.postDelayed(pollTask, !online ? 3800 : state != null && state.optBoolean("playing") ? 1000 : 4200);
    }

    private void applyState(JSONObject projection) {
        state = projection;
        voice.setRecognitionProvider(object(projection, "profile").optString("stt_provider", "auto"));
        connectedOnce = attempted = online = true;
        connectionError = "";
        refreshBanner();
        updateContent(false);
        if (foreground && voiceState != DriverVoice.State.SPEAKING && voiceState != DriverVoice.State.CAPTURING) {
            JSONArray available = array(projection, "speech");
            JSONObject latest = null;
            for (int i = 0; i < available.length(); i++) {
                JSONObject item = available.optJSONObject(i);
                if (item == null || speechIds.contains(item.optString("id"))) continue;
                if (latest != null) rememberSpeech(latest.optString("id"));
                latest = item;
            }
            speak(latest);
        }
    }

    private interface Task<T> { T run(DriveApi client) throws Exception; }
    private interface Result<T> { void finish(T result); }

    private <T> void request(Task<T> operation, Result<T> done, boolean busy) {
        if (destroyed || (busy && pending)) return;
        DriveApi client = api;
        if (busy) pending = true;
        network.execute(() -> {
            try {
                T result = operation.run(client);
                main.post(() -> {
                    if (destroyed || client != api) return;
                    if (busy) pending = false;
                    done.finish(result);
                    schedulePoll();
                });
            } catch (Exception problem) {
                main.post(() -> {
                    if (destroyed || client != api) return;
                    if (busy) pending = false;
                    notifyError(message(problem, "Не удалось выполнить запрос."));
                    schedulePoll();
                });
            }
        });
    }

    private void rememberSpeech(String id) {
        if (!id.isEmpty()) speechIds.add(id);
        if (speechIds.size() > 512) speechIds.remove(speechIds.iterator().next());
    }

    private void speak(JSONObject speech) {
        if (speech == null) return;
        String id = speech.optString("id"), text = speech.optString("text");
        if (id.isEmpty() || !speechIds.add(id)) return;
        rememberSpeech(id);
        if (sound && foreground && !text.isEmpty()) voice.speak(id, text);
    }

    private void command(String text, String target, String endedAt) {
        if (pending) {
            notifyError("Предыдущая команда ещё выполняется.");
            return;
        }
        request(client -> client.command(text, target, endedAt), result -> {
            reply = result.optString("text", "");
            notifyResult(reply);
            speak(result.optJSONObject("speech"));
            updateContent(true);
            refresh();
        }, true);
    }

    private void playback(String action, double speed) {
        if (action.equals("pause") || action.equals("restart")) voice.stopSpeaking();
        if (action.equals("restart")) {
            reply = "";
            caption = "";
            updateVoiceView();
        }
        request(client -> client.playback(action, speed), this::applyState, true);
    }

    private void build() {
        boolean systemDark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        String theme = preferences.getString("theme", "light");
        dark = "dark".equals(theme) || ("system".equals(theme) && systemDark);
        ui = new DriverUi(this, dark);
        root = ui.column();
        root.setBackgroundColor(ui.background);
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(dark ? 0 : mask, mask);
            }
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets keyboard = insets.getInsets(WindowInsets.Type.ime());
                root.setPadding(safe.left, safe.top, safe.right, Math.max(safe.bottom, keyboard.bottom));
                return insets;
            });
        } else {
            getWindow().setStatusBarColor(ui.background);
            getWindow().setNavigationBarColor(ui.background);
            getWindow().getDecorView().setSystemUiVisibility(dark ? 0 :
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        header = ui.row();
        header.setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(2));
        header.setBackgroundColor(ui.surface);
        root.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));
        banner = ui.column();
        root.addView(banner, new LinearLayout.LayoutParams(MATCH, WRAP));
        scroll = new ScrollView(this);
        scroll.setFillViewport(screen == Screen.MAP);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        body = ui.column();
        body.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(16));
        scroll.addView(body, new ScrollView.LayoutParams(MATCH, WRAP, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        scroll.addOnLayoutChangeListener((view, left, top, right, bottom, previousLeft, previousTop, previousRight, previousBottom) -> {
            int width = Math.min(right - left, ui.dp(640));
            if (width > 0 && body.getLayoutParams().width != width) {
                body.getLayoutParams().width = width;
                body.requestLayout();
            }
        });
        root.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
        footer = ui.column();
        footer.setBackgroundColor(ui.surface);
        root.addView(footer, new LinearLayout.LayoutParams(MATCH, WRAP));
        refreshHeader();
        refreshFooter();
        refreshBanner();
        signature = "";
        updateContent(true);
        root.requestApplyInsets();
    }

    private void navigate(Screen next) {
        if (next == screen) return;
        screen = next;
        refreshHeader();
        refreshFooter();
        scroll.setFillViewport(screen == Screen.MAP);
        scroll.scrollTo(0, 0);
        updateContent(true, false);
        ui.enter(body);
    }

    private void openOrder(JSONObject order) {
        orderBack = screen;
        orderId = order.optString("order_id");
        navigate(Screen.ORDER);
    }

    private void openBid(JSONObject order) {
        if (screen != Screen.ORDER) orderBack = screen;
        orderId = order.optString("order_id");
        bid = (int) Math.max(1, Math.round(order.isNull("bid") ? order.optDouble("price", 1) : order.optDouble("bid", 1)));
        navigate(Screen.BID);
    }

    private boolean isTab() {
        return screen == Screen.ORDERS || screen == Screen.ASSISTANT || screen == Screen.HISTORY || screen == Screen.SETTINGS;
    }

    private void refreshHeader() {
        header.removeAllViews();
        if (!isTab()) header.addView(ui.iconButton("back", "Назад", this::back));
        String title;
        switch (screen) {
            case MAP: title = "Карта"; break;
            case ASSISTANT: title = "Помощник"; break;
            case HISTORY: title = "Итоги смены"; break;
            case SETTINGS: title = "Настройки"; break;
            case ORDER: title = "Детали заказа"; break;
            case BID: title = "Ставка"; break;
            case ALERTS: title = "Уведомления"; break;
            case FILTERS: title = "Фильтры"; break;
            case VOICE: title = "Голос и язык"; break;
            case SHIFT: title = "Симулятор"; break;
            default: title = "Лента заказов";
        }
        TextView heading = ui.text(title, 29, ui.text, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        LinearLayout.LayoutParams fill = new LinearLayout.LayoutParams(0, WRAP, 1);
        fill.leftMargin = ui.dp(isTab() ? 0 : 9);
        header.addView(heading, fill);
        if (screen == Screen.ORDERS)
            header.addView(ui.iconButton("bell", "Уведомления", () -> navigate(Screen.ALERTS)));
        else if (screen == Screen.ASSISTANT)
            header.addView(ui.iconButton("settings", "Голос и язык", () -> navigate(Screen.VOICE)));
    }

    private void refreshFooter() {
        footer.removeAllViews();
        captionRow = ui.column();
        captionRow.setBackground(ui.shape(ui.soft, 16, true));
        ui.pad(captionRow, 12);
        captionRow.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        captionLabel = ui.text("", 12, ui.accentInk, true);
        captionValue = ui.text("", 16, ui.text, true);
        ui.add(captionRow, captionLabel, 0);
        ui.add(captionRow, captionValue, 3);
        LinearLayout.LayoutParams captionSpace = new LinearLayout.LayoutParams(MATCH, WRAP);
        captionSpace.setMargins(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(4));
        footer.addView(captionRow, captionSpace);

        LinearLayout mic = ui.row();
        mic.setGravity(Gravity.CENTER);
        mic.setMinimumHeight(ui.dp(screen == Screen.ASSISTANT ? 62 : 50));
        micIcon = ui.icon("mic", screen == Screen.ASSISTANT ? ui.accentText : ui.accentInk);
        mic.addView(micIcon, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
        micLabel = ui.text("", 16, screen == Screen.ASSISTANT ? ui.accentText : ui.accentInk, true);
        LinearLayout.LayoutParams micText = new LinearLayout.LayoutParams(WRAP, WRAP);
        micText.leftMargin = ui.dp(8);
        mic.addView(micLabel, micText);
        ui.tappable(mic, screen == Screen.ASSISTANT ? ui.accent : ui.soft, 16, false, this::toggleMic);
        LinearLayout.LayoutParams micSpace = new LinearLayout.LayoutParams(MATCH, WRAP);
        micSpace.setMargins(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(5));
        micButton = mic;
        footer.addView(micButton, micSpace);

        if (isTab()) {
            ui.separator(footer, 3);
            LinearLayout tabs = ui.row();
            tabs.setPadding(ui.dp(6), ui.dp(3), ui.dp(6), ui.dp(4));
            addTab(tabs, Screen.ORDERS, "Заказы", "list");
            addTab(tabs, Screen.ASSISTANT, "Помощник", "mic");
            addTab(tabs, Screen.HISTORY, "Итоги", "clock");
            addTab(tabs, Screen.SETTINGS, "Ещё", "menu");
            footer.addView(tabs, new LinearLayout.LayoutParams(MATCH, WRAP));
        }
        updateVoiceView();
    }

    private void addTab(LinearLayout tabs, Screen destination, String label, String icon) {
        boolean active = screen == destination;
        LinearLayout tab = ui.column();
        tab.setGravity(Gravity.CENTER);
        tab.setContentDescription(label);
        tab.setSelected(active);
        ui.tappable(tab, Color.TRANSPARENT, 11, false, () -> navigate(destination));
        LinearLayout mark = ui.row();
        mark.setGravity(Gravity.CENTER);
        if (active) mark.setBackground(ui.shape(ui.soft, 11, false));
        mark.addView(ui.icon(icon, active ? ui.accentInk : ui.muted), new LinearLayout.LayoutParams(ui.dp(21), ui.dp(21)));
        tab.addView(mark, new LinearLayout.LayoutParams(ui.dp(51), ui.dp(29)));
        TextView name = ui.text(label, 11, active ? ui.accentInk : ui.muted, active);
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tab.addView(name, new LinearLayout.LayoutParams(WRAP, WRAP));
        tabs.addView(tab, new LinearLayout.LayoutParams(0, ui.dp(52), 1));
    }

    private void refreshBanner() {
        banner.removeAllViews();
        if (online || !attempted) return;
        LinearLayout line = ui.row();
        line.setPadding(ui.dp(16), ui.dp(4), ui.dp(10), ui.dp(5));
        TextView message = ui.text(connectedOnce ? "Связь потеряна" : "Нет связи с сервером", 14, ui.danger, true);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        line.addView(message, new LinearLayout.LayoutParams(0, WRAP, 1));
        line.addView(ui.button("Повторить", false, this::refresh));
        banner.addView(line);
    }

    private String contentSignature() {
        if (state == null) return screen + "|" + attempted + "|" + connectionError;
        JSONObject selected = currentOrder();
        switch (screen) {
            case ORDERS: return screen + "|" + state.optBoolean("playing") + "|" + (state.optDouble("progress", 0) >= 1)
                    + "|" + array(state, "orders") + "|" + array(state, "notifications").length()
                    + "|" + object(state, "stats").optDouble("earnings", 0)
                    + "|" + object(state, "recommendation").optString("order_id");
            case ASSISTANT: return screen + "|" + object(state, "recommendation").toString() + "|" + reply;
            case MAP: return screen + "|" + array(state, "demand").toString() + mapOrder() + "|" + state.optString("zone");
            case ORDER: return screen + "|" + orderId + "|" + selected;
            case BID: return screen + "|" + orderId + "|" + (selected == null ? "gone" : selected.optString("decision"));
            case ALERTS: return screen + "|" + array(state, "notifications");
            case HISTORY: return screen + "|" + object(state, "stats") + array(state, "history");
            case SHIFT: return screen + "|" + object(state, "shift") + state.optBoolean("playing") + state.optDouble("speed");
            case FILTERS:
            case SETTINGS:
            case VOICE: return screen.name();
            default: return screen.name();
        }
    }

    private void updateContent(boolean force) { updateContent(force, true); }

    private void updateContent(boolean force, boolean preserveScroll) {
        String next = contentSignature();
        if (!force && signature.equals(next)) {
            if (shiftClock != null && state != null)
                shiftClock.setText(screen == Screen.ORDERS ? feedClock() : shiftTime());
            if (screen == Screen.ORDERS && map != null) map.setProjection(state, state.optJSONObject("recommendation"));
            return;
        }
        signature = next;
        if (screen == Screen.MAP && map != null && map.getParent() == body && state != null && !force) {
            map.setProjection(state, mapOrder());
            updateDemand();
            return;
        }
        int y = preserveScroll ? scroll.getScrollY() : 0;
        if (map != null) { map.close(); map = null; }
        shiftClock = null;
        body.removeAllViews();
        if (state == null && screen != Screen.SETTINGS) {
            placeholder(attempted ? "Не удалось открыть смену" : "Открываем смену…", connectionError);
            if (attempted) ui.add(body, ui.button("Изменить адрес сервера", false, this::serverDialog), 14);
        } else {
            switch (screen) {
                case ORDERS: showFeed(); break;
                case MAP: showMap(); break;
                case ASSISTANT: showAssistant(); break;
                case ORDER: showOrder(); break;
                case BID: showBid(); break;
                case ALERTS: showAlerts(); break;
                case HISTORY: showHistory(); break;
                case SETTINGS: showSettings(); break;
                case FILTERS: showFilters(); break;
                case VOICE: showVoice(); break;
                case SHIFT: showShift(); break;
            }
        }
        if (y > 0) scroll.post(() -> scroll.scrollTo(0, y));
    }

    private void showFeed() {
        boolean playing = state.optBoolean("playing"), finished = state.optDouble("progress", 0) >= 1;
        LinearLayout shift = ui.row();
        shift.setPadding(ui.dp(12), ui.dp(6), ui.dp(6), ui.dp(6));
        shift.setBackground(ui.shape(ui.surface, 16, false));
        LinearLayout totals = ui.column();
        shiftClock = ui.text(feedClock(), 12, ui.muted, false);
        ui.add(totals, shiftClock, 0);
        JSONObject stats = object(state, "stats");
        ui.add(totals, ui.text(stats.isNull("earnings") ? "Итоги смены" : money(stats, "earnings"), 19, ui.text, true), 3);
        ui.tappable(totals, Color.TRANSPARENT, 11, false, () -> navigate(Screen.HISTORY));
        shift.addView(totals, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView toggle = ui.button(finished ? "Завершена" : playing ? "На линии" : "На паузе", playing,
                () -> { if (finished) navigate(Screen.SHIFT); else playback(playing ? "pause" : "play", 1); });
        toggle.setTextSize(13);
        toggle.setContentDescription(finished ? "Смена завершена. Открыть симулятор" : playing ? "На линии. Поставить на паузу" : "На паузе. Запустить смену");
        shift.addView(toggle);
        ui.add(body, shift, 0);
        setupMap(true, state.optJSONObject("recommendation"));

        JSONArray orders = array(state, "orders");
        LinearLayout heading = ui.row();
        heading.addView(ui.text("В ленте  " + orders.length(), 19, ui.text, true), new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView filters = ui.button("Фильтры", false, () -> navigate(Screen.FILTERS));
        filters.setTextSize(13);
        heading.addView(filters);
        ui.add(body, heading, 5);
        if (orders.length() == 0) placeholder("Заказов пока нет", playing || finished ? "" : "Запустите смену.");
        for (int i = 0; i < orders.length(); i++) {
            JSONObject order = orders.optJSONObject(i);
            if (order == null) continue;
            addTicket(order, i > 0, () -> openOrder(order));
        }
    }

    private String feedClock() {
        return (object(state, "shift").optBoolean("demo") ? "Демо-смена" : "Смена") + " · " + time(state.optString("now"));
    }

    private void addTicket(JSONObject order, boolean separate, Runnable select) {
        LinearLayout ticket = panel(ui.surface);
        LinearLayout price = ui.row();
        TextView total = ui.text(money(order, "price"), 31, ui.text, true);
        price.addView(total, new LinearLayout.LayoutParams(0, WRAP, 1));
        String decision = order.optString("decision", "");
        boolean recommended = order.optString("order_id").equals(object(state, "recommendation").optString("order_id"));
        if ("bid".equals(decision) || "skip".equals(decision) || recommended) {
            String badge = "bid".equals(decision) ? "Ставка записана" : "skip".equals(decision) ? "Пропущен" : "Рекомендуем";
            TextView label = ui.text(badge, 11, ui.accentInk, true);
            label.setPadding(ui.dp(8), ui.dp(5), ui.dp(8), ui.dp(5));
            label.setBackground(ui.shape(ui.soft, 7, false));
            price.addView(label);
        }
        ui.add(ticket, price, 0);
        addStops(ticket, order);
        addMetrics(ticket, order);
        if (!order.optBoolean("eligible", true)) {
            String reason = array(order, "reasons").optString(0, "");
            if (!reason.isEmpty()) ui.add(ticket, ui.text(reason, 13, ui.muted, false), 5);
        }
        if (screen == Screen.ASSISTANT) ui.tappable(ticket, ui.surface, 18, true, select);
        else {
            LinearLayout actions = ui.row();
            if (!"bid".equals(decision) && !"skip".equals(decision)) {
                addWeighted(actions, ui.button("Принять", true, () -> command("Бери", order.optString("order_id"), null)), 0);
                View details = ui.iconButton("next", "Детали заказа " + order.optString("order_id"), select);
                LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48));
                space.leftMargin = ui.dp(8);
                actions.addView(details, space);
            } else addWeighted(actions, ui.button("Детали заказа", false, select), 0);
            ui.add(ticket, actions, 10);
        }
        ui.add(body, ticket, separate ? 10 : 7);
    }

    private void addMetrics(LinearLayout host, JSONObject order) {
        LinearLayout metrics = ui.row();
        ui.separator(host, 9);
        addMetric(metrics, order.isNull("pickup_m") ? "—" : kilometers(order.optDouble("pickup_m")), "до подачи");
        addMetric(metrics, order.isNull("trip_duration_s") ? "—" : Math.max(1, Math.round(order.optDouble("trip_duration_s") / 60)) + " мин", "в пути");
        addMetric(metrics, order.isNull("trip_distance_m") ? "—" : kilometers(order.optDouble("trip_distance_m")), "маршрут");
        ui.add(host, metrics, 8);
    }

    private void addMetric(LinearLayout row, String value, String label) {
        LinearLayout metric = ui.column();
        metric.setGravity(Gravity.CENTER);
        metric.addView(ui.text(value, 14, ui.text, true), new LinearLayout.LayoutParams(WRAP, WRAP));
        metric.addView(ui.text(label, 11, ui.muted, false), new LinearLayout.LayoutParams(WRAP, WRAP));
        row.addView(metric, new LinearLayout.LayoutParams(0, WRAP, 1));
    }

    private void addStops(LinearLayout host, JSONObject order) {
        addStop(host, zone(order.optString("from_zone", "")), ui.accentInk, 7);
        addStop(host, zone(order.optString("to_zone", "")), ui.muted, 4);
    }

    private void addStop(LinearLayout host, String label, int color, int margin) {
        LinearLayout stop = ui.row();
        View dot = new View(this);
        dot.setBackground(ui.shape(color, 20, false));
        LinearLayout.LayoutParams marker = new LinearLayout.LayoutParams(ui.dp(7), ui.dp(7));
        marker.rightMargin = ui.dp(10);
        stop.addView(dot, marker);
        stop.addView(ui.text(label, 16, ui.text, false));
        ui.add(host, stop, margin);
    }

    private void setupMap(boolean compact, JSONObject order) {
        map = new NativeDriverMap(this, dark, compact);
        map.setProjection(state, order);
        map.setLocateAction(this::requestLocation);
        map.setOpenAction(() -> {
            mapOrderId = order == null ? null : order.optString("order_id", null);
            navigate(Screen.MAP);
        });
        if (lastLocation != null) map.setLocation(lastLocation.getLatitude(), lastLocation.getLongitude());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, ui.dp(compact ? 146 : 418));
        lp.topMargin = ui.dp(compact ? 10 : 0);
        body.addView(map, lp);
    }

    private void showMap() {
        setupMap(false, mapOrder());
        if (object(state, "shift").optBoolean("demo")) map.showOrderRoute();
        mapDemand = ui.column();
        ui.add(body, mapDemand, 15);
        updateDemand();
    }

    private void updateDemand() {
        mapDemand.removeAllViews();
        JSONArray demand = array(state, "demand");
        if (demand.length() > 0) {
            ui.add(mapDemand, ui.text("Спрос по зонам", 22, ui.text, true), 0);
            for (int i = 0; i < Math.min(6, demand.length()); i++) {
                JSONObject row = demand.optJSONObject(i);
                if (row != null)
                    ui.add(mapDemand, settingRow(zone(row.optString("zone")),
                            row.isNull("orders") ? "—" : row.optInt("orders") + " заказов", null), 7);
            }
        }
    }

    private void showAssistant() {
        JSONObject recommendation = state.optJSONObject("recommendation");
        if (!reply.isEmpty()) {
            LinearLayout answer = panel(ui.soft);
            LinearLayout line = ui.row();
            line.addView(ui.icon("wave", ui.text), new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
            LinearLayout.LayoutParams words = new LinearLayout.LayoutParams(0, WRAP, 1);
            words.leftMargin = ui.dp(10);
            line.addView(ui.text(reply, 17, ui.text, true), words);
            answer.addView(line);
            ui.add(body, answer, 0);
        }
        if (recommendation == null) {
            if (reply.isEmpty()) placeholder("Спросите о заказах", "Например, «Где больше заказов?»");
        } else {
            heading("Совет по заказу", reply.isEmpty() ? 0 : 15);
            addTicket(recommendation, false, () -> openOrder(recommendation));
            String reason = array(recommendation, "reasons").optString(0, "");
            if (!reason.isEmpty()) ui.add(body, ui.text(reason, 14, ui.muted, false), 4);
            LinearLayout actions = ui.row();
            addWeighted(actions, ui.button("Бери", true, () -> command("Бери", recommendation.optString("order_id"), null)), 0);
            addWeighted(actions, ui.button("Пропусти", false, () -> command("Пропусти", recommendation.optString("order_id"), null)), 8);
            ui.add(body, actions, 15);
            ui.add(body, ui.button("Своя цена", false, () -> openBid(recommendation)), 8);
        }
    }

    private void showOrder() {
        JSONObject order = currentOrder();
        if (order == null) { placeholder("Заказ ушёл из ленты", ""); return; }
        ui.add(body, ui.text(money(order, "price"), 46, ui.text, true), 0);
        ui.add(body, ui.text("Цена пассажира", 14, ui.muted, false), 5);
        addStops(body, order);
        ui.add(body, ui.text(tripText(order), 14, ui.muted, false), 9);
        setupMap(true, order);
        JSONArray reasons = array(order, "reasons");
        if (reasons.length() > 0) ui.add(body, ui.text(reasons.optString(0), 14, ui.muted, false), 12);
        if ("bid".equals(order.optString("decision")) || "skip".equals(order.optString("decision"))) return;
        ui.add(body, ui.button("Принять за " + money(order, "price"), true, () -> command("Бери", orderId, null)), 16);
        ui.add(body, ui.button("Своя цена", false, () -> openBid(order)), 8);
    }

    private void showBid() {
        JSONObject order = currentOrder();
        if (order == null) { placeholder("Заказ ушёл из ленты", ""); return; }
        setting("Цена для пассажира", money(order, "price"), null);
        if (!order.isNull("bid")) {
            LinearLayout advice = panel(ui.soft);
            ui.add(advice, ui.text("Рекомендуемая ставка", 13, ui.accentInk, true), 0);
            ui.add(advice, ui.text(money(order, "bid"), 24, ui.text, true), 4);
            ui.add(body, advice, 10);
        }
        if ("bid".equals(order.optString("decision"))) {
            ui.add(body, ui.text("Ставка записана", 17, ui.text, true), 25);
            return;
        }
        if ("skip".equals(order.optString("decision"))) { placeholder("Заказ пропущен", ""); return; }
        if (bid < 1) bid = (int) Math.max(1, order.optDouble("bid", order.optDouble("price", 1)));
        int min = 1;
        int max = (int) Math.min(100_000, Math.max(1000L, Math.max((long) bid, order.optLong("price", 500)) * 2));
        SeekBar range = new SeekBar(this);
        range.setMax(max);
        range.setMin(min);
        range.setProgress(bid);
        range.setContentDescription("Выбрать сумму ставки");
        range.setProgressTintList(ColorStateList.valueOf(ui.accentInk));
        range.setThumbTintList(ColorStateList.valueOf(ui.text));
        LinearLayout steps = ui.row();
        TextView amount = ui.text(money(bid), 35, ui.text, true);
        amount.setGravity(Gravity.CENTER);
        amount.setContentDescription("Сумма ставки " + money(bid));
        TextView lower = ui.button("−", false, () -> range.setProgress(Math.max(min, bid - 10)));
        lower.setContentDescription("Уменьшить ставку");
        TextView higher = ui.button("+", false, () -> range.setProgress(Math.min(max, bid + 10)));
        higher.setContentDescription("Увеличить ставку");
        TextView submit = ui.button("Сделать ставку " + money(bid), true, () -> command("Ставь " + bid, orderId, null));
        steps.addView(lower, new LinearLayout.LayoutParams(ui.dp(52), WRAP));
        steps.addView(amount, new LinearLayout.LayoutParams(0, WRAP, 1));
        steps.addView(higher, new LinearLayout.LayoutParams(ui.dp(52), WRAP));
        range.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar view, int progress, boolean user) {
                bid = progress;
                amount.setText(money(bid));
                amount.setContentDescription("Сумма ставки " + money(bid));
                submit.setText("Сделать ставку " + money(bid));
            }
            @Override public void onStartTrackingTouch(SeekBar view) {}
            @Override public void onStopTrackingTouch(SeekBar view) {}
        });
        LinearLayout editor = panel(ui.surface);
        ui.add(editor, ui.text("Ваша ставка", 18, ui.text, true), 0);
        ui.add(editor, steps, 13);
        ui.add(editor, range, 5);
        LinearLayout bounds = ui.row();
        bounds.addView(ui.text(money(min), 12, ui.muted, false), new LinearLayout.LayoutParams(0, WRAP, 1));
        bounds.addView(ui.text(money(max), 12, ui.muted, false));
        ui.add(editor, bounds, 0);
        ui.add(body, editor, 12);
        LinearLayout details = panel(ui.surface);
        ui.add(details, ui.text("Детали заказа", 18, ui.text, true), 0);
        addStops(details, order);
        addMetrics(details, order);
        ui.add(body, details, 12);
        ui.add(body, submit, 13);
    }

    private void showAlerts() {
        JSONArray alerts = array(state, "notifications");
        if (alerts.length() == 0) placeholder("Уведомлений пока нет", "");
        for (int i = 0; i < alerts.length(); i++) {
            JSONObject order = alerts.optJSONObject(i);
            if (order != null) addTicket(order, i > 0, () -> openOrder(order));
        }
    }

    private void showHistory() {
        JSONObject stat = object(state, "stats");
        LinearLayout totals = panel(ui.soft);
        ui.add(totals, ui.text(money(stat, "earnings"), 38, ui.text, true), 0);
        ui.add(totals, ui.text("Поездок " + stat.optInt("completed"), 15, ui.text, false), 5);
        ui.add(body, totals, 0);
        ui.add(body, ui.button("Скачать log.csv", false, this::saveLog), 12);
        JSONArray history = array(state, "history");
        if (history.length() == 0) placeholder("Событий пока нет", "");
        for (int i = history.length() - 1; i >= 0; i--) {
            JSONObject entry = history.optJSONObject(i);
            if (entry == null || entry.optString("text").isEmpty()) continue;
            ui.separator(body, 12);
            String source = "driver".equals(entry.optString("speaker")) ? "Водитель" : "Помощник";
            ui.add(body, ui.text(source + "  ·  " + time(entry.optString("ts")), 12, ui.muted, true), 9);
            ui.add(body, ui.text(entry.optString("text"), 15, ui.text, false), 4);
        }
    }

    private void showSettings() {
        heading("Заказы", 0);
        setting("Фильтры", "", () -> navigate(Screen.FILTERS));
        setting("Уведомления", "", () -> navigate(Screen.ALERTS));
        heading("Помощник", 20);
        setting("Голос и язык", "Русский", () -> navigate(Screen.VOICE));
        heading("Смена", 20);
        setting("Карта спроса", "", () -> { mapOrderId = null; navigate(Screen.MAP); });
        setting("Симулятор", "", () -> navigate(Screen.SHIFT));
        heading("Приложение", 20);
        String theme = preferences.getString("theme", "light");
        setting("Оформление", "system".equals(theme) ? "Как в системе" : dark ? "Тёмное" : "Светлое", this::themeDialog);
        setting("Сервер", "", this::serverDialog);
    }

    private void showFilters() {
        JSONObject profile = object(state, "profile");
        EditText min = field("Минимальная цена, ₽", profile.isNull("min_fare") ? "" : profile.optString("min_fare"), InputType.TYPE_CLASS_NUMBER);
        EditText max = field("Максимальная подача, км", profile.isNull("max_pickup_km") ? "" : profile.optString("max_pickup_km"),
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText cost = field("Расходы на километр, ₽", profile.optString("cost_per_km", ""), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        JSONArray exclusions = array(profile, "excluded_zones");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < exclusions.length(); i++) {
            if (i > 0) text.append(", ");
            text.append(exclusions.optString(i));
        }
        EditText zones = field("Исключённые зоны", text.toString(), InputType.TYPE_CLASS_TEXT);
        ui.add(body, ui.button("Сохранить", true, () -> {
            try {
                JSONObject patch = new JSONObject();
                patch.put("min_fare", numeric(min, 0));
                patch.put("max_pickup_km", max.getText().toString().trim().isEmpty() ? JSONObject.NULL : numeric(max, 0));
                patch.put("cost_per_km", numeric(cost, profile.optDouble("cost_per_km", 0)));
                JSONArray excluded = new JSONArray();
                for (String zone : zones.getText().toString().split("[,\\s]+")) if (!zone.isEmpty()) excluded.put(zone);
                patch.put("excluded_zones", excluded);
                request(client -> client.profile(patch), projection -> {
                    hideKeyboard();
                    applyState(projection);
                    navigate(Screen.SETTINGS);
                }, true);
            } catch (JSONException | NumberFormatException invalid) { notifyError("Проверьте цену, расстояние и расходы."); }
        }), 18);
    }

    private void showVoice() {
        setting("Язык", "Русский", null);
        setting("Озвучивать ответы", sound ? "Да" : "Нет", () -> {
            sound = !sound;
            preferences.edit().putBoolean("sound", sound).apply();
            if (!sound) voice.stopSpeaking();
            updateContent(true);
        });
        setting("Доступ к микрофону", checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                ? "Разрешён" : "Проверить", this::toggleMic);
        JSONObject diag = object(state, "diagnostics");
        if (array(diag, "stt").length() == 0) ui.add(body, ui.text("Сервер распознавания недоступен.", 14, ui.muted, false), 12);
        setting("Модель помощника", "Проверить", () -> request(DriveApi::model, status -> {
            String model = status.optString("model", "");
            notifyResult("ready".equals(status.optString("status")) && !model.isEmpty() ? model : "Доступны стандартные команды.");
        }, false));
    }

    private void showShift() {
        JSONObject shift = object(state, "shift");
        heading(shift.optString("dataset_name", "Смена"), 0);
        ui.add(body, ui.text("Смена № " + shift.optString("shift_id", "—"), 15, ui.muted, false), 6);
        shiftClock = ui.text(shiftTime(), 39, ui.text, true);
        ui.add(body, shiftClock, 10);
        boolean playing = state.optBoolean("playing");
        ui.add(body, ui.button(playing ? "Пауза" : "Запустить смену", true, () -> playback(playing ? "pause" : "play", 1)), 16);
        ui.add(body, ui.button("Начать заново", false, () -> playback("restart", 1)), 8);
        setting("Скорость", state.optDouble("speed", 1) + "×", this::speedDialog);
        setting("Выбрать смену", "", this::shiftDialog);
        if (shift.optBoolean("demo") && "102".equals(shift.optString("shift_id")))
            setting("Как проверить демосмену", "", this::showDemoHelp);
        if (!object(state, "diagnostics").optBoolean("demo_only", true)) setting("Импортировать ZIP", "", this::pickArchive);
    }

    private void showDemoHelp() {
        dialog().setTitle("Как проверить демосмену")
                .setMessage("1. Пока смена на паузе, откройте уведомление и карту заказа за 540 ₽.\n\n"
                        + "2. Включите микрофон. Спросите «Где больше заказов?», затем скажите «Бери». Проверьте субтитры и звук.\n\n"
                        + "3. В ленте откройте заказ за 340 ₽ и предложите свою цену. Задайте фильтр «от 400 рублей и до 3 км».\n\n"
                        + "4. Запустите смену. В «Итогах» проверьте завершённую поездку и скачайте log.csv.")
                .setPositiveButton("Закрыть", null).show();
    }

    private String shiftTime() {
        String value = state.optString("now");
        return value.length() >= 19 ? value.substring(11, 19) : time(value);
    }

    private void toggleMic() {
        if (voiceState == DriverVoice.State.SPEAKING) {
            voice.stopSpeaking();
            if (voice.isListening()) return;
        } else if (voice.isListening() || voiceState == DriverVoice.State.STARTING) {
            voice.stop();
            if ("Слушаю".equals(captionTitle)) caption = "";
            updateVoiceView();
            return;
        }
        if (state == null) { onVoiceError("Дождитесь подключения к смене."); return; }
        if (array(object(state, "diagnostics"), "stt").length() == 0) {
            onVoiceError("Распознавание на сервере недоступно.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION);
        } else voice.start();
    }

    @Override public void onVoiceState(DriverVoice.State stage) {
        voiceState = stage;
        if (stage == DriverVoice.State.STARTING || stage == DriverVoice.State.CAPTURING) caption = captionTitle = "";
        updateVoiceView();
    }

    @Override public void onTranscript(String text, String endedAt) {
        if (!foreground || destroyed) return;
        captionTitle = "Распознано";
        caption = text;
        updateVoiceView();
        String target = screen == Screen.ORDER || screen == Screen.BID ? orderId : null;
        command(text, target, endedAt);
    }

    @Override public void onVoiceError(String message) {
        if (destroyed) return;
        captionTitle = "Помощник";
        caption = message;
        updateVoiceView();
    }

    private void updateVoiceView() {
        if (captionRow == null || micButton == null) return;
        boolean showMic = screen == Screen.BID || screen == Screen.ASSISTANT || screen == Screen.VOICE ||
                voiceState != DriverVoice.State.IDLE;
        micButton.setVisibility(showMic ? View.VISIBLE : View.GONE);
        if (showMic) {
            String button;
            switch (voiceState) {
                case STARTING: button = "Подключаю микрофон…"; break;
                case LISTENING: button = "Микрофон включён"; break;
                case CAPTURING: button = "Слышу вас"; break;
                case TRANSCRIBING: button = "Распознаю команду…"; break;
                case SPEAKING: button = "Помощник отвечает"; break;
                default: button = screen == Screen.BID ? "Скажите сумму ставки" : "Голосовой помощник";
            }
            micLabel.setText(button);
            boolean active = voiceState != DriverVoice.State.IDLE;
            if (micButton.isSelected() != active) {
                micButton.setSelected(active);
                ui.enter(micIcon);
            }
            micButton.setContentDescription(voiceState == DriverVoice.State.SPEAKING ? "Прервать ответ" :
                    voiceState != DriverVoice.State.IDLE ? "Выключить микрофон. " + button : "Включить микрофон");
        }
        String label = captionTitle, text = caption;
        if (text.isEmpty()) {
            label = "Субтитры";
            switch (voiceState) {
                case LISTENING: text = "Слушаю…"; break;
                case CAPTURING: text = "Слышу вас…"; break;
                case TRANSCRIBING: text = "Распознаю речь…"; break;
                default: text = "";
            }
        }
        captionRow.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        captionLabel.setText(label);
        captionValue.setText(text);
    }

    private void requestLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, GPS_PERMISSION);
            return;
        }
        if (locating) return;
        locationManager = getSystemService(LocationManager.class);
        if (locationManager == null) { notifyError("Геолокация недоступна."); return; }
        boolean precise = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        try {
            String provider = precise && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    ? LocationManager.GPS_PROVIDER : LocationManager.NETWORK_PROVIDER;
            if (!locationManager.isProviderEnabled(provider)) { notifyError("Включите геолокацию в настройках Android."); return; }
            Location cached = locationManager.getLastKnownLocation(provider);
            if (cached != null && System.currentTimeMillis() - cached.getTime() < 45_000) receiveLocation(cached);
            else {
                locating = true;
                locationManager.requestSingleUpdate(provider, locationListener, Looper.getMainLooper());
                main.postDelayed(() -> {
                    if (locating) { cancelLocation(); notifyError("Не удалось определить местоположение."); }
                }, 14_000);
            }
        } catch (IllegalArgumentException | SecurityException problem) {
            cancelLocation();
            notifyError("Геолокация недоступна.");
        }
    }

    private void receiveLocation(Location location) {
        cancelLocation();
        lastLocation = location;
        if (map != null) map.setLocation(location.getLatitude(), location.getLongitude());
    }

    private void cancelLocation() {
        if (locating && locationManager != null) locationManager.removeUpdates(locationListener);
        locating = false;
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code == MIC_PERMISSION) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                if (foreground) voice.start();
                else resumeMic = true;
            }
            else {
                onVoiceError("Разрешите доступ к микрофону в настройках Android.");
                if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO))
                    dialog().setTitle("Доступ к микрофону")
                            .setMessage("Разрешите микрофон в настройках Drive Copilot.")
                            .setNegativeButton("Позже", null)
                            .setPositiveButton("Настройки", (d, w) -> startActivity(new Intent(
                                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))))
                            .show();
            }
        } else if (code == GPS_PERMISSION) {
            if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) requestLocation();
            else notifyError("Разрешите геолокацию, чтобы увидеть себя на карте.");
        }
    }

    private void saveLog() {
        Intent document = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/csv").putExtra(Intent.EXTRA_TITLE, "log.csv");
        startActivityForResult(document, SAVE_LOG);
    }

    private void pickArchive() {
        Intent document = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed"});
        startActivityForResult(document, PICK_ARCHIVE);
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        Uri uri = result == RESULT_OK && data != null ? data.getData() : null;
        if (uri == null) return;
        if (code == SAVE_LOG) request(client -> {
            byte[] log = client.exportLog();
            try (OutputStream stream = getContentResolver().openOutputStream(uri, "w")) {
                if (stream == null) throw new java.io.IOException("Не удалось открыть файл.");
                stream.write(log);
            }
            return log.length;
        }, bytes -> notifyResult("Журнал сохранён"), true);
        else if (code == PICK_ARCHIVE) {
            String fileName = "смена.zip";
            try (android.database.Cursor cursor = getContentResolver().query(uri,
                    new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) fileName = cursor.getString(0);
            } catch (RuntimeException ignored) {}
            final String archiveName = fileName;
            notifyResult("Импортируем смену…");
            request(client -> {
                try (InputStream stream = getContentResolver().openInputStream(uri)) {
                    if (stream == null) throw new java.io.IOException("Не удалось открыть архив.");
                    return client.importArchive(stream, archiveName);
                }
            }, imported -> showShifts(array(imported, "shifts")), true);
        }
    }

    private void speedDialog() {
        double[] values = {1, 2, 4, 8, 16};
        String[] labels = {"1×", "2×", "4×", "8×", "16×"};
        int selected = -1;
        for (int i = 0; i < values.length; i++) if (state.optDouble("speed", 1) == values[i]) selected = i;
        dialog().setTitle("Скорость смены").setSingleChoiceItems(labels, selected, (d, i) -> {
            d.dismiss();
            playback("speed", values[i]);
        }).setNegativeButton("Закрыть", null).show();
    }

    private void shiftDialog() { request(DriveApi::shifts, this::showShifts, false); }

    private void showShifts(JSONArray available) {
        if (available.length() == 0) { notifyError("Доступных смен пока нет."); return; }
        String[] names = new String[available.length()];
        for (int i = 0; i < names.length; i++) {
            JSONObject item = available.optJSONObject(i);
            names[i] = item == null ? "Смена" : item.optString("dataset_name", "Смена") + " · " + item.optString("shift_id");
        }
        dialog().setTitle("Выберите смену").setItems(names, (d, i) -> {
            JSONObject selected = available.optJSONObject(i);
            if (selected == null) return;
            request(client -> client.shift(selected.optString("dataset"), selected.optString("shift_id")), changed -> {
                reply = caption = captionTitle = "";
                voice.stopSpeaking();
                applyState(changed);
                updateVoiceView();
                navigate(Screen.ORDERS);
            }, true);
        }).setNegativeButton("Закрыть", null).show();
    }

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this, dark ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert);
    }

    private void themeDialog() {
        String[] themes = {"Как в системе", "Светлое", "Тёмное"}, keys = {"system", "light", "dark"};
        dialog().setTitle("Оформление").setSingleChoiceItems(themes,
                Arrays.asList(keys).indexOf(preferences.getString("theme", "light")), (dialog, which) -> {
            preferences.edit().putString("theme", keys[which]).apply();
            dialog.dismiss();
            build();
        }).setNegativeButton("Закрыть", null).show();
    }

    private void serverDialog() {
        EditText url = new EditText(this);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setSingleLine(true);
        url.setText(api.baseUrl());
        LinearLayout layout = ui.column();
        ui.pad(layout, 18);
        ui.add(layout, url, 0);
        AlertDialog dialog = dialog().setTitle("Адрес сервера").setView(layout)
                .setNegativeButton("Отмена", null).setPositiveButton("Подключиться", null).create();
        dialog.setOnShowListener(event -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            try {
                String address = new DriveApi(url.getText().toString().trim()).baseUrl();
                preferences.edit().putString("server", address).apply();
                dialog.dismiss();
                navigate(Screen.ORDERS);
                openServer(address);
            } catch (IllegalArgumentException invalid) { url.setError("Введите корректный HTTPS-адрес."); }
        }));
        dialog.show();
    }

    private void notifyResult(String value) {
        if (!value.isEmpty() && foreground) android.widget.Toast.makeText(this, value, android.widget.Toast.LENGTH_SHORT).show();
    }

    private void notifyError(String value) {
        if (!value.isEmpty() && foreground) android.widget.Toast.makeText(this, value, android.widget.Toast.LENGTH_LONG).show();
    }

    private void hideKeyboard() {
        View field = getCurrentFocus();
        if (field != null) getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(field.getWindowToken(), 0);
    }

    private void back() {
        switch (screen) {
            case BID: navigate(Screen.ORDER); break;
            case ORDER: navigate(orderBack); break;
            case FILTERS:
            case VOICE:
            case SHIFT: navigate(Screen.SETTINGS); break;
            case ORDERS: super.onBackPressed(); break;
            default: navigate(Screen.ORDERS);
        }
    }

    @Override public void onBackPressed() { back(); }

    private void heading(String title, int top) { ui.add(body, ui.text(title, 22, ui.text, true), top); }

    private LinearLayout panel(int color) {
        LinearLayout box = ui.column();
        ui.pad(box, 15);
        box.setBackground(ui.shape(color, 18, dark));
        return box;
    }

    private void placeholder(String title, String detail) {
        heading(title, 14);
        if (!detail.isEmpty()) ui.add(body, ui.text(detail, 15, ui.muted, false), 8);
    }

    private void setting(String label, String value, Runnable click) {
        ui.add(body, settingRow(label, value, click), 7);
    }

    private View settingRow(String label, String value, Runnable click) {
        LinearLayout line = ui.row();
        line.setMinimumHeight(ui.dp(54));
        line.setPadding(ui.dp(11), ui.dp(6), ui.dp(9), ui.dp(6));
        line.addView(ui.text(label, 16, ui.text, true), new LinearLayout.LayoutParams(0, WRAP, 1));
        if (!value.isEmpty()) line.addView(ui.text(value, 14, ui.muted, false));
        if (click != null) {
            line.addView(ui.icon("next", ui.muted), new LinearLayout.LayoutParams(ui.dp(21), ui.dp(21)));
            ui.tappable(line, ui.surface, 10, true, click);
        } else line.setBackground(ui.shape(ui.surface, 10, true));
        return line;
    }

    private EditText field(String label, String value, int inputType) {
        TextView title = ui.text(label, 14, ui.muted, true);
        ui.add(body, title, 12);
        EditText field = new EditText(this);
        field.setTextColor(ui.text);
        field.setSingleLine(true);
        field.setInputType(inputType);
        field.setText(value);
        title.setLabelFor(android.view.View.generateViewId());
        field.setId(title.getLabelFor());
        field.setMinimumHeight(ui.dp(50));
        field.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        field.setBackground(ui.shape(ui.surface, 11, true));
        ui.add(body, field, 5);
        return field;
    }

    private void addWeighted(LinearLayout row, View child, int margin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1);
        lp.leftMargin = ui.dp(margin);
        row.addView(child, lp);
    }

    private JSONObject currentOrder() { return findOrder(orderId); }

    private JSONObject mapOrder() {
        return mapOrderId == null ? state.optJSONObject("recommendation") : findOrder(mapOrderId);
    }

    private JSONObject findOrder(String id) {
        if (id == null || state == null) return null;
        for (String type : new String[]{"orders", "notifications"}) {
            JSONArray list = array(state, type);
            for (int i = 0; i < list.length(); i++) {
                JSONObject row = list.optJSONObject(i);
                if (row != null && id.equals(row.optString("order_id"))) return row;
            }
        }
        return null;
    }

    private static String message(Exception problem, String fallback) {
        String text = problem.getLocalizedMessage();
        return text == null || text.isEmpty() ? fallback : text;
    }

    private static double numeric(EditText field, double fallback) {
        String value = field.getText().toString().trim().replace(',', '.');
        return value.isEmpty() ? fallback : Double.parseDouble(value);
    }

    private static String tripText(JSONObject order) {
        String pickup = order.isNull("pickup_m") ? "Подача —" : "Подача " + kilometers(order.optDouble("pickup_m"));
        String trip = order.isNull("trip_duration_s") ? "" : " · Поездка " + Math.max(1, Math.round(order.optDouble("trip_duration_s") / 60)) + " мин";
        return pickup + trip;
    }

    private static String kilometers(double m) {
        if (m < 1000) return Math.round(m) + " м";
        NumberFormat format = NumberFormat.getNumberInstance(RU);
        format.setMaximumFractionDigits(1);
        return format.format(m / 1000) + " км";
    }

    private static String money(JSONObject obj, String key) { return obj.isNull(key) ? "—" : money(obj.optDouble(key)); }
    private static String money(double amount) { return NumberFormat.getIntegerInstance(RU).format(Math.round(amount)) + " ₽"; }
    private static String zone(String value) { return value.isEmpty() || "null".equals(value) ? "Зона —" : "Зона " + value; }
    private static String time(String value) { return value.length() >= 16 ? value.substring(11, 16) : "—"; }
    private static JSONObject object(JSONObject parent, String key) {
        JSONObject value = parent == null ? null : parent.optJSONObject(key);
        return value != null ? value : EMPTY;
    }
    private static JSONArray array(JSONObject parent, String key) {
        JSONArray value = parent == null ? null : parent.optJSONArray(key);
        return value != null ? value : new JSONArray();
    }
}
