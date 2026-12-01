package ru.drivecopilot.mobile;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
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
    private static final int WAKE_PERMISSION = 14;
    private static final int MATCH = DriverUi.MATCH, WRAP = DriverUi.WRAP;
    private static final Locale RU = new Locale("ru", "RU");
    private static final JSONObject EMPTY = new JSONObject();

    private enum Screen { LIVE, MY_ORDERS, PROFILE, ORDERS, MAP, ASSISTANT, HISTORY, SETTINGS, RECORDS, ORDER, BID, ALERTS, FILTERS, VOICE, SHIFT, DEMO, RIDE }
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
    private JSONObject scene;
    private boolean sceneAssistant, sceneUnavailable;
    private Screen sceneChatBack = Screen.DEMO;
    private DemoSceneView.Ride demoRide;
    private TextView sceneChatTimer;
    private JSONObject analytics;
    private String reportPeriod = "day", reportKey = "", loadingReportKey = "";
    private Screen screen = Screen.LIVE, orderBack = Screen.ORDERS, assistantBack = Screen.LIVE, voiceBack = Screen.SETTINGS;
    private String orderId, mapOrderId;
    private int bid;
    private int lastDriverTab = -1;
    private boolean sound, dark, foreground, destroyed, pending, online, connectedOnce, attempted, resumeMic;
    private boolean wakeEnabled;
    private boolean polling;
    private String connectionError = "", reply = "", caption = "", captionTitle = "", signature = "";
    private LinearLayout root, header, body, footer, banner, captionRow;
    private FrameLayout liveStage;
    private LinearLayout liveSheet;
    private ScrollView scroll;
    private TextView captionLabel, captionValue, micLabel, shiftClock, elapsedLabel;
    private String typedCommand = "";
    private View micIcon;
    private LinearLayout mapDemand;
    private View micButton;
    private NativeDriverMap map;
    private Location lastLocation;
    private LocationManager locationManager;
    private boolean locating;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        preferences = getSharedPreferences(getResources().getBoolean(R.bool.local_case_build) ? "driver-local-case" : "driver",
                MODE_PRIVATE);
        sound = preferences.getBoolean("sound", true);
        wakeEnabled = preferences.getBoolean("wake_enabled", false);
        if (saved != null) {
            screen = Screen.valueOf(saved.getString("screen", "LIVE"));
            orderId = saved.getString("order");
            bid = saved.getInt("bid");
            sceneAssistant = saved.getBoolean("sceneAssistant");
            sceneChatBack = Screen.valueOf(saved.getString("sceneChatBack", "DEMO"));
            assistantBack = Screen.valueOf(saved.getString("assistantBack", "LIVE"));
            voiceBack = Screen.valueOf(saved.getString("voiceBack", "SETTINGS"));
        }
        boolean embedded = getApplication() instanceof DriveApi.DeviceProvider;
        String server = embedded && !preferences.getBoolean("offline_server_enabled", false) ? null
                : preferences.getString("server", getString(R.string.default_server));
        openServer(server);
    }

    private void openServer(String server) {
        if (voice != null) voice.shutdown();
        api = server == null ? ((DriveApi.DeviceProvider) getApplication()).openDevice() : new DriveApi(server, preferences);
        voice = new DriverVoice(this, api, this);
        voice.setSpeaker(preferences.getInt("voice_speaker", 0));
        voiceState = DriverVoice.State.IDLE;
        state = null;
        scene = null;
        sceneUnavailable = false;
        analytics = null;
        reportKey = loadingReportKey = "";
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
            startMic();
        } else armWake();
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
        out.putBoolean("sceneAssistant", sceneAssistant);
        out.putString("sceneChatBack", sceneChatBack.name());
        out.putString("assistantBack", assistantBack.name());
        out.putString("voiceBack", voiceBack.name());
        super.onSaveInstanceState(out);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        build();
    }

    private void refresh() {
        main.removeCallbacks(pollTask);
        if (!foreground || destroyed || polling || pending) return;
        polling = true;
        DriveApi client = api;
        boolean fetchScene = !sceneUnavailable && (scene == null || sceneScreen() || screen == Screen.VOICE);
        network.execute(() -> {
            try {
                JSONObject projection = client.state();
                JSONObject updatedScene = null;
                if (fetchScene) {
                    try { updatedScene = client.scene("state", null); }
                    catch (java.io.IOException ignored) { /* Older servers only expose the archived shift. */ }
                }
                JSONObject currentScene = updatedScene;
                main.post(() -> {
                    if (destroyed || api != client) return;
                    polling = false;
                    if (currentScene != null) applyScene(currentScene);
                    else if (fetchScene && scene == null) sceneUnavailable = true;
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
            main.postDelayed(pollTask, !online ? 3800 : sceneScreen() || state != null && state.optBoolean("playing") ? 850 : 4200);
    }

    private void applyState(JSONObject projection) {
        boolean initial = state == null;
        state = projection;
        voice.setRecognitionProvider(object(projection, "profile").optString("stt_provider", "auto"));
        connectedOnce = attempted = online = true;
        connectionError = "";
        refreshBanner();
        updateContent(false);
        if (initial) {
            root.post(this::reportFullyDrawn);
            DriverVoice active = voice;
            main.postDelayed(() -> {
                if (!destroyed && active == voice && foreground) {
                    active.prepareSpeech(sound);
                    armWake();
                }
            }, 350);
        }
        if (foreground && !sceneScreen() && canAnnounce()) {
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

    private boolean canAnnounce() {
        return voiceState == DriverVoice.State.IDLE || voiceState == DriverVoice.State.WAITING_WAKE || voiceState == DriverVoice.State.LISTENING;
    }

    private boolean sceneScreen() {
        return screen == Screen.DEMO || screen == Screen.RIDE || (screen == Screen.ASSISTANT && sceneAssistant);
    }

    private boolean sceneActive() {
        return scene != null && (scene.optBoolean("running") || scene.optJSONObject("trip") != null);
    }

    private void applyScene(JSONObject projection) {
        JSONObject prior = scene == null ? null : scene.optJSONObject("trip");
        scene = projection;
        JSONObject ride = projection.optJSONObject("trip");
        if ((screen == Screen.DEMO || screen == Screen.ASSISTANT && sceneAssistant) && prior == null && ride != null) {
            navigate(Screen.RIDE);
        } else if (state != null && (sceneScreen() || screen == Screen.LIVE)) {
            updateContent(false);
        }
        if (foreground && sceneScreen() && canAnnounce()) {
            JSONArray speech = array(projection, "speech");
            if (speech.length() > 0) speak(speech.optJSONObject(speech.length() - 1));
        }
    }

    private void openScene() {
        if (pending) return;
        if (sceneActive()) {
            navigate(scene.optJSONObject("trip") == null ? Screen.DEMO : Screen.RIDE);
            return;
        }
        request(client -> client.scene("start", null), projection -> {
            voice.stopSpeaking();
            applyScene(projection);
            navigate(Screen.DEMO);
        }, true);
    }

    private void acceptSceneOrder(String order) {
        request(client -> client.scene("accept", new JSONObject().put("order_id", order)), this::applyScene, true);
    }

    private void openSceneAssistant(boolean listen) {
        sceneChatBack = screen == Screen.RIDE || scene != null && scene.optJSONObject("trip") != null ? Screen.RIDE : Screen.DEMO;
        sceneAssistant = true;
        navigate(Screen.ASSISTANT);
        if (listen) {
            if (voice.isListening()) startMic();
            else toggleMic();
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
                    if (busy) voice.setAwaitingReply(false);
                    schedulePoll();
                });
            } catch (Exception problem) {
                main.post(() -> {
                    if (destroyed || client != api) return;
                    if (busy) {
                        pending = false;
                        voice.setAwaitingReply(false);
                    }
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
        if (destroyed || pending) {
            notifyError("Предыдущая команда ещё выполняется.");
            return;
        }
        voice.stopSpeaking();
        voice.setAwaitingReply(true);
        boolean demo = sceneScreen();
        request(client -> demo ? client.scene("command", new JSONObject().put("text", text).put("order_id", target).put("real_ts", endedAt))
                : client.command(text, target, endedAt), result -> {
            reply = result.optString("text", "");
            if (screen != Screen.ASSISTANT) notifyResult(reply);
            if (demo && result.optJSONObject("scene") != null) applyScene(result.optJSONObject("scene"));
            speak(result.optJSONObject("speech"));
            updateContent(true, screen != Screen.ASSISTANT);
            if (screen == Screen.ASSISTANT) {
                scroll.post(() -> {
                    if (screen == Screen.ASSISTANT) scroll.scrollTo(0, body.getHeight());
                });
            }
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
        liveStage = new FrameLayout(this);
        root.addView(liveStage, new LinearLayout.LayoutParams(MATCH, 0, 1));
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
        if (next == Screen.ASSISTANT && !sceneAssistant && screen != Screen.VOICE) assistantBack = screen;
        if (next == Screen.VOICE) voiceBack = screen;
        if (next != Screen.ASSISTANT && next != Screen.VOICE) sceneAssistant = false;
        screen = next;
        refreshHeader();
        refreshFooter();
        scroll.setFillViewport(screen == Screen.MAP);
        scroll.scrollTo(0, 0);
        updateContent(true, false);
        ui.enter(body);
        if (sceneScreen()) refresh();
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
        return screen == Screen.LIVE || screen == Screen.MY_ORDERS || screen == Screen.PROFILE;
    }

    private void refreshHeader() {
        header.removeAllViews();
        if (!isTab()) header.addView(ui.iconButton("back", "Назад", this::back));
        String title;
        switch (screen) {
            case LIVE: title = "Эфир"; break;
            case MY_ORDERS: title = "Ваши заказы"; break;
            case PROFILE: title = "Профиль водителя"; break;
            case MAP: title = "Карта"; break;
            case ASSISTANT: title = sceneAssistant ? "Копилот" : "Drivee AI"; break;
            case DEMO: title = "Симуляция"; break;
            case RIDE: title = "Поездка"; break;
            case HISTORY: title = "Аналитика"; break;
            case RECORDS: title = "История и журнал"; break;
            case SETTINGS: title = "Настройки"; break;
            case ORDER: title = "Детали заказа"; break;
            case BID: title = "Ставка"; break;
            case ALERTS: title = "Уведомления"; break;
            case FILTERS: title = "Фильтры"; break;
            case VOICE: title = "Голос и язык"; break;
            case SHIFT: title = "Симулятор"; break;
            default: title = "Заказы рядом";
        }
        TextView heading = ui.text(title, 24, ui.text, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        LinearLayout.LayoutParams fill = new LinearLayout.LayoutParams(0, WRAP, 1);
        fill.leftMargin = ui.dp(isTab() ? 0 : 9);
        header.addView(heading, fill);
        if (screen == Screen.DEMO || screen == Screen.RIDE) header.addView(ui.text("DEMO", 12, ui.muted, true));
        if (screen == Screen.ORDERS) {
            header.addView(ui.iconButton("wave", "Открыть помощника", () -> navigate(Screen.ASSISTANT)));
            header.addView(ui.iconButton("bell", "Уведомления", () -> navigate(Screen.ALERTS)));
        } else if (screen == Screen.ASSISTANT)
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
        captionValue.setMaxLines(2);
        captionValue.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ui.add(captionRow, captionLabel, 0);
        ui.add(captionRow, captionValue, 3);
        LinearLayout.LayoutParams captionSpace = new LinearLayout.LayoutParams(MATCH, WRAP);
        captionSpace.setMargins(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(4));
        footer.addView(captionRow, captionSpace);

        LinearLayout compose = null;
        if (screen == Screen.ASSISTANT) {
            compose = ui.row();
            compose.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
            compose.setBackground(ui.shape(ui.surface, 30, true));
            EditText input = new EditText(this);
            input.setSingleLine(true);
            input.setTypeface(ui.regularFont());
            input.setHint("Задайте вопрос");
            input.setText(typedCommand);
            input.setTextColor(ui.text);
            input.setHintTextColor(ui.muted);
            input.setTextSize(16);
            input.setMinimumHeight(ui.dp(48));
            input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(240)});
            input.setPadding(ui.dp(8), 0, ui.dp(6), 0);
            input.setBackgroundColor(Color.TRANSPARENT);
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { typedCommand = s.toString(); }
                @Override public void afterTextChanged(Editable value) {}
            });
            compose.addView(input, new LinearLayout.LayoutParams(0, WRAP, 1));
            Runnable submit = () -> {
                String message = typedCommand.trim();
                if (message.isEmpty()) return;
                if (pending || state == null) { notifyError("Дождитесь ответа."); return; }
                input.setText("");
                hideKeyboard();
                command(message, null, null);
            };
            input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
            input.setOnEditorActionListener((view, action, event) -> {
                if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEND) return false;
                submit.run();
                return true;
            });
            compose.addView(ui.iconButton("up", "Отправить команду", submit, true));
        }

        LinearLayout mic = ui.row();
        mic.setGravity(Gravity.CENTER);
        mic.setMinimumHeight(ui.dp(compose != null ? 48 : 50));
        micIcon = ui.icon("mic", screen == Screen.ASSISTANT ? ui.accentText : ui.accentInk);
        mic.addView(micIcon, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
        micLabel = ui.text("", 16, screen == Screen.ASSISTANT ? ui.accentText : ui.accentInk, true);
        LinearLayout.LayoutParams micText = new LinearLayout.LayoutParams(WRAP, WRAP);
        micText.leftMargin = ui.dp(8);
        mic.addView(micLabel, micText);
        ui.tappable(mic, screen == Screen.ASSISTANT ? ui.accent : ui.soft, compose != null ? 24 : 16, false, this::toggleMic);
        LinearLayout.LayoutParams micSpace = new LinearLayout.LayoutParams(MATCH, WRAP);
        micSpace.setMargins(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(5));
        micButton = mic;
        if (compose != null) {
            micLabel.setVisibility(View.GONE);
            compose.addView(micButton, 0, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
            footer.addView(compose, micSpace);
        } else {
            footer.addView(micButton, micSpace);
        }

        if (isTab() && (screen != Screen.LIVE || state == null)) {
            LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(MATCH, WRAP);
            space.setMargins(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(7));
            footer.addView(driverTabs(), space);
        }
        updateVoiceView();
    }

    private FrameLayout driverTabs() {
        FrameLayout container = new FrameLayout(this);
        container.setBackground(ui.shape(dark ? ui.surface : 0xfff7f7f7, 24, false));
        container.setElevation(ui.dp(6));
        LinearLayout tabs = ui.row();
        tabs.setPadding(ui.dp(5), ui.dp(4), ui.dp(5), ui.dp(4));
        View indicator = new View(this);
        GradientDrawable ring = ui.shape(ui.soft, 17, false);
        ring.setStroke(ui.dp(1.5f), ui.accentInk);
        indicator.setBackground(ring);
        indicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        container.addView(indicator, new FrameLayout.LayoutParams(0, ui.dp(52), Gravity.TOP | Gravity.LEFT));
        container.addView(tabs, new FrameLayout.LayoutParams(MATCH, WRAP));
        addTab(tabs, Screen.LIVE, "Эфир", "car");
        addTab(tabs, Screen.MY_ORDERS, "Заказы", "history");
        addTab(tabs, Screen.PROFILE, "Профиль", "person");
        int selected = screen == Screen.LIVE ? 0 : screen == Screen.MY_ORDERS ? 1 : 2;
        int previous = lastDriverTab;
        lastDriverTab = selected;
        tabs.post(() -> {
            View selectedTab = tabs.getChildAt(selected);
            int gutter = ui.dp(2);
            FrameLayout.LayoutParams geometry = (FrameLayout.LayoutParams) indicator.getLayoutParams();
            geometry.width = Math.max(0, selectedTab.getWidth() - 2 * gutter);
            geometry.height = selectedTab.getHeight();
            geometry.topMargin = selectedTab.getTop();
            indicator.setLayoutParams(geometry);
            float destination = selectedTab.getLeft() + gutter;
            if (previous >= 0 && previous != selected && ValueAnimator.areAnimatorsEnabled()) {
                indicator.setTranslationX(tabs.getChildAt(previous).getLeft() + gutter);
                indicator.animate().translationX(destination).setDuration(235)
                        .setInterpolator(new DecelerateInterpolator()).start();
            } else {
                indicator.setTranslationX(destination);
            }
        });
        return container;
    }

    private void addTab(LinearLayout tabs, Screen destination, String label, String icon) {
        boolean active = screen == destination;
        LinearLayout tab = ui.column();
        tab.setGravity(Gravity.CENTER);
        tab.setContentDescription(label);
        tab.setSelected(active);
        ui.tappable(tab, Color.TRANSPARENT, 17, false, () -> navigate(destination));
        GradientDrawable hoverRing = ui.shape(Color.TRANSPARENT, 17, false);
        tab.setForeground(hoverRing);
        tab.setOnHoverListener((view, event) -> {
            boolean hover = event.getActionMasked() != MotionEvent.ACTION_HOVER_EXIT;
            hoverRing.setStroke(hover || view.hasFocus() ? ui.dp(1.5f) : 0, ui.accentInk);
            return false;
        });
        tab.setOnFocusChangeListener((view, focused) ->
                hoverRing.setStroke(focused || view.isHovered() ? ui.dp(1.5f) : 0, ui.accentInk));
        LinearLayout mark = ui.row();
        mark.setGravity(Gravity.CENTER);
        mark.addView(ui.icon(icon, active ? ui.accentInk : ui.muted), new LinearLayout.LayoutParams(ui.dp(21), ui.dp(21)));
        tab.addView(mark, new LinearLayout.LayoutParams(ui.dp(51), ui.dp(29)));
        TextView name = ui.text(label, 11, active ? ui.accentInk : ui.muted, active);
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tab.addView(name, new LinearLayout.LayoutParams(WRAP, WRAP));
        tab.setMinimumHeight(ui.dp(52));
        tab.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
        tabs.addView(tab, new LinearLayout.LayoutParams(0, MATCH, 1));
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
            case LIVE: return screen + "|" + object(state, "shift").optString("shift_id")
                    + "|" + state.optBoolean("playing") + "|" + (state.optDouble("progress") >= 1)
                    + "|" + array(state, "orders").length() + "|" + object(state, "stats").optString("earnings")
                    + "|" + sceneUnavailable + "|" + sceneActive() + "|" + (scene != null && scene.optJSONObject("trip") != null);
            case MY_ORDERS: return screen + "|" + array(state, "history") + "|" + array(state, "orders");
            case ORDERS: return screen + "|" + state.optBoolean("playing") + "|" + (state.optDouble("progress", 0) >= 1)
                    + "|" + array(state, "orders") + "|" + array(state, "notifications").length()
                    + "|" + object(state, "stats").optDouble("earnings", 0)
                    + "|" + object(state, "cockpit").optInt("goal") + "|" + object(object(state, "cockpit"), "zone")
                    + "|" + object(state, "recommendation").optString("order_id");
            case ASSISTANT: return screen + "|" + (sceneAssistant ? array(scene, "chat") + "|" +
                    object(object(scene, "trip"), "order").optString("order_id") : array(state, "history") + "|" + reply);
            case DEMO: return scene == null ? screen.name() : screen + "|" + scene.optBoolean("running") + "|" +
                    scene.optInt("completed") + "|" + object(object(scene, "trip"), "order").optString("order_id") + "|" + DemoSceneView.offersKey(scene);
            case RIDE: return screen + "|" + object(object(scene, "trip"), "order").optString("order_id") + "|" +
                    object(object(scene, "last_trip"), "order").optString("order_id");
            case MAP: return screen + "|" + array(state, "demand").toString() + mapOrder() + "|" + state.optString("zone");
            case ORDER: return screen + "|" + orderId + "|" + selected;
            case BID: return screen + "|" + orderId + "|" + (selected == null ? "gone" : selected.optString("decision"));
            case ALERTS: return screen + "|" + array(state, "notifications");
            case HISTORY:
            case RECORDS: return screen + "|" + analyticsKey();
            case SHIFT: return screen + "|" + object(state, "shift") + state.optBoolean("playing") + state.optDouble("speed");
            case FILTERS:
            case SETTINGS:
            case VOICE: return screen.name();
            default: return screen.name();
        }
    }

    private void updateContent(boolean force) { updateContent(force, true); }

    private void updateContent(boolean force, boolean preserveScroll) {
        boolean showLive = screen == Screen.LIVE && state != null;
        root.setBackgroundColor(screen == Screen.PROFILE || screen == Screen.MY_ORDERS ? ui.surface : ui.background);
        liveStage.setVisibility(showLive ? View.VISIBLE : View.GONE);
        header.setVisibility(showLive ? View.GONE : View.VISIBLE);
        scroll.setVisibility(showLive ? View.GONE : View.VISIBLE);
        footer.setVisibility(showLive ? View.GONE : View.VISIBLE);
        String next = contentSignature();
        boolean sameMap = map == null || map.uses2Gis() == "2gis".equals(object(state, "diagnostics").optString("map_provider"));
        if (!force && sameMap && signature.equals(next)) {
            if (shiftClock != null && state != null)
                shiftClock.setText(screen == Screen.ORDERS ? feedClock() : shiftTime());
            if (elapsedLabel != null) elapsedLabel.setText(elapsedText());
            if (screen == Screen.RIDE && demoRide != null && scene != null && scene.optJSONObject("trip") != null)
                demoRide.update(scene.optJSONObject("trip").optInt("remaining_s"));
            if (screen == Screen.ASSISTANT && sceneAssistant && sceneChatTimer != null)
                sceneChatTimer.setText(DemoSceneView.time(object(scene, "trip").optInt("remaining_s")));
            if (screen == Screen.ORDERS && map != null) map.setProjection(state, state.optJSONObject("recommendation"));
            if (showLive && map != null) {
                map.setProjection(state, state.optJSONObject("recommendation"));
                setLiveMapMode();
            }
            return;
        }
        signature = next;
        if (showLive && !force && sameMap && liveSheet != null && map != null && map.getParent() == liveStage) {
            map.setProjection(state, state.optJSONObject("recommendation"));
            setLiveMapMode();
            fillLiveSheet();
            return;
        }
        if (screen == Screen.MAP && sameMap && map != null && map.getParent() == body && state != null && !force) {
            map.setProjection(state, mapOrder());
            updateDemand();
            return;
        }
        int y = preserveScroll ? scroll.getScrollY() : 0;
        if (map != null) { map.close(); map = null; }
        liveStage.removeAllViews();
        liveSheet = null;
        shiftClock = null;
        elapsedLabel = null;
        demoRide = null;
        sceneChatTimer = null;
        body.removeAllViews();
        if (state == null && screen != Screen.SETTINGS) {
            placeholder(attempted ? "Не удалось открыть смену" : "Открываем смену…", connectionError);
            if (attempted) ui.add(body, api.isLocal() ? ui.button("Повторить", false, this::refresh)
                    : ui.button("Изменить адрес сервера", false, this::serverDialog), 14);
        } else {
            switch (screen) {
                case LIVE: showLiveStage(); break;
                case MY_ORDERS: showMyOrders(); break;
                case PROFILE: showDriverProfile(); break;
                case ORDERS: showFeed(); break;
                case MAP: showMap(); break;
                case ASSISTANT: showAssistant(); break;
                case DEMO: showDemo(); break;
                case RIDE: showDemoRide(); break;
                case ORDER: showOrder(); break;
                case BID: showBid(); break;
                case ALERTS: showAlerts(); break;
                case HISTORY: showHistory(); break;
                case RECORDS: showHistory(); break;
                case SETTINGS: showSettings(); break;
                case FILTERS: showFilters(); break;
                case VOICE: showVoice(); break;
                case SHIFT: showShift(); break;
            }
        }
        if (y > 0) scroll.post(() -> scroll.scrollTo(0, y));
    }

    private void showLiveStage() {
        boolean with2Gis = "2gis".equals(object(state, "diagnostics").optString("map_provider"));
        map = new NativeDriverMap(this, dark, true, with2Gis ? api : null);
        map.setImmersive(true);
        map.setProjection(state, demoLanding() ? null : state.optJSONObject("recommendation"));
        map.setLocateAction(this::requestLocation);
        if (lastLocation != null) map.setLocation(lastLocation.getLatitude(), lastLocation.getLongitude());
        setLiveMapMode();
        liveStage.addView(map, new FrameLayout.LayoutParams(MATCH, MATCH));

        TextView mark = ui.text(demoLanding() ? "Эфир · DEMO" : "Эфир", 16, Color.WHITE, true);
        mark.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        mark.setBackground(ui.shape(0xff1e1e1e, 23, false));
        placeOnLive(mark, WRAP, WRAP, Gravity.TOP | Gravity.START, 14, 13, 0, 0);
        LinearLayout city = ui.row();
        city.setPadding(ui.dp(11), 0, ui.dp(11), 0);
        city.addView(ui.icon("pin", ui.text), new LinearLayout.LayoutParams(ui.dp(17), ui.dp(17)));
        TextView name = ui.text("Якутск", 14, ui.text, true);
        name.setPadding(ui.dp(6), 0, 0, 0);
        city.addView(name);
        ui.tappable(city, ui.surface, 23, false, this::requestLocation);
        city.setContentDescription("Якутск. Моё местоположение");
        placeOnLive(city, WRAP, ui.dp(44), Gravity.TOP | Gravity.END, 0, 13, 14, 0);

        boolean wide = getResources().getConfiguration().screenWidthDp >= 700;
        int dockWidth = wide ? ui.dp(410) : MATCH;
        LinearLayout dock = ui.column();
        placeOnLive(dock, MATCH, WRAP, Gravity.BOTTOM, 12, 54, 12, 8);
        LinearLayout controls = ui.row();
        controls.setGravity(Gravity.END | Gravity.BOTTOM);
        LinearLayout.LayoutParams controlSpace = new LinearLayout.LayoutParams(dockWidth, WRAP);
        controlSpace.gravity = Gravity.END;
        controlSpace.bottomMargin = ui.dp(8);
        dock.addView(controls, controlSpace);

        captionRow = ui.column();
        ui.pad(captionRow, 11);
        captionRow.setBackground(ui.shape(0xff1e1e1e, 13, false));
        captionRow.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        captionLabel = ui.text("", 12, 0xffd7f6bd, true);
        captionValue = ui.text("", 15, Color.WHITE, false);
        captionValue.setMaxLines(2);
        captionValue.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ui.add(captionRow, captionLabel, 0);
        ui.add(captionRow, captionValue, 4);
        LinearLayout.LayoutParams captionSpace = new LinearLayout.LayoutParams(0, WRAP, 1);
        captionSpace.rightMargin = ui.dp(8);
        controls.addView(captionRow, captionSpace);

        LinearLayout assistant = ui.row();
        assistant.setGravity(Gravity.CENTER);
        micIcon = ui.icon("wave", ui.accentText);
        assistant.addView(micIcon, new LinearLayout.LayoutParams(ui.dp(23), ui.dp(23)));
        micLabel = ui.text("", 12, ui.accentText, true);
        micButton = assistant;
        ui.tappable(assistant, ui.accent, 17, false, () -> { if (demoLanding() && sceneActive()) openSceneAssistant(true); else toggleMic(); });
        assistant.setOnLongClickListener(v -> { if (demoLanding() && sceneActive()) openSceneAssistant(false); else navigate(Screen.ASSISTANT); return true; });
        assistant.setTooltipText("Удерживайте, чтобы открыть чат");
        assistant.setElevation(ui.dp(3));
        controls.addView(assistant, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));

        ScrollView sheet = new ScrollView(this) {
            @Override protected void onMeasure(int width, int height) {
                int limit = Math.min(ui.dp(280), Math.round(MeasureSpec.getSize(height) * .68f));
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        sheet.setBackground(ui.shape(ui.surface, 20, false));
        sheet.setClipToOutline(true);
        liveSheet = ui.column();
        liveSheet.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        sheet.addView(liveSheet, new ScrollView.LayoutParams(MATCH, WRAP));
        LinearLayout.LayoutParams sheetSpace = new LinearLayout.LayoutParams(dockWidth, WRAP);
        sheetSpace.gravity = Gravity.END;
        dock.addView(sheet, sheetSpace);
        fillLiveSheet();

        LinearLayout.LayoutParams tabSpace = new LinearLayout.LayoutParams(wide ? ui.dp(390) : MATCH, WRAP);
        tabSpace.gravity = Gravity.CENTER_HORIZONTAL;
        tabSpace.topMargin = ui.dp(8);
        dock.addView(driverTabs(), tabSpace);
        updateVoiceView();
        if (!demoLanding()) maybeExplainLocation();
    }

    private void setLiveMapMode() {
        ConnectivityManager connection = getSystemService(ConnectivityManager.class);
        NetworkCapabilities network = connection == null ? null : connection.getNetworkCapabilities(connection.getActiveNetwork());
        boolean diagram = api.isLocal() && (network == null || !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET));
        if (diagram && !map.isZoneDiagram()) map.showZoneDiagram();
        if (!diagram && map.isZoneDiagram()) map.showRealMap();
    }

    private void maybeExplainLocation() {
        if (preferences.getBoolean("location_explained", false)
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) return;
        preferences.edit().putBoolean("location_explained", true).apply();
        LinearLayout card = ui.column();
        ui.pad(card, 21);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(ui.shape(ui.surface, 26, false));
        LinearLayout badge = ui.row();
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(ui.shape(ui.soft, 16, false));
        badge.addView(ui.icon("pin", ui.text), new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
        card.addView(badge, new LinearLayout.LayoutParams(ui.dp(51), ui.dp(51)));
        ui.add(card, centeredText("Точная геолокация", 12, ui.muted, true), 15);
        ui.add(card, centeredText("Получайте заказы рядом", 23, ui.text, true), 7);
        ui.add(card, centeredText("Разрешите доступ, чтобы показать ваше положение и маршрут подачи, когда у заказа есть координаты.",
                14, ui.muted, false), 9);
        AlertDialog prompt = dialog().setView(card).create();
        ui.add(card, ui.button("Разрешить геолокацию", true, () -> {
            prompt.dismiss();
            requestLocation();
        }), 16);
        TextView later = ui.button("Не сейчас", false, prompt::dismiss);
        ui.tappable(later, ui.surface, 13, false, prompt::dismiss);
        ui.add(card, later, 3);
        prompt.show();
        if (prompt.getWindow() != null)
            prompt.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
    }

    private TextView centeredText(String value, int size, int color, boolean strong) {
        TextView text = ui.text(value, size, color, strong);
        text.setGravity(Gravity.CENTER);
        return text;
    }

    private void placeOnLive(View view, int width, int height, int gravity, int left, int top, int right, int bottom) {
        FrameLayout.LayoutParams space = new FrameLayout.LayoutParams(width, height, gravity);
        space.setMargins(ui.dp(left), ui.dp(top), ui.dp(right), ui.dp(bottom));
        liveStage.addView(view, space);
    }

    private void fillLiveSheet() {
        liveSheet.removeAllViews();
        if (demoLanding()) {
            boolean inTrip = scene != null && scene.optJSONObject("trip") != null;
            ui.add(liveSheet, ui.text(inTrip ? "Поездка в пути" : "Демосмена", 22, ui.text, true), 0);
            if (!sceneActive()) ui.add(liveSheet, ui.text("Примите заказ и проедьте маршрут за минуту.", 14, ui.muted, false), 3);
            ui.add(liveSheet, ui.button(inTrip ? "Вернуться к поездке" : sceneActive() ? "Открыть симуляцию" : "Начать симуляцию",
                    true, this::openScene), 8);
            ui.add(liveSheet, ui.button("Архивные заказы", false, () -> navigate(Screen.ORDERS)), 4);
            return;
        }
        boolean playing = state.optBoolean("playing"), finished = state.optDouble("progress") >= 1;
        ui.add(liveSheet, ui.text(playing ? "Вы на линии" : finished ? "Смена завершена" : "Вы вне линии", 22, ui.text, true), 0);
        ui.add(liveSheet, ui.button(playing ? "Пауза" : finished ? "Начать заново" : "Выйти на линию",
                !playing, () -> playback(playing ? "pause" : finished ? "restart" : "play", 1)), 8);
        LinearLayout shortcuts = ui.row();
        int count = array(state, "orders").length();
        LinearLayout orders = liveAction("history", count > 0 ? "Заказы рядом · " + count : "Заказы рядом",
                ui.raised, ui.text, () -> navigate(Screen.ORDERS));
        LinearLayout earnings = liveAction("chart", "Выплаты", ui.soft, ui.accentInk, () -> navigate(Screen.HISTORY));
        shortcuts.addView(orders, new LinearLayout.LayoutParams(0, WRAP, 2));
        LinearLayout.LayoutParams payout = new LinearLayout.LayoutParams(0, WRAP, 1);
        payout.leftMargin = ui.dp(8);
        shortcuts.addView(earnings, payout);
        ui.add(liveSheet, shortcuts, 10);
        String source = object(state, "shift").optBoolean("demo") ? "Демо · синтетические данные" : "Симуляция · данные кейса Drivee";
        ui.add(liveSheet, ui.text(source + " · " + time(state.optString("now")), 12, ui.muted, false), 10);
    }

    private boolean demoLanding() {
        return !sceneUnavailable && state != null && object(state, "shift").optBoolean("demo") && !state.optBoolean("playing");
    }

    private void showDemo() {
        if (scene == null) { placeholder("Открываем симуляцию…", ""); return; }
        JSONObject trip = scene.optJSONObject("trip");
        if (trip != null) setting("Вернуться к поездке", "", () -> navigate(Screen.RIDE));
        else if (scene.optJSONObject("last_trip") != null)
            setting("Последняя поездка", money(object(scene.optJSONObject("last_trip"), "order"), "price"), () -> navigate(Screen.RIDE));
        DemoSceneView.offers(ui, body, scene, this::acceptSceneOrder);
        ui.add(body, scene.optBoolean("running") ? ui.button("Копилот", false, () -> openSceneAssistant(false))
                : ui.button("Начать симуляцию", true, this::openScene), 12);
    }

    private void showDemoRide() {
        JSONObject active = scene == null ? null : scene.optJSONObject("trip");
        JSONObject trip = active == null ? (scene == null ? null : scene.optJSONObject("last_trip")) : active;
        if (trip == null) { placeholder("Поездка пока не началась", ""); return; }
        boolean has2Gis = "2gis".equals(object(state, "diagnostics").optString("map_provider"));
        map = new NativeDriverMap(this, dark, false, has2Gis ? api : null);
        map.setProjection(null, trip.optJSONObject("order"));
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        NetworkCapabilities networkCapabilities = manager == null ? null : manager.getNetworkCapabilities(manager.getActiveNetwork());
        map.showDemoRoute(networkCapabilities != null && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET));
        demoRide = new DemoSceneView.Ride(ui, body, map, trip, active != null, () -> openSceneAssistant(true),
                () -> openSceneAssistant(false), () -> navigate(Screen.DEMO));
    }

    private LinearLayout liveAction(String icon, String title, int background, int ink, Runnable action) {
        LinearLayout card = ui.column();
        ui.pad(card, 10);
        card.setMinimumHeight(ui.dp(48));
        card.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout line = ui.row();
        line.addView(ui.icon(icon, ink), new LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)));
        TextView heading = ui.text(title, 13, ink, true);
        heading.setPadding(ui.dp(6), 0, 0, 0);
        line.addView(heading, new LinearLayout.LayoutParams(0, WRAP, 1));
        ui.add(card, line, 0);
        ui.tappable(card, background, 15, false, action);
        return card;
    }

    private void showMyOrders() {
        ui.add(body, ui.text("Здесь появятся принятые и завершённые поездки.", 15, ui.muted, false), 0);
        JSONArray available = array(state, "orders");
        boolean hasBids = false;
        for (int i = 0; i < available.length(); i++) {
            JSONObject item = available.optJSONObject(i);
            if (item == null || !"bid".equals(item.optString("decision"))) continue;
            hasBids = true;
            addTicket(item, true, () -> openOrder(item));
        }
        int completed = object(state, "stats").optInt("completed");
        if (!hasBids && completed == 0) {
            LinearLayout empty = panel(ui.raised);
            LinearLayout glyph = ui.row();
            glyph.setGravity(Gravity.CENTER);
            glyph.setBackground(ui.shape(ui.soft, 17, false));
            glyph.addView(ui.icon("history", ui.muted), new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
            LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(ui.dp(52), ui.dp(52));
            space.gravity = Gravity.CENTER_HORIZONTAL;
            empty.addView(glyph, space);
            TextView heading = ui.text("Заказов пока нет", 21, ui.text, true);
            heading.setGravity(Gravity.CENTER);
            ui.add(empty, heading, 15);
            TextView note = ui.text("Выйдите на линию, чтобы получить первый заказ.", 14, ui.muted, false);
            note.setGravity(Gravity.CENTER);
            ui.add(empty, note, 8);
            ui.add(empty, ui.button("Перейти в эфир", true, () -> navigate(Screen.LIVE)), 17);
            ui.add(body, empty, 25);
        } else if (completed > 0) {
            setting("Завершённые поездки", Integer.toString(completed), () -> navigate(Screen.RECORDS));
        }
        ui.add(body, ui.button("Открыть помощника", false, () -> navigate(Screen.ASSISTANT)), 12);
    }

    private void showDriverProfile() {
        ui.add(body, ui.text("Данные для профиля в симуляции.", 15, ui.muted, false), 2);
        heading("Личные данные", 22);
        EditText name = profileField("Имя и фамилия", "Введите имя", "name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        EditText phone = profileField("Телефон", "+7 000 000-00-00", "phone", InputType.TYPE_CLASS_PHONE);
        EditText city = profileField("Город", "Ваш город", "city", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        heading("Автомобиль", 23);
        EditText car = profileField("Марка и модель", "Например, Kia Rio", "car", InputType.TYPE_CLASS_TEXT);
        EditText number = profileField("Госномер", "А 000 АА 00", "plate", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        EditText license = profileField("Водительское удостоверение", "Серия и номер", "license", InputType.TYPE_CLASS_TEXT);
        ui.add(body, ui.button("Сохранить", true, () -> {
            preferences.edit().putString("profile_name", editValue(name)).putString("profile_phone", editValue(phone))
                    .putString("profile_city", editValue(city)).putString("profile_car", editValue(car))
                    .putString("profile_plate", editValue(number)).putString("profile_license", editValue(license)).apply();
            notifyResult("Профиль сохранён на устройстве.");
        }), 16);
        setting("Настройки", "", () -> navigate(Screen.SETTINGS));
        setting("Помощник", "", () -> navigate(Screen.ASSISTANT));
    }

    private EditText profileField(String label, String hint, String key, int type) {
        EditText input = field(label, preferences.getString("profile_" + key, ""), type);
        input.setHint(hint);
        input.setHintTextColor(ui.muted);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(90)});
        input.setBackground(ui.shape(ui.raised, 16, false));
        return input;
    }

    private static String editValue(EditText input) { return input.getText().toString().trim(); }

    private void showFeed() {
        boolean playing = state.optBoolean("playing"), finished = state.optDouble("progress", 0) >= 1;
        JSONObject cockpit = object(state, "cockpit");
        LinearLayout brief = panel(ui.surface);
        LinearLayout shift = ui.row();
        LinearLayout totals = ui.column();
        shiftClock = ui.text(feedClock(), 12, ui.muted, false);
        ui.add(totals, shiftClock, 0);
        String earned = cockpit.optBoolean("available") ? money(cockpit, "earnings") : money(object(state, "stats"), "earnings");
        ui.add(totals, ui.text("Выручка смены", 12, ui.muted, false), 5);
        ui.add(totals, ui.text(earned, 34, ui.text, true), 2);
        elapsedLabel = ui.text(elapsedText(), 12, ui.muted, false);
        ui.add(totals, elapsedLabel, 4);
        ui.tappable(totals, Color.TRANSPARENT, 11, false, () -> navigate(Screen.HISTORY));
        shift.addView(totals, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView toggle = ui.button(finished ? "Завершена" : playing ? "Пауза" : "Начать смену", !finished,
                () -> { if (finished) navigate(Screen.SHIFT); else playback(playing ? "pause" : "play", 1); });
        toggle.setTextSize(13);
        toggle.setContentDescription(finished ? "Смена завершена. Открыть симулятор" : playing ? "На линии. Поставить на паузу" : "На паузе. Запустить смену");
        shift.addView(toggle);
        ui.add(brief, shift, 0);
        int goal = cockpit.optInt("goal");
        String label = goal > 0 ? "Цель " + money(goal) : "Задать цель";
        String value = cockpit.optBoolean("available") && goal > 0
                ? (cockpit.optInt("remaining") > 0 ? "Осталось " + money(cockpit.optInt("remaining")) : "Достигнута") : "";
        ui.add(brief, settingRow(label, value, () -> navigate(Screen.FILTERS)), 7);
        if (goal > 0 && cockpit.optBoolean("available"))
            progressBar(brief, goal, cockpit.optInt("earnings"), "Прогресс выручки", 4);
        ui.add(body, brief, 0);
        setupMap(true, state.optJSONObject("recommendation"));
        JSONObject zone = cockpit.optJSONObject("zone");
        if (zone != null) {
            String reason = zone.optBoolean("historical") ? "По истории" : zone.optInt("orders") + " заказов в срезе";
            ui.add(body, settingRow(zone(zone.optString("zone")), reason, () -> {
                mapOrderId = null;
                navigate(Screen.MAP);
            }), 6);
        }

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
        return (object(state, "shift").optBoolean("demo") ? "DEMO" : "Смена") + " · " + time(state.optString("now"));
    }

    private String elapsedText() { return "Время смены · " + object(state, "cockpit").optInt("elapsed_s") / 60 + " мин"; }

    private void progressBar(LinearLayout parent, int max, int value, String label, int margin) {
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(Math.max(1, max));
        bar.setProgress(Math.min(max, Math.max(0, value)));
        bar.setProgressTintList(ColorStateList.valueOf(ui.accent));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(ui.raised));
        bar.setContentDescription(label);
        ui.add(parent, bar, margin);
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
        addEconomics(ticket, order, screen == Screen.ASSISTANT);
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

    private void addEconomics(LinearLayout host, JSONObject order, boolean detailed) {
        JSONObject estimate = order.optJSONObject("estimate");
        if (estimate == null) return;
        LinearLayout block = panel(ui.raised);
        ui.add(block, ui.text(money(estimate, "profit") + " после расходов · оценка", 14, ui.accentInk, true), 0);
        ui.add(block, ui.text("С подачей · " + Math.max(1, Math.round(estimate.optDouble("duration_s") / 60)) + " мин", 12, ui.muted, false), 3);
        ui.add(block, ui.text(money(order, "net_hour") + "/ч · " + money(order, "net_km") + "/км", 13, ui.text, true), 4);
        if (detailed) ui.add(block, ui.text("Расходы · " + money(order, "estimated_cost"), 12, ui.muted, false), 4);
        ui.add(host, block, 9);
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
        boolean has2Gis = "2gis".equals(object(state, "diagnostics").optString("map_provider"));
        map = new NativeDriverMap(this, dark, compact, has2Gis ? api : null);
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
        if (sceneAssistant) {
            JSONObject trip = scene == null ? null : scene.optJSONObject("trip");
            if (trip != null) {
                LinearLayout strip = panel(ui.soft);
                LinearLayout line = ui.row();
                TextView label = ui.text("Демо-поездка", 16, ui.accentInk, true);
                line.addView(label, new LinearLayout.LayoutParams(0, WRAP, 1));
                sceneChatTimer = ui.text(DemoSceneView.time(trip.optInt("remaining_s")), 18, ui.accentInk, true);
                line.addView(sceneChatTimer);
                ui.add(strip, line, 0);
                JSONObject order = object(trip, "order");
                ui.add(strip, ui.text(order.optString("pickup") + " → " + order.optString("destination"), 13, ui.muted, false), 3);
                ui.add(body, strip, 3);
            }
            JSONArray messages = array(scene, "chat");
            if (messages.length() == 0) heading("Чем помочь?", 14);
            for (int i = 0; i < messages.length(); i++) {
                JSONObject message = messages.optJSONObject(i);
                if (message == null) continue;
                boolean driver = "driver".equals(message.optString("speaker"));
                addMessage(driver ? "Вы" : "Копилот", message.optString("text"), driver);
            }
            return;
        }
        JSONArray history = array(state, "history");
        if (history.length() == 0 && reply.isEmpty()) heading("Чем помочь?", 14);
        boolean containsReply = false;
        for (int i = Math.max(0, history.length() - 16); i < history.length(); i++) {
            JSONObject item = history.optJSONObject(i);
            if (item == null) continue;
            String action = item.optString("action");
            if (!"command".equals(action) && !"info".equals(action)) continue;
            boolean driver = "driver".equals(item.optString("speaker"));
            String message = item.optString("text");
            if (!driver && reply.equals(message)) containsReply = true;
            addMessage(driver ? "Вы" : "Помощник", message, driver);
        }
        if (!containsReply && !reply.isEmpty()) addMessage("Помощник", reply, false);
    }

    private void addMessage(String source, String message, boolean driver) {
        TextView bubble = ui.text(message, 15, ui.text, false);
        bubble.setContentDescription(source + ". " + message);
        bubble.setBackground(ui.shape(driver ? ui.soft : ui.surface, 14, false));
        bubble.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        int width = Math.min(640, getResources().getConfiguration().screenWidthDp);
        bubble.setMaxWidth(ui.dp(Math.round((width - 32) * .86f)));
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(WRAP, WRAP);
        space.gravity = driver ? Gravity.END : Gravity.START;
        space.topMargin = ui.dp(6);
        body.addView(bubble, space);
    }

    private void showOrder() {
        JSONObject order = currentOrder();
        if (order == null) { placeholder("Заказ ушёл из ленты", ""); return; }
        ui.add(body, ui.text(money(order, "price"), 46, ui.text, true), 0);
        ui.add(body, ui.text("Цена пассажира", 14, ui.muted, false), 5);
        addStops(body, order);
        ui.add(body, ui.text(tripText(order), 14, ui.muted, false), 9);
        addEconomics(body, order, true);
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

    private String analyticsDay() {
        String now = state.optString("now");
        return now.length() >= 10 ? now.substring(0, 10) : "";
    }

    private String analyticsKey() {
        JSONObject shift = object(state, "shift");
        return reportPeriod + "|" + shift.optString("dataset") + "|" + shift.optString("shift_id") + "|"
                + analyticsDay() + "|" + object(state, "stats").optInt("completed") + "|"
                + object(state, "cockpit").optInt("elapsed_s") / 60 + "|" + object(state, "profile").optDouble("cost_per_km");
    }

    private void fetchAnalytics(String key) {
        String period = reportPeriod;
        loadingReportKey = key;
        request(client -> {
            try { return client.analytics(period); }
            catch (Exception problem) { return new JSONObject().put("error", message(problem, "Отчёт недоступен.")); }
        }, result -> {
            if (key.equals(loadingReportKey)) loadingReportKey = "";
            if ((screen != Screen.HISTORY && screen != Screen.RECORDS) || !key.equals(analyticsKey())) return;
            analytics = result;
            reportKey = key;
            updateContent(true);
        }, false);
    }

    private void showHistory() {
        LinearLayout periods = ui.row();
        String[] ids = {"day", "week", "month"}, labels = {"День", "7 дней", "30 дней"};
        for (int i = 0; i < ids.length; i++) {
            String id = ids[i];
            TextView chip = ui.button(labels[i], id.equals(reportPeriod), () -> {
                if (!id.equals(reportPeriod)) { reportPeriod = id; updateContent(true, false); }
            });
            chip.setSelected(id.equals(reportPeriod));
            chip.setTextSize(13);
            addWeighted(periods, chip, i == 0 ? 0 : 7);
        }
        ui.add(body, periods, 0);
        String key = analyticsKey();
        if (!key.equals(reportKey) || analytics == null) {
            ui.add(body, ui.text("Собираем отчёт…", 15, ui.muted, false), 16);
            if (!key.equals(loadingReportKey)) fetchAnalytics(key);
        } else if (analytics.has("error")) {
            ui.add(body, ui.text(analytics.optString("error"), 15, ui.danger, false), 16);
            ui.add(body, ui.button("Повторить", false, () -> { reportKey = ""; updateContent(true); }), 8);
        } else if (screen == Screen.RECORDS) {
            setting("История смен", Integer.toString(array(analytics, "shifts").length()), () -> showReportHistory(analytics, true));
            setting("Завершённые заказы", Integer.toString(analytics.optInt("rides")), () -> showReportHistory(analytics, false));
        } else showReport(analytics);
        if (screen == Screen.RECORDS) {
            setting("Журнал команд", "", this::showCommandLog);
            ui.add(body, ui.button("Скачать журнал", false, this::saveLog), 12);
        }
    }

    private void showReport(JSONObject report) {
        LinearLayout totals = panel(ui.soft);
        ui.add(totals, ui.text(report.optBoolean("demo") ? "DEMO · После расходов" : "После расходов", 13, ui.muted, true), 0);
        ui.add(totals, ui.text(money(report, "profit"), 38, ui.text, true), 5);
        String expense = report.isNull("cost") ? "Расходы неизвестны" : "Расходы " + money(report, "cost");
        if (report.optInt("estimated_days") > 0) expense += " · часть по км";
        ui.add(totals, ui.text(expense, 12, ui.muted, false), 5);
        ui.add(body, totals, 10);
        setting("Выручка", money(report, "earnings"), null);
        setting("Выручка в час", report.optBoolean("available") && report.isNull("earnings_per_hour") ? "От 15 мин смены" : money(report, "earnings_per_hour"), null);
        setting("Топливо · внесено", money(report, "fuel"), null);
        setting("Расстояние · оценка", report.isNull("distance_m") ? "—" : kilometers(report.optDouble("distance_m")), null);
        if (!report.optBoolean("available")) ui.add(body, ui.text("В этом наборе нет подтверждённых исходов заказов.", 14, ui.muted, false), 10);
        JSONArray series = array(report, "series");
        int high = 0;
        for (int i = 0; i < series.length(); i++) high = Math.max(high, series.optJSONObject(i).optInt("earnings"));
        if (high > 0 && !"day".equals(report.optString("period"))) {
            LinearLayout chart = panel(ui.surface);
            ui.add(chart, ui.text("Выручка по дням", 16, ui.text, true), 0);
            for (int i = 0; i < series.length(); i++) {
                JSONObject day = series.optJSONObject(i);
                int value = day.optInt("earnings");
                if (value == 0) continue;
                String label = day.optString("day") + " · " + money(value);
                ui.add(chart, ui.text(label, 12, ui.muted, false), 8);
                progressBar(chart, high, value, label, 2);
            }
            ui.add(body, chart, 10);
        }
        setting("Расходы за " + report.optString("day"), report.isNull("today_expense") ? "Внести" : "Изменить", () -> editExpenses(report));
        LinearLayout advice = panel(ui.soft);
        ui.add(advice, ui.text(report.optString("tip"), 14, ui.text, false), 0);
        ui.add(advice, ui.button("Разобрать смену", false, () -> {
            navigate(Screen.ASSISTANT);
            command("Разбери смену", null, null);
        }), 8);
        ui.add(body, advice, 10);
    }

    private void showReportHistory(JSONObject report, boolean shifts) {
        JSONArray entries = array(report, shifts ? "shifts" : "orders");
        String[] lines = new String[entries.length()];
        for (int i = 0; i < lines.length; i++) {
            JSONObject item = entries.optJSONObject(i);
            lines[i] = shifts ? "Смена № " + item.optString("shift_id") + "\n" + item.optString("shift_start") + " → " + time(item.optString("shift_end")) :
                    "№ " + item.optString("order_id") + " · " + money(item, "earnings") + "\n" + item.optString("at");
        }
        AlertDialog.Builder popup = dialog().setTitle(shifts ? "История смен" : "Завершённые заказы").setPositiveButton("Закрыть", null);
        popup.setMessage(lines.length > 0 ? String.join("\n\n", lines) : "За выбранный период записей нет.");
        popup.show();
    }

    private void editExpenses(JSONObject report) {
        LinearLayout fields = ui.column();
        ui.pad(fields, 16);
        JSONObject previous = object(report, "today_expense");
        EditText fuel = expenseField(fields, "Топливо, ₽", previous.optString("fuel"));
        EditText other = expenseField(fields, "Другие расходы, ₽", previous.optString("other"));
        AlertDialog prompt = dialog().setTitle("Расходы за день").setView(fields)
                .setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null).create();
        prompt.setOnShowListener(d -> prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (pending) return;
            try {
                JSONObject entry = new JSONObject().put("dataset", report.optString("dataset")).put("shift_id", report.optString("shift_id"))
                        .put("day", report.optString("day")).put("fuel", expenseAmount(fuel)).put("other", expenseAmount(other));
                String period = reportPeriod;
                request(client -> client.expenses(period, entry), result -> {
                    prompt.dismiss();
                    reportKey = "";
                    if (screen == Screen.HISTORY) updateContent(true);
                }, true);
            } catch (NumberFormatException | JSONException problem) { notifyError("Введите сумму от 0 до 100 000 ₽."); }
        }));
        prompt.show();
    }

    private EditText expenseField(LinearLayout layout, String label, String value) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setTypeface(ui.regularFont());
        input.setHint(label);
        input.setText(value);
        ui.add(layout, ui.text(label, 13, ui.muted, false), 8);
        ui.add(layout, input, 0);
        return input;
    }

    private static Object expenseAmount(EditText input) {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return JSONObject.NULL;
        int amount = Integer.parseInt(text);
        if (amount < 0 || amount > 100000) throw new NumberFormatException();
        return amount;
    }

    private void showCommandLog() {
        JSONArray history = array(state, "history");
        StringBuilder text = new StringBuilder();
        for (int i = history.length() - 1; i >= Math.max(0, history.length() - 20); i--) {
            JSONObject entry = history.optJSONObject(i);
            if (entry == null || entry.optString("text").isEmpty()) continue;
            String source = "driver".equals(entry.optString("speaker")) ? "Водитель" : "Помощник";
            if (text.length() > 0) text.append("\n\n");
            text.append(source).append(" · ").append(time(entry.optString("ts"))).append("\n").append(entry.optString("text"));
        }
        dialog().setTitle("Журнал команд").setMessage(text.length() > 0 ? text.toString() : "Команд пока нет.")
                .setPositiveButton("Закрыть", null).show();
    }

    private void showSettings() {
        heading("Заказы", 0);
        setting("Фильтры", "", () -> navigate(Screen.FILTERS));
        setting("Уведомления", "", () -> navigate(Screen.ALERTS));
        heading("Помощник", 20);
        setting("Голос и язык", "Русский", () -> navigate(Screen.VOICE));
        heading("Смена", 20);
        setting("Карта спроса", "", () -> { mapOrderId = null; navigate(Screen.MAP); });
        int goal = object(state, "profile").optInt("earnings_goal");
        setting("Цель выручки", goal > 0 ? money(goal) : "Не задана", () -> navigate(Screen.FILTERS));
        setting("Симулятор", "", () -> navigate(Screen.SHIFT));
        setting("История и журнал", "", () -> navigate(Screen.RECORDS));
        heading("Приложение", 20);
        String theme = preferences.getString("theme", "light");
        setting("Оформление", "system".equals(theme) ? "Как в системе" : dark ? "Тёмное" : "Светлое", this::themeDialog);
        setting("Источник смены", api.isLocal() ? "На устройстве" : "Сервер", this::serverDialog);
        if (api.isLocal()) setting("Ключ карты 2ГИС", api.hasMapKey() ? "Подключён" : "Добавить", this::mapKeyDialog);
    }

    private void showFilters() {
        JSONObject profile = object(state, "profile");
        EditText goal = field("Цель выручки за смену, ₽", profile.optString("earnings_goal", "3000"), InputType.TYPE_CLASS_NUMBER);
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
                patch.put("earnings_goal", numeric(goal, 0));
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
        if (voice.supportsLocalVoice()) {
            setting("Голос помощника", preferences.getInt("voice_speaker", 0) == 1 ? "Мужской" : "Женский", this::voiceDialog);
            setting("Послушать голос", "", voice::previewVoice);
            setting("Активация по слову «Копилот»", wakeEnabled ? "Вкл." : "Выкл.", this::toggleWake);
            ui.add(body, ui.text("Микрофон ждёт слово «Копилот», пока приложение открыто.", 14, ui.muted, false), 8);
        }
        if (scene != null) setting("Автоматические реплики в демо", scene.optBoolean("automatic_replies") ? "Вкл." : "Выкл.", () -> {
            boolean enabled = !scene.optBoolean("automatic_replies");
            request(client -> client.scene("voice", new JSONObject().put("automatic_replies", enabled)), result -> {
                applyScene(result);
                if (!enabled) voice.stopSpeaking();
                updateContent(true);
            }, true);
        });
        setting("Доступ к микрофону", checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                ? "Разрешён" : "Проверить", () -> {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) toggleMic();
        });
        JSONObject diag = object(state, "diagnostics");
        if (!voice.supportsLocalVoice() && array(diag, "stt").length() == 0)
            ui.add(body, ui.text("Сервер распознавания недоступен.", 14, ui.muted, false), 12);
        setting("GigaChat", "Проверить", () -> request(DriveApi::model, this::showAssistantStatus, false));
        if (api.isLocal()) setting("Свой ключ GigaChat", api.hasAssistantKey() ? "Сохранён" : "По желанию", this::assistantKeyDialog);
    }

    private void voiceDialog() {
        dialog().setTitle("Голос помощника").setSingleChoiceItems(new String[]{"Женский", "Мужской"},
                preferences.getInt("voice_speaker", 0), (d, selected) -> {
                    preferences.edit().putInt("voice_speaker", selected).apply();
                    voice.setSpeaker(selected);
                    d.dismiss();
                    updateContent(true);
                }).setNegativeButton("Закрыть", null).show();
    }

    private void assistantKeyDialog() {
        EditText entry = new EditText(this);
        entry.setSingleLine(true);
        entry.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        entry.setHint("Ключ авторизации");
        entry.setTypeface(ui.regularFont());
        LinearLayout fields = ui.column();
        ui.pad(fields, 18);
        ui.add(fields, entry, 0);
        AlertDialog.Builder options = dialog().setTitle("GigaChat").setView(fields)
                .setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null);
        if (api.hasAssistantKey()) options.setNeutralButton("Удалить ключ", (dialog, which) -> saveAssistantKey(""));
        AlertDialog prompt = options.create();
        prompt.setOnShowListener(event -> prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String key = entry.getText().toString().replaceAll("[\\s\u00a0]+", "");
            if (key.isEmpty()) { entry.setError("Вставьте ключ авторизации"); return; }
            int middle = key.length() / 2;
            if (key.length() % 2 == 0 && key.substring(0, middle).equals(key.substring(middle))) key = key.substring(0, middle);
            prompt.dismiss();
            saveAssistantKey(key);
        }));
        prompt.show();
    }

    private void saveAssistantKey(String key) {
        request(client -> { client.setAssistantKey(key); return client.model(); }, status -> {
            showAssistantStatus(status);
            updateContent(true);
            refresh();
        }, true);
    }

    private void showAssistantStatus(JSONObject status) {
        String model = status.optString("model", "");
        if ("ready".equals(status.optString("status")) && !model.isEmpty()) notifyResult("Подключено · " + model);
        else notifyError(status.optString("error", "GigaChat недоступен. Проверьте подключение."));
    }

    private void toggleWake() {
        if (!wakeEnabled && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, WAKE_PERMISSION);
        } else setWake(!wakeEnabled);
    }

    private void setWake(boolean enabled) {
        wakeEnabled = enabled;
        preferences.edit().putBoolean("wake_enabled", enabled).apply();
        voice.stop();
        armWake();
        updateContent(true);
    }

    private void armWake() {
        if (wakeEnabled && foreground && state != null && voice.supportsLocalVoice() &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) voice.startWake(false);
    }

    private void startMic() {
        if (wakeEnabled && voice.supportsLocalVoice()) voice.startWake(true);
        else voice.start();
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
        if (!object(state, "diagnostics").optBoolean("demo_only", true)) setting("Импортировать ZIP", "", this::pickArchive);
    }

    private String shiftTime() {
        String value = state.optString("now");
        return value.length() >= 19 ? value.substring(11, 19) : time(value);
    }

    private void toggleMic() {
        if (voiceState == DriverVoice.State.THINKING) {
            if (voice.isListening()) voice.stop();
            return;
        }
        if (voiceState == DriverVoice.State.SPEAKING || voiceState == DriverVoice.State.PREPARING_REPLY) {
            voice.stopSpeaking();
            if (voice.isListening()) {
                if (voiceState == DriverVoice.State.WAITING_WAKE) startMic();
                return;
            }
        } else if (voiceState == DriverVoice.State.WAITING_WAKE) {
            startMic();
            return;
        } else if (voice.isListening() || voiceState == DriverVoice.State.STARTING) {
            if (wakeEnabled) voice.returnToWake();
            else voice.stop();
            if ("Слушаю".equals(captionTitle)) caption = "";
            updateVoiceView();
            return;
        }
        if (state == null) { onVoiceError("Дождитесь подключения к смене."); return; }
        if (!voice.supportsLocalVoice() && array(object(state, "diagnostics"), "stt").length() == 0) {
            onVoiceError("Распознавание на сервере недоступно.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION);
        } else startMic();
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
        boolean showMic = screen == Screen.LIVE || screen == Screen.BID || screen == Screen.ASSISTANT || screen == Screen.VOICE ||
                voiceState != DriverVoice.State.IDLE;
        micButton.setVisibility(showMic ? View.VISIBLE : View.GONE);
        if (showMic) {
            String button;
            switch (voiceState) {
                case STARTING: button = "Подключаю микрофон…"; break;
                case WAITING_WAKE: button = "Жду «Копилот»"; break;
                case LISTENING: button = "Микрофон включён"; break;
                case CAPTURING: button = "Слышу вас"; break;
                case TRANSCRIBING: button = "Распознаю команду…"; break;
                case THINKING: button = "Готовлю ответ…"; break;
                case PREPARING_REPLY: button = "Озвучиваю ответ…"; break;
                case SPEAKING: button = "Прервать ответ"; break;
                default: button = screen == Screen.BID ? "Скажите сумму ставки" : "Голосовой помощник";
            }
            micLabel.setText(button);
            boolean active = voiceState != DriverVoice.State.IDLE;
            if (micButton.isSelected() != active) {
                micButton.setSelected(active);
                ui.enter(micIcon);
            }
            if (voiceState == DriverVoice.State.SPEAKING || voiceState == DriverVoice.State.PREPARING_REPLY) micButton.setContentDescription("Прервать ответ");
            else if (voiceState == DriverVoice.State.THINKING) micButton.setContentDescription(voice.isListening() ? "Выключить микрофон. " + button : button);
            else if (voiceState == DriverVoice.State.WAITING_WAKE) micButton.setContentDescription("Жду слово «Копилот». Нажмите, чтобы сказать команду");
            else if (voiceState != DriverVoice.State.IDLE) micButton.setContentDescription(wakeEnabled ? "Вернуться к ожиданию слова" : "Выключить микрофон. " + button);
            else micButton.setContentDescription("Включить микрофон");
        }
        String label = captionTitle, text = caption;
        if (text.isEmpty()) {
            label = "Субтитры";
            switch (voiceState) {
                case WAITING_WAKE: label = "Помощник"; text = "Скажите «Копилот»"; break;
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
        if (code == MIC_PERMISSION || code == WAKE_PERMISSION) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                if (code == WAKE_PERMISSION) setWake(true);
                else if (foreground) startMic();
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
                navigate(Screen.LIVE);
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
        url.setTypeface(ui.regularFont());
        if (api.isLocal()) url.setHint("https://ваш-сервер");
        else url.setText(api.baseUrl());
        LinearLayout layout = ui.column();
        ui.pad(layout, 18);
        ui.add(layout, url, 0);
        AlertDialog.Builder options = dialog().setTitle("Свой сервер").setView(layout)
                .setNegativeButton("Отмена", null).setPositiveButton("Подключиться", null);
        if (getApplication() instanceof DriveApi.DeviceProvider && !api.isLocal()) {
            options.setNeutralButton("На устройстве", (d, which) -> {
                preferences.edit().putBoolean("offline_server_enabled", false).apply();
                navigate(Screen.LIVE);
                openServer(null);
            });
        }
        AlertDialog dialog = options.create();
        dialog.setOnShowListener(event -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            try {
                String address = new DriveApi(url.getText().toString().trim()).baseUrl();
                preferences.edit().putString("server", address).putBoolean("offline_server_enabled", true).apply();
                dialog.dismiss();
                navigate(Screen.LIVE);
                openServer(address);
            } catch (IllegalArgumentException invalid) { url.setError("Введите корректный HTTPS-адрес."); }
        }));
        dialog.show();
    }

    private void mapKeyDialog() {
        EditText key = new EditText(this);
        key.setSingleLine(true);
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setHint("Ключ Raster Tiles API");
        LinearLayout fields = ui.column();
        ui.pad(fields, 18);
        ui.add(fields, ui.text("Ключ хранится на этом устройстве. Для карты 2ГИС нужен интернет.", 14, ui.muted, false), 0);
        ui.add(fields, key, 7);
        dialog().setTitle("Карта 2ГИС").setView(fields).setNegativeButton("Отмена", null)
                .setNeutralButton("Отключить", (d, which) -> { api.setMapKey(""); updateContent(true); refresh(); })
                .setPositiveButton("Сохранить", (d, which) -> {
                    String value = key.getText().toString().trim();
                    if (value.length() > 128 || !value.matches("[A-Za-z0-9_-]+")) {
                        notifyError("Введите ключ Raster Tiles API.");
                        return;
                    }
                    api.setMapKey(value);
                    updateContent(true);
                    refresh();
                }).show();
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
            case RECORDS:
            case SHIFT: navigate(Screen.SETTINGS); break;
            case VOICE: navigate(voiceBack); break;
            case ASSISTANT: navigate(sceneAssistant ? sceneChatBack : assistantBack); break;
            case RIDE: if (demoRide == null || !demoRide.collapseMap()) navigate(Screen.DEMO); break;
            case SETTINGS: navigate(Screen.PROFILE); break;
            case LIVE: super.onBackPressed(); break;
            default: navigate(Screen.LIVE);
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
        field.setTypeface(ui.regularFont());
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
