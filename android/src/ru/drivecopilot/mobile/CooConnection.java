package ru.drivecopilot.mobile;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.media.*;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.json.*;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleConsumer;

final class CooConnection implements NativeMapNetwork.Tiles, NativeMapNetwork.Router {
    interface Started { void run(); }
    static final class ServiceError extends IOException {
        final int status;
        final String code;
        ServiceError(int status, String code) {
            super("Сервер Копилота · HTTP " + status);
            this.status = status;
            this.code = code == null ? "" : code;
        }
    }
    private static final AudioAttributes SPEECH = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    private static final int RATE=24000;
    private static final String SETTINGS="coo-connection";
    private static final String DEFAULT_ORIGIN="https://drive-copilot.onrender.com";
    private static final String TICKET="ticket";
    private static final String TICKET_ORIGIN="ticket-origin";
    private final String origin;
    private final SharedPreferences settings;
    private final AudioManager audio;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Object sessionLock=new Object();
    private volatile String cookie="";

    CooConnection(Context context) {
        audio=context.getSystemService(AudioManager.class);
        settings=context.getSharedPreferences(SETTINGS,Context.MODE_PRIVATE);
        boolean local=false;
        String defaultOrigin=DEFAULT_ORIGIN;
        try {
            android.os.Bundle meta=context.getPackageManager().getApplicationInfo(context.getPackageName(),PackageManager.GET_META_DATA).metaData;
            if(meta!=null){
                local=meta.getBoolean("coo.loopback");
                String built=CooEndpoint.normalizeOrigin(meta.getString("coo.origin",""));
                if(built!=null && !built.isEmpty())defaultOrigin=built;
            }
        } catch(PackageManager.NameNotFoundException ignored) {}
        String configured=CooEndpoint.normalizeOrigin(settings.getString("origin",""));
        if(local)origin="http://127.0.0.1:8768";
        else origin=configured==null || configured.isEmpty()?defaultOrigin:configured;
        String savedTicket=settings.getString(TICKET,"");
        if(!local && origin.equals(settings.getString(TICKET_ORIGIN,"")) && CooEndpoint.validAccessCookie(savedTicket))
            cookie=savedTicket;
    }

    Call call(){return new Call();}

    String activeOrigin(){return origin;}

    void prepare(Call call) throws IOException,JSONException {
        if(cookie.isEmpty()){
            HttpURLConnection response=connect(call,"assistant/session",null,false);
            call.release(response);
        }
    }

    @Override public String tileCacheScope(){return "2gis-proxy@"+origin;}

    @Override public byte[] mapTile(String key)throws IOException{
        if(!key.matches("\\d{1,2}/\\d{1,7}/\\d{1,7}"))throw new IOException("Invalid tile");
        Call request=call();
        HttpURLConnection c=connect(request,"map/tiles/"+key+".png?hd=1",null,true);
        try{return NativeMapNetwork.read(c,512*1024);}
        finally{request.release(c);}
    }

    @Override public NativeMapNetwork.Road route(NativeMapNetwork.Point from,NativeMapNetwork.Point to)
        throws IOException,JSONException{
        JSONObject body=new JSONObject().put("points",NativeMapNetwork.mapPoints(from,to));
        return NativeMapNetwork.proxyRoad(call().read("map/route",body,2_000_000));
    }

    JSONObject mapProviders()throws IOException,JSONException{
        JSONObject providers=call().read("health",null,12000).optJSONObject("providers");
        return providers==null?new JSONObject():providers;
    }

    static String savedOrigin(Context context){
        return context.getSharedPreferences(SETTINGS,Context.MODE_PRIVATE).getString("origin","");
    }

    static boolean saveOrigin(Context context,String input){
        String value=CooEndpoint.normalizeOrigin(input);
        if(value==null)return false;
        SharedPreferences store=context.getSharedPreferences(SETTINGS,Context.MODE_PRIVATE);
        if(!value.equals(store.getString("origin","")))
            store.edit().putString("origin",value).remove(TICKET).remove(TICKET_ORIGIN).apply();
        return true;
    }

