package ru.drivecopilot.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/** Separate native screen for the fixed-speed contest. The case stays inside the app. */
public final class CompetitionActivity extends Activity implements DriverVoice.Listener {
    private static final int IMPORT = 481, EXPORT = 482, MICROPHONE = 483;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ArrayList<JSONObject> sources = new ArrayList<>();
    private DriveApi api;
    private DriverVoice voice;
    private DriverUi ui;
    private LinearLayout content;
    private TextView status, clock, utterance, start, retry;
    private LinearLayout orders;
    private Spinner selector;
    private JSONObject run;
    private DriverVoice.State voiceState = DriverVoice.State.IDLE;
    private boolean foreground, busy, refreshing, microphoneChecked, testingSound, soundChecked, resumedMic;
    private String phrase = "", problem = "", currentSpeech = "", visibleOrders = "";
    private final Runnable tick = this::refresh;

    @Override public void onCreate(Bundle restored) {
        super.onCreate(restored);
        if (!(getApplication() instanceof DriveApi.DeviceProvider)) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        api = ((DriveApi.DeviceProvider) getApplication()).openDevice();
        voice = new DriverVoice(this, api, this);
        voice.setRecognitionProvider("vosk");
        visual();
        request(() -> api.competition("setup",null), data -> {
            readSources(data.optJSONArray("sources"));
            apply(data.optJSONObject("run"));
            if (running() && hasMic()) voice.start();
        });
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        if (voice != null) {
            voice.prepareSpeech(true);
            if (resumedMic && hasMic()) voice.start();
        }
        refresh();
    }

