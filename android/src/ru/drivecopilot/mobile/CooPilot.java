package ru.drivecopilot.mobile;

import android.Manifest;
import android.view.View;
import android.widget.LinearLayout.LayoutParams;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.Context;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import org.json.*;
import java.util.Locale;
import java.util.UUID;
import java.time.Instant;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;

final class CooPilot implements DriverVoice.Listener {
    private static final int MAX_QUESTION=1000, MAX_ANSWER=4096;
    private static final long QUESTION_TIMEOUT_MS=8_000;
    private static final long CLOUD_VOICE_START_MS=3_200;
    static final String WAKE_PREF="coo_wake_enabled";
    static final String SPEECH_PREF="coo_speech_enabled";
    static final String SPEAKER_PREF="coo_voice_speaker";
    static final String SPEECH_SPEED_PREF="coo_voice_speed";
    static final String WAKE_NAME_PREF="coo_wake_name";
    static final String ON_DEVICE_VOICE_PREF="coo_local_voice";

    private final DriverShiftActivity host;
    private final DriverVoice voice;

    private final CooConnection server;
    private final CooOrb orb;
    private final DriverUi ui;
    private final DriverLocale language;
    private final TextView status;
    private final FrameLayout stage;
    private final ScrollView transcript;
    private final LinearLayout messages;
    private final LinearLayout chat;
    private final LinearLayout confirmation;
    private final View letterKeys;
    private final FrameLayout send;
    private final FrameLayout mic;
    private final FrameLayout drivingMic;
    private final View mode;
    private final EditText input;
    private final ExecutorService worker=Executors.newFixedThreadPool(2);
    private final SharedPreferences store;
    private final SharedPreferences voiceStore;
    private final JSONArray history;
    private final boolean simulated;
    private final boolean voiceAllowed;
    private final boolean wakeEnabled;
    private final String wakeName;
    private final float speed;
    private volatile int generation;
    private CooConnection.Call call;
    private CooConnection.Call warmup;
    private Future<?> task;
    private Runnable questionDeadline;
    private Runnable voiceDeadline;
    private String captureToken;
    private volatile String audibleContext;
    private Action pending;
    private String pendingToken;
    private DriverVoice.State voiceState=DriverVoice.State.IDLE;
    private boolean busy, closed, fishAvailable, foreground=true, localReply;
    private boolean requestingPermission, manualPermission;
    private boolean automaticCapture;
    private boolean keyboardVisible;
    private static final Pattern BID=Pattern.compile("(?:предложи|поставь|измени|поменяй|установи)(?: цену| ставку)?(?: на| за)? (.+?)(?: рублей| рубля| рубль| ?₽)?");