    private HttpURLConnection connect(Call call,String path,JSONObject body,boolean retry) throws IOException {
        HttpURLConnection c=(HttpURLConnection)new URL(origin+"/api/"+path).openConnection();
        boolean interactive=path.equals("coo/question") || path.equals("assistant/question") || path.equals("assistant/session")
                || path.equals("agent/status") || path.equals("model");
        c.setConnectTimeout(interactive?2500:3500);
        c.setReadTimeout(interactive?7500:12500);
        c.setInstanceFollowRedirects(false);
        String ticket=cookie;
        if(!ticket.isEmpty())c.setRequestProperty("Cookie",ticket);
        try {
            call.attach(c);
            byte[] data=null;
            if(body!=null){
                c.setRequestMethod("POST");c.setDoOutput(true);
                c.setRequestProperty("Content-Type","application/json; charset=utf-8");
                data=body.toString().getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(data.length);
            }
            try{c.connect();}
            catch(java.net.SocketTimeoutException timeout){throw new java.net.ConnectException("Connection timed out");}
            if(data!=null)try(OutputStream out=c.getOutputStream()){out.write(data);}
            int code=c.getResponseCode();
            call.check();
            boolean mapRequest=path.startsWith("map/");
            String providerError=c.getHeaderField("X-Drive-Error");
            boolean sessionRequired=(providerError==null || providerError.isEmpty()) &&
                (code==401 || code==403 && ("agent/status".equals(path) || mapRequest) && ticket.isEmpty());
            if(retry && sessionRequired){
                call.release(c);
                synchronized(sessionLock){
                    if(cookie.equals(ticket))cookie="";
                    if(cookie.isEmpty()){
                        HttpURLConnection session=connect(call,mapRequest?"state":"assistant/session",null,false);
                        call.release(session);
                    }
                }
                if(!cookie.isEmpty())return connect(call,path,body,false);
                throw new IOException("Сеанс недоступен.");
            }
            if(code<200 || code>=300)throw new ServiceError(code,providerError);
            String issued=CooEndpoint.sessionCookie(c.getHeaderFields());
            if(!issued.isEmpty())cookie=issued;
            return c;
        } catch(IOException | RuntimeException e){call.release(c);throw e;}
    }

    final class Call {
        private volatile boolean cancelled;
        private HttpURLConnection connection;
        private AudioTrack player;

        boolean isCancelled(){return cancelled;}

