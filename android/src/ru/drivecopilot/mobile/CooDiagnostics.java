package ru.drivecopilot.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import java.time.Duration;
import java.time.Instant;

/** Local technical journal. No prompts, addresses, tokens or endpoint URLs. */
final class CooDiagnostics {
    private static final String HEADER="ts,event,result,provider,elapsed_ms\r\n";
    private static final int CAPACITY=200;

    private static SharedPreferences prefs(Context context){
        return context.getSharedPreferences("coo-diagnostics",Context.MODE_PRIVATE);
    }

    static synchronized void add(Context context,String event,String result,String provider,Long elapsed){
        SharedPreferences store=prefs(context);
        String old=store.getString("rows","");
        String row=Instant.now()+","+field(event)+","+field(result)+","+field(provider)+","+
            (elapsed==null?"":elapsed.toString())+"\r\n";
        String[] rows=(old+row).split("\r\n");
        int first=Math.max(0,rows.length-CAPACITY);
        StringBuilder next=new StringBuilder();
        for(int i=first;i<rows.length;i++)next.append(rows[i]).append("\r\n");
        store.edit().putString("rows",next.toString()).apply();
    }

    private static String field(String data){
        return data.matches("[A-Za-zА-Яа-яЁё0-9][A-Za-zА-Яа-яЁё0-9 ._:-]{0,80}")?data:"";
    }

    static synchronized String csv(Context context){
        return "\ufeff"+HEADER+prefs(context).getString("rows","");
    }

    static String errorCode(Exception error){
        if(error instanceof CooConnection.ServiceError){
            CooConnection.ServiceError service=(CooConnection.ServiceError)error;
            return "http_"+service.status+(service.code.matches("[a-z_]{1,28}")?"_"+service.code:"");
        }
        if(error instanceof java.net.ConnectException)return "connect";
        if(error instanceof java.net.SocketTimeoutException)return "read_timeout";
        if(error instanceof java.net.UnknownHostException)return "dns";
        if(error instanceof javax.net.ssl.SSLException)return "tls";
        if(error instanceof org.json.JSONException)return "invalid_response";
        return "unavailable";
    }

    static Long elapsed(String from,String to){
        if(from.isEmpty())return null;
        try{
            long millis=Duration.between(Instant.parse(from),Instant.parse(to)).toMillis();
            return millis<0?null:millis;
        }catch(java.time.DateTimeException | ArithmeticException invalid){return null;}
    }
}