    CooPilot(DriverShiftActivity host,DriverUi ui,DriveApi api,LinearLayout body,boolean simulated){
        this.host=host;this.ui=ui;this.simulated=simulated;
        language=ui.language;
        voiceAllowed=!language.isSakha();
        store=host.getSharedPreferences(simulated?"coo-demo":"coo-driver",0);
        voiceStore=host.getSharedPreferences("driver-work",Context.MODE_PRIVATE);
        wakeEnabled=voiceAllowed && voiceStore.getBoolean(WAKE_PREF,true);
        wakeName=DriverVoice.safeWakeName(voiceStore.getString(WAKE_NAME_PREF,DriverVoice.DEFAULT_WAKE));
        speed=DriverVoice.safeSpeed(voiceStore.getFloat(SPEECH_SPEED_PREF,1f));
        JSONArray saved;
        try{saved=new JSONArray(store.getString("turns","[]"));}catch(JSONException bad){saved=new JSONArray();}
        history=saved;
        server=host.assistantServer();
        voice=new DriverVoice(host,api,this);
        voice.setSpeaker(voiceStore.getInt(SPEAKER_PREF,0));
        voice.setWakeName(wakeName);
        voice.setSpeed(speed);
        if(voiceAllowed)voice.prepareSpeech(voiceStore.getBoolean(SPEECH_PREF,true));
        android.graphics.drawable.GradientDrawable backdrop=new android.graphics.drawable.GradientDrawable();
        backdrop.setGradientType(android.graphics.drawable.GradientDrawable.RADIAL_GRADIENT);
        backdrop.setColors(new int[]{ui.soft,ui.background});
        backdrop.setGradientRadius(ui.dp(215));
        backdrop.setGradientCenter(.5f,.43f);
        body.setBackground(backdrop);
        body.setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8));
        LinearLayout policy=ui.row();
        policy.setBackground(ui.shape(ui.surface,14,true));
        policy.setMinimumHeight(ui.dp(44));
        policy.setPadding(ui.dp(12),0,ui.dp(12),0);
        policy.addView(ui.icon("wave",ui.accentInk),new LayoutParams(ui.dp(18),ui.dp(18)));
        TextView policyLabel=ui.text(host.pilotModeName(),13,ui.text,true);
        policyLabel.setPadding(ui.dp(8),0,0,0);
        policy.addView(policyLabel);
        mode=policy;
        body.addView(mode);

        stage=new FrameLayout(host);
        body.addView(stage,new LayoutParams(-1,0,1));
        LinearLayout center=ui.column();
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        stage.addView(center,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER));
        orb=new CooOrb(host,ui);
        center.addView(orb,new LayoutParams(ui.dp(124),ui.dp(124)));

        status=ui.text(idleStatus(),16,ui.text,true);
        status.setGravity(Gravity.CENTER);
        status.setPadding(ui.dp(24),0,ui.dp(24),0);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LayoutParams statusSize=new LayoutParams(-1,-2);
        statusSize.bottomMargin=ui.dp(8);
        center.addView(status,statusSize);

        drivingMic=actionIcon("mic",msg(R.string.driver_speak),true,this::microphone);
        LayoutParams drivingMicSize=new LayoutParams(ui.dp(60),ui.dp(60));
        drivingMicSize.gravity=Gravity.CENTER_HORIZONTAL;
        drivingMicSize.bottomMargin=ui.dp(16);
        body.addView(drivingMic,drivingMicSize);

        chat=ui.column();
        transcript=new ScrollView(host);
        transcript.setFocusable(false);
        transcript.setVerticalScrollBarEnabled(false);
        messages=ui.column();
        transcript.addView(messages);
        body.addView(transcript,new LayoutParams(-1,0,1));
        body.addView(chat,new LayoutParams(-1,-2));
        for(int i=0;i<history.length();i++){
            JSONObject turn=history.optJSONObject(i);
            if(turn!=null){
                bubble(turn.optString("q"),true);
                appendAnswer(turn.optString("a"),turn.optString("source"),turn.optString("id"),
                        turn.optString("language",DriverLocale.RUSSIAN),turn.optString("context",""));
            }
        }

        confirmation=ui.row();
        confirmation.addView(ui.button(msg(R.string.driver_confirm),true,
            ()->confirm(true,msg(R.string.driver_confirmed_action),host.orderToken(),null)),new LayoutParams(0,-2,1));
        LayoutParams cancelSize=new LayoutParams(0,-2,1);
        cancelSize.leftMargin=ui.dp(6);
        confirmation.addView(ui.button(msg(R.string.driver_cancel),false,
            ()->confirm(false,msg(R.string.driver_cancel),host.orderToken(),null)),cancelSize);
        chat.addView(confirmation);
        confirmation.setVisibility(View.GONE);

        input=new EditText(host);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(1);
        input.setMaxLines(4);
        input.setTextSize(16);
        input.setTypeface(ui.regularFont());
        language.configure(input);
        input.setTextColor(ui.text);
        input.setHintTextColor(ui.muted);
        input.setHint(msg(R.string.driver_message));
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setMinHeight(ui.dp(48));
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setPadding(ui.dp(12),ui.dp(8),ui.dp(12),ui.dp(8));
        input.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        LinearLayout composer=ui.column();
        LinearLayout row=ui.row();
        row.setBackground(ui.shape(ui.surface,24,true));
        row.setPadding(ui.dp(3),ui.dp(3),ui.dp(3),ui.dp(3));
        mic=actionIcon("mic",msg(R.string.driver_speak),true,this::microphone);
        row.addView(mic,new LayoutParams(ui.dp(48),ui.dp(48)));
        row.addView(input,new LayoutParams(0,-2,1));
        send=actionIcon("up",msg(R.string.driver_send),false,this::typed);
        row.addView(send,controlSize());
        composer.addView(row);
        letterKeys=ui.addSakhaKeys(composer,input);
        LayoutParams rowSize=new LayoutParams(-1,-2);rowSize.topMargin=ui.dp(8);chat.addView(composer,rowSize);
        input.setOnEditorActionListener((v,id,event)->{if(id!=EditorInfo.IME_ACTION_SEND)return false;typed();return true;});
        driving(host.drivingRestricted());
    }

    private String msg(int id, Object... args){return language.get(id,args);}

    private String idleStatus(){
        if(host.drivingRestricted())return msg(voiceAllowed ? R.string.driver_press_mic : R.string.driver_driving_sah);
        return msg(voiceAllowed ? R.string.driver_mic_disabled : R.string.driver_voice_sah_text_only);
    }

    void driving(boolean restricted){
        input.setVisibility(restricted?View.GONE:View.VISIBLE);
        send.setVisibility(restricted?View.GONE:View.VISIBLE);
        if(letterKeys!=null)letterKeys.setVisibility(restricted?View.GONE:View.VISIBLE);
        confirmation.setVisibility(!restricted && pending!=null?View.VISIBLE:View.GONE);
        mode.setVisibility(restricted||keyboardVisible?View.GONE:View.VISIBLE);
        chat.setVisibility(restricted?View.GONE:View.VISIBLE);
        showConversation();
        updateMic();
        if(restricted){
            hideKeyboard();
            input.clearFocus();
        }
        if(!busy && !voice.isListening())status.setText(idleStatus());
    }

    void keyboardVisible(boolean visible){
        if(keyboardVisible==visible)return;
        keyboardVisible=visible;
        mode.setVisibility(visible||host.drivingRestricted()?View.GONE:View.VISIBLE);
        stage.setVisibility(visible?View.GONE:View.VISIBLE);
        showConversation();
    }

    private void updateMic(){
        boolean restricted=host.drivingRestricted();
        mic.setVisibility(!restricted && (voiceAllowed||busy)?View.VISIBLE:View.GONE);
        drivingMic.setVisibility(restricted && voiceAllowed?View.VISIBLE:View.GONE);
        String icon=busy?"stop":"mic";
        String description=msg(busy?R.string.driver_stop:R.string.driver_speak);
        setIcon(mic,icon,ui.accentText,22);
        setIcon(drivingMic,icon,ui.accentText,24);
        mic.setContentDescription(description);
        drivingMic.setContentDescription(description);
    }
    void shiftChanged(){
        String live=host.orderToken();
        if(audibleContext!=null && !live.equals(audibleContext)){
            cancelTurn();
            ready();
        }else if(pending!=null && !live.equals(pendingToken)){
            cancelTurn();
            bubble(msg(R.string.driver_context_cancelled),false);
            ready();
        }else if(voiceState==DriverVoice.State.WAITING_WAKE && !live.equals(captureToken)){
            voice.stop();
            ready();
        }
    }

    private LayoutParams controlSize(){
        LayoutParams size=new LayoutParams(ui.dp(48),ui.dp(48));
        size.setMarginStart(ui.dp(6));
        return size;
    }

    private void showConversation(){
        boolean hasMessages=!host.drivingRestricted() && messages.getChildCount()>0;
        transcript.setVisibility(hasMessages||keyboardVisible?View.VISIBLE:View.GONE);
        LayoutParams size=(LayoutParams)stage.getLayoutParams();
        int height=hasMessages?LayoutParams.WRAP_CONTENT:0;
        stage.setMinimumHeight(hasMessages?ui.dp(96):0);
        if(size.height!=height){
            size.height=height;
            size.weight=hasMessages?0:1;
            stage.setLayoutParams(size);
        }
        int orbDiameter=ui.dp(hasMessages?50:124);
        LayoutParams orbSize=(LayoutParams)orb.getLayoutParams();
        if(orbSize.width!=orbDiameter){
            orbSize.width=orbSize.height=orbDiameter;
            orb.setLayoutParams(orbSize);
        }
    }

    private FrameLayout actionIcon(String name,String description,boolean primary,Runnable action){
        FrameLayout button=new FrameLayout(host);
        setIcon(button,name,primary?ui.accentText:ui.text);
        button.setContentDescription(description);
        ui.tappable(button,primary?ui.accent:ui.raised,24,false,action);
        return button;
    }

    private void setIcon(FrameLayout button,String name,int color){
        setIcon(button,name,color,23);
    }

    private void setIcon(FrameLayout button,String name,int color,int size){
        button.removeAllViews();
        FrameLayout.LayoutParams iconSize=new FrameLayout.LayoutParams(ui.dp(size),ui.dp(size),Gravity.CENTER);
        button.addView(ui.icon(name,color),iconSize);
    }

    private void bubble(String text,boolean driver){
        bubble(text,driver,"");
    }

    private void bubble(String text,boolean driver,String source){
        addBubble(text,driver,source,null);
    }

    private void appendAnswer(String text,String source,String id,String answerLanguage,String token){
        Runnable replay=canSpeak(answerLanguage) && !id.isEmpty() ? ()->{
            if(host.drivingRestricted() || (!token.isEmpty() && !host.orderToken().equals(token)))return;
            cancelTurn();
            speakLocal(id,text,token);
        } : null;
        addBubble(text,false,source,replay);
    }

    private void addBubble(String text,boolean driver,String source,Runnable replay){
        TextView message=ui.text(text,16,ui.text,false);
        message.setAccessibilityLiveRegion(driver?View.ACCESSIBILITY_LIVE_REGION_NONE:View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout turn=ui.column();
        turn.setBackground(ui.shape(driver?ui.soft:ui.raised,16,false));
        turn.setPadding(ui.dp(11),ui.dp(7),ui.dp(11),ui.dp(7));
        turn.addView(message,new LayoutParams(driver?-2:-1,-2));
        if("Устройство".equals(source))turn.addView(ui.text(msg(R.string.driver_local_data),11,ui.muted,false));
        else if(source.matches("(?i)(gigachat|qwen)[A-Za-z0-9._:-]{0,56}"))turn.addView(ui.text(source,11,ui.muted,false));
        if(replay!=null)turn.addView(actionIcon("speaker",msg(R.string.driver_voice_retry),false,replay),
                new LayoutParams(ui.dp(48),ui.dp(48)));
        LayoutParams size=new LayoutParams(driver?-2:-1,-2);
        size.gravity=driver?Gravity.END:Gravity.START;
        size.setMarginStart(driver?ui.dp(28):0);
        size.setMarginEnd(driver?0:ui.dp(12));
        size.bottomMargin=ui.dp(6);
        messages.addView(turn,size);
        if(messages.getChildCount()>80)messages.removeViewAt(0);
        showConversation();
        transcript.post(()->transcript.fullScroll(View.FOCUS_DOWN));
    }

    private void typed(){
        if(host.drivingRestricted())return;
        String text=input.getText().toString().trim();
        if(text.isEmpty())return;
        if(text.length()>MAX_QUESTION){
            input.setError(msg(R.string.driver_question_limit,MAX_QUESTION));
            return;
        }
        input.setText("");
        hideKeyboard();
        submit(text,host.orderToken(),null);
    }

    private void hideKeyboard(){
        android.view.inputmethod.InputMethodManager keyboard=host.getSystemService(android.view.inputmethod.InputMethodManager.class);
        if(keyboard!=null)keyboard.hideSoftInputFromWindow(input.getWindowToken(),0);
    }
    private boolean hasMicrophone(){
        return host.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED;
    }

    void activate(){
        if(!foreground || closed)return;
        if(host.hasInternet() && warmup==null){
            CooConnection.Call prepare=server.call();
            warmup=prepare;
            worker.submit(()->{
                try{server.prepare(prepare);}catch(java.io.IOException | JSONException ignored){}
            });
        }
        if(!voiceAllowed){ready();return;}
        if(wakeEnabled && !hasMicrophone())requestMicrophone(false);
        else if(!busy)ready();
    }

    private void microphone(){
        if(closed || !foreground)return;
        if(busy){cancelTurn();ready();return;}
        if(!voiceAllowed)return;
        if(!hasMicrophone()){
            requestMicrophone(true);
            return;
        }
        captureToken=host.orderToken();
        automaticCapture=false;
        if(voiceState==DriverVoice.State.WAITING_WAKE)voice.startWake(true);
        else voice.start();
    }

    private void requestMicrophone(boolean manual){
        manualPermission|=manual;
        if(requestingPermission)return;
        requestingPermission=true;
        host.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},61);
    }

    void permission(boolean ok){
        requestingPermission=false;
        if(!ok){
            manualPermission=false;
            if(foreground && !closed)display(msg(R.string.driver_mic_permission),false);
            return;
        }
        restoreListening();
    }

    @Override public void onWakeDetected(){automaticCapture=false;}
    @Override public void onTranscript(String text,String endedAt){submit(text,captureToken,endedAt);}
    @Override public void onVoiceError(String message){
        if(closed || !foreground)return;
        if(voice.isListening() && wakeEnabled && automaticCapture){
            bubble(message,false);
            return;
        }
        if(voice.isListening())voice.stop();
        display(message,false);
    }

    @Override public void onVoiceState(DriverVoice.State state){
        voiceState=state;
        if(closed || !foreground)return;
        switch(state){
            case IDLE:
                if(localReply){localReply=false;audibleContext=null;ready();}
                else display(idleStatus(),false);
                break;
            case WAITING_WAKE:
                automaticCapture=true;
                display(msg(R.string.driver_wait_for_wake,wakeName),false);
                break;
            case STARTING: display(msg(R.string.driver_start_mic),true);break;
            case SPEAKING: display(msg(R.string.driver_speaking),CooOrb.Mode.SPEAKING);break;
            case TRANSCRIBING: display(msg(R.string.driver_recognizing),CooOrb.Mode.THINKING);break;
            case PREPARING_REPLY: display(msg(R.string.driver_preparing_voice),CooOrb.Mode.THINKING);break;
            default: display(msg(R.string.driver_listening),true);
        }
    }

    private void ready(){
        if(closed || !foreground)return;
        if(wakeEnabled && hasMicrophone()){
            if(!voice.isListening()){
                captureToken=host.orderToken();
                automaticCapture=true;
                voice.startWake(false);
            }
        }else display(idleStatus(),false);
    }

    private void restoreListening(){
        if(closed || !foreground || requestingPermission)return;
        if(!voiceAllowed){ready();return;}
        if(manualPermission){
            manualPermission=false;
            microphone();
        }else if(!busy)ready();
    }

    private void display(String label,boolean working){
        display(label,working?CooOrb.Mode.LISTENING:CooOrb.Mode.IDLE);
    }

    private void display(String label,CooOrb.Mode mode){
        boolean working=mode!=CooOrb.Mode.IDLE;
        if(working!=busy){
            busy=working;
            updateMic();
        }
        status.setText(label);
        orb.mode(mode);
    }

    private void submit(String raw,String token,String endedAt){
        if(closed || !foreground)return;
        String text=raw.trim();
        String normalized=normalize(text);
        if(pending!=null && (isConfirmation(normalized) || isRefusal(normalized))){
            confirm(isConfirmation(normalized),text,token,endedAt);
            return;
        }
        cancelTurn();
        if(text.isEmpty() || text.length()>MAX_QUESTION){
            bubble(msg(R.string.driver_shorter_question),false);
            ready();
            return;
        }
        bubble(text,true);
        if(!host.orderToken().equals(token)){
            finish(text,msg(R.string.driver_context_changed),endedAt,generation,false,"Смена",null);
            return;
        }
        askOrAct(text,normalized,token,endedAt);
    }

    private void askOrAct(String text,String normalized,String token,String endedAt){
        int turn=generation;
        String cmd=command(normalized);
        long amount=0;
        Matcher price=BID.matcher(normalized);
        if(!normalized.contains("?") && price.matches()){
            amount=amount(price.group(1));
            if(amount>0 && amount<=100000)cmd="bid";
            else if(amount>=0 || price.group(1).matches("[0-9].*")
                    || normalized.contains(" цену ") || normalized.contains(" ставку ")){
                finish(text,msg(R.string.driver_price_error),endedAt,turn,false,"Уточнение",token);
                return;
            }
        }
        if(cmd!=null){
            proposeAction(new Action(cmd,amount),text,token,endedAt,turn,"Команда");
            return;
        }
        if(isConfirmation(normalized) || isRefusal(normalized)){
            finish(text,msg(R.string.driver_no_pending_confirmation),endedAt,turn,false,"Устройство",token);
            return;
        }
        String query=localQuery(normalized);
        if(query!=null){
            finish(text,host.pilotRead(query),endedAt,turn,false,"Устройство",token);
            return;
        }
        if(!host.hasInternet()){
            offlineReply(text,normalized,token,endedAt,turn);
            return;
        }
        JSONArray dialogue=new JSONArray();
        for(int i=Math.max(0,history.length()-2);i<history.length();i++){
            JSONObject last=history.optJSONObject(i);
            if(last!=null && (token.equals(last.optString("context")) || "".equals(last.optString("context","external")))){
                String previous=last.optString("a");
                if(previous.length()<=MAX_QUESTION)
                    dialogue.put(new JSONArray().put(last.optString("q")).put(previous));
            }
        }
        JSONObject payload;
        try{
            payload=new JSONObject().put("text",text).put("language",language.requestLanguage(text))
                .put("dialogue",dialogue).put("state",host.pilotState());
        }catch(JSONException invalid){
            finish(text,msg(R.string.driver_shift_read_failed),endedAt,turn,false,"Смена",null);
            return;
        }
        display(msg(R.string.driver_thinking),CooOrb.Mode.THINKING);
        CooConnection.Call request=server.call();
        call=request;
        long start=android.os.SystemClock.elapsedRealtime();
        questionDeadline=()->{
            if(!finishQuestion(request,turn))return;
            request.cancel();
            logCloud("deadline","",start);
            offlineReply(text,normalized,token,endedAt,turn,R.string.driver_ai_timeout);
        };
        status.postDelayed(questionDeadline,QUESTION_TIMEOUT_MS);
        task=worker.submit(()->{
            try{
                JSONObject response=request.ask(payload);
                host.runOnUiThread(()->{
                    if(finishQuestion(request,turn)){
                        logCloud("response",response.optString("model",response.optString("provider")),start);
                        receive(response,text,token,endedAt,turn);
                    }
                });
            }catch(Exception unavailable){
                host.runOnUiThread(()->{
                    if(finishQuestion(request,turn)){
                        logCloud(CooDiagnostics.errorCode(unavailable),"",start);
                        offlineReply(text,normalized,token,endedAt,turn,questionError(unavailable));
                    }
                });
            }
        });
    }

    private void logCloud(String result,String provider,long start){
        CooDiagnostics.add(host,"cloud",result,provider,android.os.SystemClock.elapsedRealtime()-start);
    }

    private boolean finishQuestion(CooConnection.Call request,int turn){
        if(closed || turn!=generation || call!=request)return false;
        clearQuestionDeadline();
        call=null;
        task=null;
        return true;
    }

    private void clearQuestionDeadline(){
        if(questionDeadline==null)return;
        status.removeCallbacks(questionDeadline);
        questionDeadline=null;
    }

    private void offlineReply(String text,String normalized,String token,String endedAt,int turn){
        offlineReply(text,normalized,token,endedAt,turn,
            host.hasInternet()?R.string.driver_ai_unavailable:R.string.driver_ai_offline);
    }

    private int questionError(Exception error){
        if(!host.hasInternet())return R.string.driver_ai_offline;
        if(error instanceof java.net.SocketTimeoutException)return R.string.driver_ai_timeout;
        if(error instanceof JSONException)return R.string.driver_ai_response_invalid;
        if(error instanceof CooConnection.ServiceError){
            CooConnection.ServiceError result=(CooConnection.ServiceError)error;
            switch(result.code){
                case "authentication": return R.string.driver_ai_status_auth_error;
                case "model_unavailable": return R.string.driver_ai_status_model_error;
                case "unconfigured": return R.string.driver_ai_status_unconfigured;
            }
            if(result.status==401 || result.status==403)return R.string.driver_ai_server_access;
            if(result.status==429)return R.string.driver_ai_overloaded;
            if(result.status==504)return R.string.driver_ai_timeout;
        }
        return error instanceof java.net.ConnectException || error instanceof java.net.UnknownHostException
                || error instanceof javax.net.ssl.SSLException ? R.string.driver_ai_connection_error : R.string.driver_ai_unavailable;
    }

    private void offlineReply(String text,String normalized,String token,String endedAt,int turn,int unavailableLabel){
        if(!token.equals(host.orderToken())){
            finish(text,msg(R.string.driver_context_changed),endedAt,turn,false,"Смена",null);
            return;
        }
        String query=localQuery(normalized);
        if(query==null){
            if(!host.hasInternet())CooDiagnostics.add(host,"cloud","offline","",null);
            finish(text,msg(unavailableLabel),endedAt,turn,false,"Связь",null);
        }else finish(text,host.pilotRead(query),endedAt,turn,false,"Устройство",token);
    }

    private static String localQuery(String text){
        switch(text.replaceAll("[?]+$","")){
            case "сколько заработал":case "сколько заработал за смену":case "доход за смену":
            case "сколько я заработал":case "сколько я заработал за смену":
            case "сменаҕа хас солкуобай":return "earnings";
            case "сколько стоит заказ":case "оцени заказ":case "оценить заказ":
            case "стоит брать":case "стоит взять этот заказ":case "стоит брать этот заказ":
            case "этот заказ выгодный":case "выгодно ли брать":
            case "сакааһы сыаналаа":case "бу сакаас хас солкуобай":
                return "explain";
            default:return null;
        }
    }

    private void receive(JSONObject response,String text,String token,String endedAt,int turn){
        if(turn!=generation)return;
        boolean contextual=response.optBoolean("context_bound",true);
        boolean actionProposed=response.has("action") && !response.isNull("action");
        if((contextual || actionProposed) && !token.equals(host.orderToken())){
            finish(text,msg(R.string.driver_context_changed),endedAt,turn,false,"Смена",null);
            return;
        }
        fishAvailable=response.optBoolean("voice");
        String source=response.optString("model",response.optString("provider",""));
        if(actionProposed){
            Action action=Action.parse(response.optJSONObject("action"));
            if(action==null){
                finish(text,msg(R.string.driver_action_verify_failed),endedAt,turn,false,"Команда",null);
                return;
            }
            proposeAction(action,text,token,endedAt,turn,source);
        }else{
            Object answer=response.opt("answer");
            if(!(answer instanceof String) || ((String)answer).trim().isEmpty() || ((String)answer).length()>MAX_ANSWER){
                finish(text,msg(R.string.driver_ai_response_invalid),endedAt,turn,false,"Связь",null);
                return;
            }
            finish(text,((String)answer).trim(),endedAt,turn,fishAvailable,source,contextual?token:"",
                response.optString("language",language.requestLanguage(text)));
        }
    }

    private void proposeAction(Action action,String text,String token,String endedAt,int turn,String source){
        String blocked=host.pilotRestriction(action.name,action.price,token);
        if(blocked!=null){
            finish(text,blocked,endedAt,turn,fishAvailable,"Команда",token);
            return;
        }
        pending=action;
        pendingToken=token;
        confirmation.setVisibility(host.drivingRestricted()?View.GONE:View.VISIBLE);
        finish(text,action.confirmation(language),endedAt,turn,fishAvailable,source,token);
    }

    private void confirm(boolean accepted,String text,String token,String endedAt){
        if(closed || !foreground || pending==null)return;
        Action action=pending;
        String expected=pendingToken;
        cancelTurn();
        bubble(text,true);
        String reply=!accepted ? msg(R.string.driver_action_cancelled) : !expected.equals(token)
            ? msg(R.string.driver_context_cancelled) : host.pilotAction(action.name,action.price,expected);
        finish(text,reply,endedAt,generation,fishAvailable,"Команда",host.orderToken());
    }

    private String normalize(String text){
        String prefix="^(?:копилот|"+Pattern.quote(wakeName.toLowerCase(Locale.ROOT))+")[,.: ]+";
        return text.toLowerCase(Locale.ROOT).replace('ё','е').replace('\u00a0',' ').replace('\u202f',' ')
            .replaceAll("\\s+"," ").replaceFirst(prefix,"").replaceAll("[.!]+$","").trim();
    }

    private static boolean isConfirmation(String text){
        return text.equals("да") || text.equals("подтверждаю") || text.equals("да, подтверждаю")
            || text.equals("выполни") || text.equals("давай") || text.equals("сөп") || text.equals("бигэргэтэбин");
    }

    private static boolean isRefusal(String text){
        return text.equals("нет") || text.equals("отмена") || text.equals("не надо") || text.equals("не выполняй")
            || text.equals("суох") || text.equals("төннөр");
    }

    private static final class Action {
        final String name;
        final long price;
        private Action(String name,long price){this.name=name;this.price=price;}

        static Action parse(JSONObject value){
            if(value==null)return null;
            String name=value.optString("name");
            Object price=value.opt("price");
            if(name.equals("bid")){
                if(!(price instanceof Integer) && !(price instanceof Long))return null;
                long amount=((Number)price).longValue();
                return amount>=1 && amount<=100000 ? new Action(name,amount) : null;
            }
            if(value.has("price") && !value.isNull("price"))return null;
            switch(name){
                case "accept": case "decline": case "cancel": case "depart": case "arrive":
                case "wait": case "start": case "finish": case "online": case "offline":
                    return new Action(name,0);
                default: return null;
            }
        }

        String confirmation(DriverLocale language){
            switch(name){
                case "bid": return language.get(R.string.driver_demo_bid_question,price);
                case "accept": return language.get(R.string.driver_demo_accept_question);
                case "decline": return language.get(R.string.driver_demo_decline_question);
                case "cancel": return language.get(R.string.driver_demo_cancel_question);
                case "depart": return language.get(R.string.driver_car_depart_question);
                case "arrive": return language.get(R.string.driver_arrival_question);
                case "wait": return language.get(R.string.driver_wait_begin_question);
                case "start": return language.get(R.string.driver_demo_trip_begin_question);
                case "finish": return language.get(R.string.driver_demo_trip_finish_question);
                case "online": return language.get(R.string.driver_demo_shift_begin_question);
                case "offline": return language.get(R.string.driver_demo_shift_end_question);
                default: throw new IllegalStateException("Unsupported action");
            }
        }
    }

    private static String command(String text){
        switch(text){
            case "бери":case "бери заказ":case "бери этот заказ":case "возьми заказ":case "возьми этот заказ":
            case "прими":case "прими заказ":case "прими этот заказ":return "accept";
            case "сакааһы ыл":return "accept";
            case "пропусти":case "отклони":case "отклони заказ":case "пропусти заказ":return "decline";
            case "отмени заказ":return "cancel";
            case "выехать к пассажиру":case "выезжаю":return "depart";
            case "я на месте":return "arrive";
            case "начни ожидание":return "wait";
            case "начни поездку":return "start";
            case "айаны саҕалаа":return "start";
            case "заверши поездку":return "finish";
            case "айаны бүтэр":return "finish";
            case "начни смену":case "выйди на линию":return "online";
            case "заверши смену":return "offline";
            default:return null;
        }
    }
    static int amount(String s){
        if(s.matches("[0-9]{1,6}|[1-9][0-9]{0,2} [0-9]{3}"))return Integer.parseInt(s.replace(" ",""));
        String[] small="ноль один два три четыре пять шесть семь восемь девять десять одиннадцать двенадцать тринадцать четырнадцать пятнадцать шестнадцать семнадцать восемнадцать девятнадцать".split(" ");
        String[] tens="двадцать тридцать сорок пятьдесят шестьдесят семьдесят восемьдесят девяносто".split(" ");
        String[] hundreds="сто двести триста четыреста пятьсот шестьсот семьсот восемьсот девятьсот".split(" ");
        int total=0,group=0,last=4;
        for(String word:s.split(" ")){
            if(word.matches("тысяча|тысячи|тысяч|тысячу")){
                if(total!=0)return -1;
                total=Math.max(group,1)*1000;group=0;last=4;continue;
            }
            int value=java.util.Arrays.asList(small).indexOf(word.replaceAll("^одну$|^одна$","один").replaceAll("^две$","два"));
            int scale=1;
            if(value<1){int i=java.util.Arrays.asList(tens).indexOf(word);if(i>=0){value=(i+2)*10;scale=2;}}
            if(value<1){int i=java.util.Arrays.asList(hundreds).indexOf(word);if(i>=0){value=(i+1)*100;scale=3;}}
            if(value<1 || scale>=last || (value>=10 && value<20 && last==2))return -1;
            group+=value;last=scale;
        }
        return total+group;
    }
    private void finish(String question,String reply,String end,int turn,boolean fish,String source,String token){
        finish(question,reply,end,turn,fish,source,token,language.requestLanguage(question));
    }

    private void finish(String question,String reply,String end,int turn,boolean fish,String source,String token,String answerLanguage){
        if(turn!=generation)return;
        String context=token==null?"":token;
        String id="coo-"+UUID.randomUUID();
        appendAnswer(reply,source,id,answerLanguage,token==null?"":token);
        try{
            history.put(new JSONObject().put("id",id).put("q",question).put("a",reply).put("end",end)
                .put("answerAt",Instant.now().toString()).put("source",source).put("context",token)
                .put("language",answerLanguage));
            if(history.length()>40)history.remove(0);save();
        }catch(JSONException ignored){}
        if(!canSpeak(answerLanguage) || !voiceStore.getBoolean(SPEECH_PREF,true)){ready();return;}
        String spoken=source.equals("Связь") ? reply.split("(?<=[.!?]) ",2)[0] : reply;
        if(!fish || reply.length()>180 || voiceStore.getBoolean(ON_DEVICE_VOICE_PREF,true)){
            speakLocal(id,spoken,context);return;
        }
        audibleContext=context.isEmpty()?null:context;
        display(msg(R.string.driver_preparing_voice),CooOrb.Mode.THINKING);
        CooConnection.Call playback=server.call();
        call=playback;
        AtomicBoolean started=new AtomicBoolean();
        voiceDeadline=()->{
            if(started.get() || !playback.cancelBeforeAudio() || !finishCloudVoice(playback,turn))return;
            speakLocal(id,spoken,context);
        };
        status.postDelayed(voiceDeadline,CLOUD_VOICE_START_MS);
        task=worker.submit(()->{
            try{
                playback.stream(reply,speed,()->{
                    started.set(true);
                    String time=Instant.now().toString();
                    host.runOnUiThread(()->{
                        if(closed)return;
                        onPlaybackStarted(id,time);
                        if(turn==generation && call==playback){
                            clearVoiceDeadline();
                            display(msg(R.string.driver_speaking_fish),CooOrb.Mode.SPEAKING);
                        }
                    });
                },orb::voiceLevel,()->context.isEmpty() || context.equals(audibleContext));
                host.runOnUiThread(()->{if(finishCloudVoice(playback,turn))afterSpeech(turn);});
            }catch(Exception failure){
                host.runOnUiThread(()->{
                    if(!finishCloudVoice(playback,turn))return;
                    if(started.get() || playback.audioCommitted() || playback.isCancelled())afterSpeech(turn);
                    else speakLocal(id,spoken,context);
                });
            }
        });
    }

    private boolean canSpeak(String answerLanguage){
        return voiceAllowed && !DriverLocale.SAKHA.equals(answerLanguage);
    }

    private boolean finishCloudVoice(CooConnection.Call playback,int turn){
        if(closed || turn!=generation || call!=playback)return false;
        clearVoiceDeadline();
        call=null;
        task=null;
        return true;
    }

    private void clearVoiceDeadline(){
        if(voiceDeadline==null)return;
        status.removeCallbacks(voiceDeadline);
        voiceDeadline=null;
    }

    private void afterSpeech(int turn){
        if(turn!=generation)return;
        audibleContext=null;
        display(idleStatus(),false);
        // Give the speaker output time to clear before arming keyword recognition.
        status.postDelayed(()->{if(turn==generation && !busy)ready();},200);
    }

    private void speakLocal(String id,String reply,String context){
        if(!context.isEmpty() && !host.orderToken().equals(context)){ready();return;}
        audibleContext=context.isEmpty()?null:context;
        localReply=true;
        voice.speakAgain(id,reply,()->context.isEmpty() || host.orderToken().equals(context));
    }

    private void save(){store.edit().putString("turns",history.toString()).apply();}
    public void onPlaybackStarted(String id,String time){
        for(int i=history.length()-1;i>=0;i--){
            JSONObject row=history.optJSONObject(i);
            if(row!=null && row.optString("id").equals(id)){
                boolean first=!row.has("audioAt");
                if(first)try{row.put("audioAt",time);save();}catch(JSONException ignored){}
                String from=first?row.optString("end"):"";
                CooDiagnostics.add(host,"audio",first?"start":"replay",row.optString("source"),
                    CooDiagnostics.elapsed(from,time));
                android.util.Log.d("DriveCopilotVoice","Started assistant audio playback");
                return;
            }
        }
    }
    private void cancelTurn(){
        generation++;
        clearQuestionDeadline();
        clearVoiceDeadline();
        pending=null;
        pendingToken=null;
        confirmation.setVisibility(View.GONE);
        captureToken=null;
        audibleContext=null;
        automaticCapture=false;
        localReply=false;
        if(task!=null){task.cancel(true);task=null;}
        if(call!=null){call.cancel();call=null;}
        voice.stop();
        voice.stopSpeaking();
    }

    void pause(){foreground=false;cancelTurn();}
    void resume(){
        foreground=true;
        display(idleStatus(),false);
        restoreListening();
    }
    void close(){
        closed=true;
        pause();
        if(warmup!=null)warmup.cancel();
        voice.shutdown();
        worker.shutdownNow();
    }
}