        void check() throws InterruptedIOException {
            if(cancelled || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Запрос остановлен.");
        }

        synchronized void attach(HttpURLConnection c) throws IOException {
            check();
            connection=c;
        }

        void release(HttpURLConnection c){
            synchronized(this){if(connection==c)connection=null;}
            c.disconnect();
        }

        synchronized void play(AudioTrack track) throws IOException {
            check();
            player=track;
            track.play();
        }

        synchronized void release(AudioTrack track){
            if(player==track)player=null;
            silence(track);
            track.release();
        }

        void cancel(){
            HttpURLConnection c;
            synchronized(this){
                cancelled=true;
                c=connection;
                if(player!=null)silence(player);
            }
            if(c!=null)c.disconnect();
        }

        void unlock(String code) throws IOException {
            if(!origin.startsWith("https://"))throw new IOException("Для кода доступа требуется HTTPS.");
            byte[] data=("code="+URLEncoder.encode(code,"UTF-8")).getBytes(StandardCharsets.UTF_8);
            HttpURLConnection c=(HttpURLConnection)new URL(origin+"/access").openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(7500);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type","application/x-www-form-urlencoded; charset=UTF-8");
            c.setFixedLengthStreamingMode(data.length);
            try {
                attach(c);
                try(OutputStream output=c.getOutputStream()){output.write(data);}
                int status=c.getResponseCode();
                check();
                if(status!=303)throw new ServiceError(status,status==401?"access_code":"");
                String ticket=CooEndpoint.sessionCookie(c.getHeaderFields());
                if(!CooEndpoint.validAccessCookie(ticket))throw new IOException("Сервер не выдал сеанс доступа.");
                synchronized(sessionLock){
                    check();
                    cookie=ticket;
                    settings.edit().putString(TICKET_ORIGIN,origin).putString(TICKET,ticket).apply();
                }
            } finally {release(c);}
        }

        JSONObject ask(JSONObject body) throws IOException,JSONException {
            try {
                return read("coo/question", body, 24000);
            } catch (ServiceError error) {
                if (error.status != 404 && error.status != 405 && error.status != 501) throw error;
            }
            JSONObject legacy = read("assistant/question", new JSONObject().put("text", body.getString("text")), 24000);
            // Older servers can answer a question, but cannot propose a native action.
            return new JSONObject().put("answer", legacy.opt("answer"))
                    .put("provider", legacy.optString("provider", ""))
                    .put("model", legacy.optString("model", "")).put("voice", false).put("context_bound", false);
        }

        JSONObject providerStatus() throws IOException, JSONException {
            try {
                return read("agent/status", null, 12000);
            } catch (ServiceError error) {
                if (error.status != 404 && error.status != 405) throw error;
                return read("model", null, 12000);
            }
        }

        private JSONObject read(String path, JSONObject body, int maxLength) throws IOException, JSONException {
            HttpURLConnection c=connect(this,path,body,true);
            try(Reader reader=new InputStreamReader(c.getInputStream(),StandardCharsets.UTF_8)){
                char[] chunk=new char[512];
                StringBuilder answer=new StringBuilder();
                for(int n;(n=reader.read(chunk))!=-1;){
                    check();
                    if(answer.length()+n>maxLength)throw new IOException("Ответ модели слишком длинный.");
                    answer.append(chunk,0,n);
                }
                return new JSONObject(answer.toString());
            }finally{release(c);}
        }

        // Fish returns signed 16-bit mono PCM. Stream it without waiting for the whole clip.
        private boolean audibleSamplesSubmitted;

        synchronized boolean audioCommitted() { return audibleSamplesSubmitted; }

        synchronized boolean cancelBeforeAudio() {
            if (audibleSamplesSubmitted || cancelled) return false;
            cancel();
            return true;
        }

        void stream(String text,float speed,Started started,DoubleConsumer level,
                    java.util.function.BooleanSupplier current) throws IOException,JSONException,InterruptedException {
            HttpURLConnection c=connect(this,"coo/voice",new JSONObject().put("text",text),true);
            AudioTrack track=null;
            AudioFocusRequest focus=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(SPEECH).setWillPauseWhenDucked(true).setOnAudioFocusChangeListener(change->{
                    if(change==AudioManager.AUDIOFOCUS_LOSS || change==AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                            || change==AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)cancel();
                },main).build();
            boolean focused=false;
            try(InputStream input=c.getInputStream()){
                String type=c.getContentType();
                if(type==null || !type.matches("(?i)(application/octet-stream|audio/(x-)?pcm)(;.*)?"))
                    throw new IOException("Сервер вернул неподдерживаемый звук.");
                int min=AudioTrack.getMinBufferSize(RATE,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT);
                if(min<=0)throw new IOException("Звук недоступен.");
                int buffer=Math.max(4096,(min+(int)Math.ceil(min*Math.max(0,speed-1))+3)&~1);
                track=new AudioTrack.Builder().setAudioAttributes(SPEECH)
                    .setAudioFormat(new AudioFormat.Builder().setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(buffer).build();
                if(track.getState()!=AudioTrack.STATE_INITIALIZED)throw new IOException("Звук недоступен.");
                check();
                focused=audio.requestAudioFocus(focus)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
                if(!focused)throw new IOException("Звук занят другим приложением.");
                DriverVoice.applySpeed(track, speed);
                play(track);
                writeAudio(input,track,started,level,current);
            }finally{
                if(track!=null)release(track);
                if(focused)audio.abandonAudioFocusRequest(focus);
                release(c);
            }
        }

        private void writeAudio(InputStream input,AudioTrack track,Started started,DoubleConsumer level,
                                java.util.function.BooleanSupplier current)
                throws IOException,InterruptedException {
            AtomicBoolean heard=new AtomicBoolean();
            Runnable notifyStarted=()->{if(heard.compareAndSet(false,true))started.run();};
            track.setPlaybackPositionUpdateListener(new AudioTrack.OnPlaybackPositionUpdateListener(){
                @Override public void onMarkerReached(AudioTrack source){notifyStarted.run();}
                @Override public void onPeriodicNotification(AudioTrack source){}
            },main);
            byte[] buf=new byte[4096];
            int carry=0,frames=0,onset=0;
            while(true){
                check();
                int n=input.read(buf,carry,buf.length-carry);
                if(n<0)break;
                int length=(n+carry)&~1;
                if(length>0){
                    double square=0;
                    for(int i=0;i<length;i+=2){
                        int sample=(short)((buf[i]&255) | (buf[i+1]<<8));
                        if(onset==0 && Math.abs(sample)>=80){
                            onset=frames+i/2+1;
                            track.setNotificationMarkerPosition(onset);
                        }
                        square+=(double)sample*sample;
                    }
                    level.accept(Math.sqrt(square/(length/2))/32768);
                }
                for(int pos=0;pos<length;){
                    int count;
                    synchronized(this){
                        check();
                        if(!current.getAsBoolean())throw new IOException("Заказ изменился до озвучивания.");
                        count=track.write(buf,pos,length-pos,AudioTrack.WRITE_NON_BLOCKING);
                        if(count>0 && onset>0 && frames+count/2>=onset)audibleSamplesSubmitted=true;
                    }
                    if(count<0)throw new IOException("Ошибка звука.");
                    if(count==0){Thread.sleep(8);continue;}
                    pos+=count;
                    frames+=count/2;
                    if(frames>RATE*40)throw new IOException("Ответ слишком длинный для озвучивания.");
                }
                carry=n+carry-length;
                if(carry>0)buf[0]=buf[length];
                if(onset>0 && track.getPlaybackHeadPosition()>=onset)notifyStarted.run();
            }
            if(onset==0)throw new IOException("Fish Audio не вернул звук.");
            long deadline=SystemClock.elapsedRealtime()+2000;
            while(SystemClock.elapsedRealtime()<deadline){
                check();
                int head=track.getPlaybackHeadPosition();
                if(head>=onset)notifyStarted.run();
                if(head>=frames)break;
                Thread.sleep(12);
            }
            if(!heard.get())throw new IOException("Android не начал воспроизводить ответ.");
        }
    }

    private static void silence(AudioTrack track){
        try {
            track.pause();
            track.flush();
        } catch(IllegalStateException ignored) {
            // The track might have failed before playback was initialized.
        }
    }
}