    @Override protected void onPause() {
        foreground = false;
        main.removeCallbacks(tick);
        if (voice != null) {
            resumedMic = running() && voice.isListening();
            voice.stop();
            voice.stopSpeaking();
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (voice != null) voice.shutdown();
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        visual();
    }

    private void visual() {
        String theme = DriverUi.theme(DriverLocale.settings(this));
        ui = new DriverUi(this,!theme.equals("light"),theme.equals("night"));
        getWindow().setStatusBarColor(ui.background);
        getWindow().setNavigationBarColor(ui.background);
        getWindow().getDecorView().setSystemUiVisibility(theme.equals("light")
                ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(ui.background);
        scroll.setOnApplyWindowInsetsListener(DriverUi::applySafeInsets);
        scroll.setFillViewport(true);
        content = ui.column();
        content.setBackgroundColor(ui.background);
        content.setPadding(ui.dp(16),ui.dp(16),ui.dp(16),ui.dp(20));
        scroll.addView(content);
        setContentView(scroll);
        render();
    }

    private void render() {
        content.removeAllViews();
        visibleOrders = "";
        status = ui.text("",16,ui.text,true);
        status.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        clock = ui.text("",21,ui.text,true);
        utterance = ui.text("",16,ui.text,false);
        utterance.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        selector = null;
        start = retry = null;
        orders = null;
        ui.add(content,ui.text("Полуфинал Drivee",28,ui.text,true),0);
        if (running()) {
            ui.add(content,clock,10);
            ui.add(content,status,10);
            ui.add(content,utterance,10);
            orders = ui.column();
            ui.add(content,orders,12);
            if (!voice.isListening()) ui.add(content,ui.button("Включить микрофон",true,this::startMic),8);
        } else {
            if (run != null) {
                ui.add(content,ui.button(run.optString("phase").equals("saved") ? "Скачать частичный log.csv" :
                        "Скачать log.csv",true,this::saveLog),10);
                if (run.optBoolean("recoverable")) {
                    retry = ui.button("Перезапустить один раз",false,()->start(true));
                    ui.add(content,retry,8);
                }
            }
            ui.add(content,ui.text("10 минут на скорости 1×",15,ui.muted,false),12);
            selector = new Spinner(this);
            fillSelector();
            selector.setMinimumHeight(ui.dp(48));
            ui.add(content,selector,8);
            ui.add(content,ui.button("Импортировать ZIP смены",false,this::pickArchive),8);
            ui.add(content,ui.button("Проверить микрофон",false,this::startMic),8);
            ui.add(content,ui.button("Проверить звук",false,()->{
                problem = "";
                testingSound = true;
                soundChecked = false;
                voice.previewVoice();
                update();
            }),8);
            ui.add(content,status,10);
            ui.add(content,utterance,8);
            start = ui.button("Начать смену",true,()->start(false));
            ui.add(content,start,12);
        }
        update();
    }

    private void fillSelector() {
        if (selector == null) return;
        ArrayList<String> labels = new ArrayList<>();
        for (JSONObject source : sources)
            labels.add((source.optBoolean("training")?"Тренировочная ":"Импортированная ")+source.optString("shift"));
        selector.setPopupBackgroundDrawable(ui.shape(ui.surface,12,true));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,android.R.layout.simple_spinner_item,labels) {
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                return themeChoice(super.getView(position,recycled,parent));
            }
            @Override public View getDropDownView(int position, View recycled, ViewGroup parent) {
                return themeChoice(super.getDropDownView(position,recycled,parent));
            }
            private View themeChoice(View view) {
                ((TextView) view).setTextColor(ui.text);
                return view;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        selector.setAdapter(adapter);
    }

    private void readSources(JSONArray values) {
        if (values == null) return;
        for (int i=0;i<values.length();i++) {
            JSONObject item = values.optJSONObject(i);
            if (item != null && sources.stream().noneMatch(source -> source.optString("dataset").equals(item.optString("dataset"))
                    && source.optString("shift").equals(item.optString("shift")))) sources.add(item);
        }
    }

    private void update() {
        if (status == null) return;
        if (problem.isEmpty()) {
            if (voiceState == DriverVoice.State.CAPTURING || voiceState == DriverVoice.State.LISTENING) status.setText("Слушаю");
            else if (voiceState == DriverVoice.State.SPEAKING) status.setText("Озвучиваю");
            else if (busy || voiceState == DriverVoice.State.TRANSCRIBING || voiceState == DriverVoice.State.PREPARING_REPLY)
                status.setText("Обрабатываю");
            else status.setText("Микрофон выключен");
        } else status.setText(problem);
        utterance.setText(phrase);
        if (running()) {
            int seconds = run.optInt("seconds");
            clock.setText(String.format(Locale.ROOT,"%02d:%02d / 10:00",seconds/60,seconds%60));
            fillOrders();
        }
        boolean ready = !busy && microphoneChecked && soundChecked && voice != null && voice.isListening();
        if (start != null) {
            boolean canStart = ready && !sources.isEmpty() && selector.getSelectedItemPosition() >= 0
                    && (run == null || !run.optString("phase").equals("saved") || run.optInt("seconds")>=600);
            start.setEnabled(canStart);
            start.setAlpha(canStart ? 1f : .45f);
        }
        if (retry != null) {
            retry.setEnabled(ready);
            retry.setAlpha(ready ? 1f : .45f);
        }
    }

    private void fillOrders() {
        JSONArray feed = run.optJSONArray("feed");
        JSONArray notifications = run.optJSONArray("notifications");
        String identity = String.valueOf(feed)+notifications+run.optString("decisions");
        if (orders == null || identity.equals(visibleOrders)) return;
        visibleOrders = identity;
        orders.removeAllViews();
        ui.add(orders,ui.text("Лента заказов",20,ui.text,true),0);
        if (feed == null || feed.length()==0) ui.add(orders,ui.text("Сейчас заказов нет",15,ui.muted,false),10);
        addOffers(feed,false);
        addOffers(notifications,true);
    }

    private void addOffers(JSONArray offers, boolean notice) {
        if (offers == null || offers.length()==0) return;
        if (notice) ui.add(orders,ui.text("Уведомления",17,ui.text,true),12);
        for (int i=0;i<offers.length();i++) {
            JSONObject order = offers.optJSONObject(i);
            if (order==null) continue;
            String id = order.optString("id");
            String fare = order.isNull("fare") ? "" : " · "+order.optLong("fare")+" ₽";
            LinearLayout card = ui.card(ui.surface);
            ui.add(card,ui.text("Заказ "+id+fare,16,ui.text,true),0);
            if (!order.isNull("origin") || !order.isNull("destination"))
                ui.add(card,ui.text(order.optString("origin","")+" → "+order.optString("destination",""),14,ui.muted,false),4);
            JSONObject changes = run.optJSONObject("decisions");
            JSONObject decision = changes==null?null:changes.optJSONObject(id);
            if (decision!=null) {
                String label = "accept".equals(decision.optString("action")) ? "Принят" :
                    "skip".equals(decision.optString("action")) ? "Пропущен" : "Ставка "+decision.optLong("bid")+" ₽";
                ui.add(card,ui.text(label,14,ui.accentText,true),5);
            }
            ui.add(orders,card,7);
        }
    }

    private boolean running() { return run!=null && run.optString("phase").equals("running"); }
    private boolean hasMic() { return checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED; }
    private static JSONObject fields(Object... values) {
        try { return DriveApi.fields(values); }
        catch (IOException unexpected) { throw new IllegalStateException("Invalid native contest arguments",unexpected); }
    }

    private JSONObject key() { return fields("id",run.optString("id")); }

    private void startMic() {
        if (!hasMic()) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},MICROPHONE);
        else {
            problem = "";
            voice.start();
            if (!running()) phrase = "Скажите «проверка микрофона».";
            else render();
            update();
        }
    }

    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] grants) {
        super.onRequestPermissionsResult(code,permissions,grants);
        if (code==MICROPHONE) {
            if (hasMic()) startMic();
            else onVoiceError("Разрешите микрофон в настройках Android.");
        }
    }

    private void start(boolean restore) {
        if (busy || !microphoneChecked || !soundChecked || !voice.isListening()) return;
        if (!restore && (selector==null || selector.getSelectedItemPosition()<0)) return;
        JSONObject source = restore?null:sources.get(selector.getSelectedItemPosition());
        int offset = OffsetDateTime.now().getOffset().getTotalSeconds()/60;
        JSONObject body = restore?key():fields("dataset",source.optString("dataset"),"shift",source.optString("shift"),"offset_min",offset);
        request(()->api.competition(restore?"restart":"start",body), data -> {
            phrase = "";
            currentSpeech = "";
            apply(data);
            refresh();
        });
    }

    private void apply(JSONObject data) {
        String before = run==null?"":run.optString("phase");
        run = data;
        if (running()) {
            if (!before.equals("running")) render();
            update();
            JSONArray pending = run.optJSONArray("pending");
            if (pending!=null && pending.length()>0 && !busy) speak(pending.optJSONObject(0));
        } else {
            if (before.equals("running")) {
                voice.stopSpeaking();
                voice.stop();
                microphoneChecked = false;
            }
            render();
        }
    }

    private void refresh() {
        main.removeCallbacks(tick);
        if (!foreground || !running() || refreshing) return;
        if (busy) { main.postDelayed(tick,400); return; }
        refreshing = true;
        JSONObject id = key();
        worker.execute(()->{
            try {
                JSONObject next = api.competition("state",id);
                main.post(()->{if (foreground && running() && key().optString("id").equals(id.optString("id"))) apply(next);});
            } catch (IOException error) { main.post(()->onVoiceError(error.getMessage())); }
            finally { main.post(()->{refreshing=false; if (foreground && running()) main.postDelayed(tick,400);}); }
        });
    }

    private void speak(JSONObject item) {
        if (!foreground || item==null || !running() || voice.hasPlayback() || !voice.isListening()
                || voiceState==DriverVoice.State.CAPTURING || voiceState==DriverVoice.State.TRANSCRIBING) return;
        String id = "semi-"+run.optString("id")+"-"+item.optString("id");
        if (!id.equals(currentSpeech)) {
            currentSpeech=id;
            voice.speak(id,item.optString("text"));
        }
    }

    @Override public void onVoiceState(DriverVoice.State stage) {
        voiceState=stage;
        if (testingSound && stage==DriverVoice.State.SPEAKING) {
            soundChecked=true;
            testingSound=false;
        }
        if (stage==DriverVoice.State.CAPTURING && foreground) {
            problem = "";
            if (running()) {
                JSONObject id = key();
                worker.execute(()->{
                    try { api.competition("hearing",id); }
                    catch (IOException ignored) { /* The voice command still checks the run before acting. */ }
                });
            }
        }
        update();
    }

    @Override public void onTranscript(String text,String at) {
        if (!foreground) return;
        if (!running()) {
            microphoneChecked = text.trim().length()>=5;
            phrase = "Распознано: "+text;
            update();
            return;
        }
        if (busy || text.trim().length()<2) return;
        phrase = text;
        voice.stopSpeaking();
        voice.setAwaitingReply(true);
        int interval=Math.max(0,(int)Math.min(30_000,java.time.Duration.between(Instant.parse(at),Instant.now()).toMillis()));
        JSONObject body=fields("id",run.optString("id"),"text",text,"at",at,"stt_ms",interval,
                "turn",UUID.randomUUID().toString().replace("-",""));
        request(()->api.competition("command",body), data -> {
            if (data.optJSONObject("reply")!=null) phrase=data.optJSONObject("reply").optString("text");
            voice.setAwaitingReply(false);
            speak(data.optJSONObject("speech"));
        });
    }

    @Override public void onVoiceError(String message) {
        if (!foreground) return;
        problem=message==null?"Не удалось выполнить действие.":message;
        update();
    }

    private void pickArchive() {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE),IMPORT);
    }

    private void saveLog() {
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/csv")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"log.csv"),EXPORT);
    }

    @Override protected void onActivityResult(int code,int result,Intent data) {
        super.onActivityResult(code,result,data);
        if(result!=RESULT_OK || data==null || data.getData()==null)return;
        if(code==IMPORT) request(()->{
            try(InputStream input = getContentResolver().openInputStream(data.getData())) {
                if(input==null)throw new IOException("Архив не открылся.");
                return api.importCompetition(input);
            }
        }, reply -> {
            readSources(reply.optJSONArray("sources"));
            fillSelector();
            if(selector!=null && !sources.isEmpty()) selector.setSelection(sources.size()-1);
        });
        else if(code==EXPORT && run!=null) {
            String id=run.optString("id");
            request(()->{
                byte[] csv=api.competitionLog(id);
                try(OutputStream output=getContentResolver().openOutputStream(data.getData())) {
                    if(output==null)throw new IOException("Файл не открылся.");
                    output.write(csv);
                }
                return new JSONObject();
            }, ignored -> phrase="Журнал сохранён.");
        }
    }

    private interface Operation { JSONObject execute() throws IOException; }

    private void request(Operation operation,java.util.function.Consumer<JSONObject> complete) {
        if (busy || isFinishing()) return;
        busy=true;
        problem="";
        update();
        worker.execute(()-> {
            try {
                JSONObject result=operation.execute();
                main.post(()->{
                    if(isDestroyed()) return;
                    busy=false;
                    complete.accept(result);
                    update();
                });
            } catch(IOException error) {
                main.post(()->{
                    if(isDestroyed()) return;
                    busy=false;
                    voice.setAwaitingReply(false);
                    onVoiceError(error.getMessage());
                });
            }
        });
    }
}
