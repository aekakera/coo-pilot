package ru.drivecopilot.mobile;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Transactional order lifecycle. Each source owns an independent local database. */
final class DriverOrders extends SQLiteOpenHelper {
    private final SimulatedOfferSource simulator;
    private final int minSeconds, maxSeconds;

    DriverOrders(Context context, boolean simulated) {
        this(context, simulated, 8, 24);
    }

    DriverOrders(Context context, boolean simulated, int minSeconds, int maxSeconds) {
        super(context.getApplicationContext(), simulated ? "driver_training.db" : "driver_live.db", null, 4);
        if (minSeconds < 1 || maxSeconds > 86400 || maxSeconds < minSeconds) throw new IllegalArgumentException("Invalid offer interval");
        this.minSeconds = minSeconds;
        this.maxSeconds = maxSeconds;
        simulator = simulated ? new SimulatedOfferSource() : null;
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE shift(id INTEGER PRIMARY KEY, online INTEGER, stage TEXT, since INTEGER, due INTEGER, payload TEXT,"
            +" started INTEGER NOT NULL DEFAULT 0, paused INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("INSERT INTO shift(id,online,stage,since,due,payload) VALUES(1,0,'IDLE',0,0,'{}')");
        db.execSQL("CREATE TABLE trips(id TEXT PRIMARY KEY, ended INTEGER, result TEXT, fare INTEGER, payload TEXT)");
        createLedger(db);
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE shift ADD COLUMN started INTEGER NOT NULL DEFAULT 0");
            db.execSQL("UPDATE shift SET started=since WHERE online=1");
        }
        if (oldVersion < 3) createLedger(db);
        if (oldVersion < 4) db.execSQL("ALTER TABLE shift ADD COLUMN paused INTEGER NOT NULL DEFAULT 0");
    }
    private static void createLedger(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE expenses(day TEXT PRIMARY KEY NOT NULL, fuel INTEGER, commission INTEGER,"
            +" depreciation INTEGER, repair INTEGER, other INTEGER)");
        db.execSQL("CREATE TABLE shift_times(started INTEGER PRIMARY KEY, ended INTEGER NOT NULL)");
    }
    private String field(String key) {
        try (Cursor c = getReadableDatabase().query("shift", new String[]{key}, "id=1", null,null,null,null)) {
            c.moveToFirst();
            return c.getString(0);
        }
    }
    boolean online() { return "1".equals(field("online")); }
    boolean receivingOffers() {
        try (Cursor cursor=getReadableDatabase().rawQuery("SELECT 1 FROM shift WHERE id=1 AND online=1 AND paused=0",null)) {
            return cursor.moveToFirst();
        }
    }
    String stage() { return field("stage"); }
    long stageSince() { return Long.parseLong(field("since")); }
    long nextOfferAt() { return Long.parseLong(field("due")); }
    JSONObject order() { return parse(field("payload")); }
    private static JSONObject parse(String data) {
        try { return new JSONObject(data); }
        catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private interface Operation { boolean apply(SQLiteDatabase db) throws JSONException; }
    private boolean change(Operation op) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            boolean changed = op.apply(db);
            db.setTransactionSuccessful();
            return changed;
        } catch (JSONException e) { throw new IllegalArgumentException(e); }
        finally { db.endTransaction(); }
    }
    private long nextOffer() {
        return simulator == null ? 0 : System.currentTimeMillis() + simulator.delay(minSeconds, maxSeconds);
    }
    void setOnline(boolean online) {
        change(db -> {
            if (online == online()) return false;
            if (!stage().equals("IDLE")) throw new IllegalStateException("Сначала завершите заказ");
            long now=System.currentTimeMillis();
            if (online) db.execSQL("UPDATE shift SET started=? WHERE id=1",new Object[]{now});
            else db.execSQL("INSERT OR REPLACE INTO shift_times(started,ended) SELECT started,? FROM shift"
                +" WHERE id=1 AND started>0 AND started<?",new Object[]{now,now});
            db.execSQL("UPDATE shift SET online=?,paused=0,due=? WHERE id=1",new Object[]{online ? 1 : 0,online ? nextOffer() : 0});
            return true;
        });
    }
    boolean setOfferAvailability(boolean available) {
        return change(db -> {
            String phase=stage();
            if (!online() || !(phase.equals("IDLE") || phase.equals("OFFERED")) || receivingOffers()==available)
                return false;
            db.execSQL("UPDATE shift SET paused=?,due=? WHERE id=1",new Object[]{available?0:1,available?nextOffer():0});
            return true;
        });
    }
    boolean tick() {
        if (simulator == null || !offerDue()) return false;
        return change(db -> offerDue() && insertOffer(db, simulator.generate()));
    }
    private boolean offerDue() {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM shift WHERE online=1 AND paused=0 AND stage='IDLE' AND due<=?",
                new String[]{Long.toString(System.currentTimeMillis())})) {
            return c.moveToFirst();
        }
    }
    boolean offer(JSONObject item) {
        return change(db -> simulator == null && receivingOffers() && stage().equals("IDLE") && insertOffer(db,item));
    }
    private boolean insertOffer(SQLiteDatabase db, JSONObject item) throws JSONException {
        String id = item.getString("id");
        if (id.isEmpty() || item.getLong("fare") < 0) throw new IllegalArgumentException("Invalid order");
        for (String endpoint : new String[]{"pickup","dropoff"}) {
            double lat = item.getDouble(endpoint+"Lat"), lon = item.getDouble(endpoint+"Lon");
            if (item.getString(endpoint).isEmpty() || !(Math.abs(lat)<=90 && Math.abs(lon)<=180)) throw new IllegalArgumentException("Invalid stop");
        }
        try (Cursor c = db.rawQuery("SELECT 1 FROM trips WHERE id=?",new String[]{id})) {
            if (c.moveToFirst()) return false;
        }
        db.execSQL("UPDATE shift SET stage='OFFERED',since=?,payload=? WHERE id=1",new Object[]{System.currentTimeMillis(),item.toString()});
        return true;
    }
    boolean acceptTrainingBid(String id,long amount) {
        if(simulator==null || amount<1 || amount>100000) return false;
        return change(db->{
            JSONObject item=order();
            if(!stage().equals("OFFERED") || !id.equals(item.optString("id"))) return false;
            item.put("originalFare",item.getLong("fare")).put("fare",amount);
            db.execSQL("UPDATE shift SET payload=?,stage=?,since=? WHERE id=1",new Object[]{item.toString(),"ACCEPTED",System.currentTimeMillis()});
            return true;
        });
    }

    boolean sendTrainingMessage(String id,String message){
        if(simulator==null || message.isEmpty() || message.length()>400) return false;
        return change(db->{
            JSONObject item=order();
            if(!id.equals(item.optString("id")) || stage().equals("OFFERED"))return false;
            JSONArray messages=item.optJSONArray("messages");
            if(messages==null)messages=new JSONArray();
            messages.put(new JSONObject().put("driver",message).put("passenger",simulator.reply(message)));
            item.put("messages",messages);
            db.execSQL("UPDATE shift SET payload=? WHERE id=1",new Object[]{item.toString()});
            return true;
        });
    }
    void act(String action) { act(action,-1); }

    void act(String action, double estimateMeters) {
        change(db -> {
            String stage = stage();
            String next = transition(stage,action);
            long now = System.currentTimeMillis();
            if (simulator!=null && action.equals("arrive") && knownDistance(estimateMeters)) {
                JSONObject payload=order().put("pickupEstimateM",Math.round(estimateMeters));
                db.execSQL("UPDATE shift SET payload=? WHERE id=1",new Object[]{payload.toString()});
            }
            if (next.equals("IDLE")) {
                JSONObject o = order();
                if (simulator!=null && action.equals("finish") && knownDistance(estimateMeters))
                    o.put("tripEstimateM", Math.round(estimateMeters));
                ContentValues row = new ContentValues();
                row.put("id",o.getString("id"));
                row.put("ended",now);
                row.put("result",action);
                row.put("fare",action.equals("finish") ? o.getLong("fare") : 0);
                row.put("payload",o.toString());
                db.insertOrThrow("trips",null,row);
                db.execSQL("UPDATE shift SET payload='{}',due=? WHERE id=1",new Object[]{nextOffer()});
            }
            db.execSQL("UPDATE shift SET stage=?,since=? WHERE id=1",new Object[]{next,now});
            return true;
        });
    }

    private static boolean knownDistance(double meters) {
        return Double.isFinite(meters) && meters >= 0 && meters <= 1_000_000;
    }
    static String transition(String stage, String action) {
        if (action.equals("cancel") && !stage.equals("IDLE") && !stage.equals("OFFERED")) return "IDLE";
        switch(stage + "/" + action) {
            case "OFFERED/accept": return "ACCEPTED";
            case "OFFERED/decline": return "IDLE";
            case "ACCEPTED/depart": return "TO_PICKUP";
            case "TO_PICKUP/arrive": return "ARRIVED";
            case "ARRIVED/wait": return "WAITING";
            case "WAITING/start": return "IN_TRIP";
            case "IN_TRIP/finish": return "IDLE";
            default: throw new IllegalStateException("Недоступный переход " + stage + "/" + action);
        }
    }
    private long shiftTotal(String aggregate) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT "+aggregate+" FROM trips WHERE result=? AND ended >= (SELECT started FROM shift WHERE id=1)",new String[]{"finish"})) {
            c.moveToFirst();
            return c.getLong(0);
        }
    }
    long shiftEarnings() { return shiftTotal("COALESCE(SUM(fare),0)"); }
    long shiftTrips() { return shiftTotal("COUNT(*)"); }
    boolean rate(String orderId, int stars) {
        if (stars < 1 || stars > 5) throw new IllegalArgumentException("Invalid rating");
        return change(db -> {
            try (Cursor c = db.rawQuery("SELECT payload FROM trips WHERE id=? AND result='finish'",new String[]{orderId})) {
                if (!c.moveToFirst()) return false;
                JSONObject payload = parse(c.getString(0));
                payload.put("rating",stars);
                ContentValues values = new ContentValues();
                values.put("payload",payload.toString());
                return db.update("trips",values,"id=?",new String[]{orderId}) == 1;
            }
        });
    }
    long earnings() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COALESCE(SUM(fare),0) FROM trips",null)) {
            c.moveToFirst();
            return c.getLong(0);
        }
    }
    JSONArray history() {
        JSONArray rows = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT payload,result,ended,fare FROM trips ORDER BY ended DESC,rowid DESC",null)) {
            while (c.moveToNext()) rows.put(parse(c.getString(0)).put("result",c.getString(1)).put("ended",c.getLong(2)).put("earned",c.getLong(3)));
        } catch (JSONException e) { throw new IllegalStateException(e); }
        return rows;
    }

    DriverFinance.Report report(int days, ZoneId zone, long now) {
        if (days<1 || days>30) throw new IllegalArgumentException("Invalid report period");
        LocalDate today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        LocalDate first=today.minusDays(days-1);
        long start=first.atStartOfDay(zone).toInstant().toEpochMilli();
        DriverFinance.Report report=new DriverFinance.Report(first,today);
        SQLiteDatabase db=getReadableDatabase();
        try (Cursor c=db.rawQuery("SELECT ended,fare,payload FROM trips WHERE result='finish' AND ended>=? AND ended<=?",
                new String[]{Long.toString(start),Long.toString(now)})) {
            while (c.moveToNext()) {
                long ended=c.getLong(0);
                JSONObject item=parse(c.getString(2));
                Long commission=item.has("commission")&&!item.isNull("commission") ? Math.multiplyExact(item.optLong("commission"),100) : null;
                Long pickup=item.has("pickupEstimateM") ? item.optLong("pickupEstimateM") : null;
                Long trip=item.has("tripEstimateM") ? item.optLong("tripEstimateM") : null;
                LocalDate date=Instant.ofEpochMilli(ended).atZone(zone).toLocalDate();
                report.days.get(date).addRide(Math.multiplyExact(c.getLong(1),100),commission,pickup,trip);
                report.completedTimes.add(ended);
            }
        }
        try (Cursor c=db.rawQuery("SELECT * FROM expenses WHERE day>=? AND day<=?",new String[]{first.toString(),today.toString()})) {
            while(c.moveToNext()) {
                LocalDate date=LocalDate.parse(c.getString(0));
                readExpenses(c,report.days.get(date).entered);
            }
        }
        try (Cursor c=db.rawQuery("SELECT started,ended FROM shift_times WHERE started<=? AND ended>=? UNION ALL"
                +" SELECT started,? FROM shift WHERE id=1 AND online=1 AND started>0 AND started<=?",
                new String[]{Long.toString(now),Long.toString(start),Long.toString(now),Long.toString(now)})) {
            while(c.moveToNext()){
                long begin=Math.max(start,c.getLong(0)), end=Math.min(now,c.getLong(1));
                if(end>begin)report.workingTimes.add(new long[]{begin,end});
            }
        }
        return report;
    }

    EnumMap<DriverFinance.Cost,Long> expenses(LocalDate date) {
        EnumMap<DriverFinance.Cost,Long> result=new EnumMap<>(DriverFinance.Cost.class);
        try (Cursor c=getReadableDatabase().query("expenses",null,"day=?",new String[]{date.toString()},null,null,null)) {
            if(c.moveToFirst())readExpenses(c,result);
        }
        return result;
    }

    void saveExpenses(LocalDate date, EnumMap<DriverFinance.Cost,Long> amounts) {
        change(db->{
            if(amounts.isEmpty())db.delete("expenses","day=?",new String[]{date.toString()});
            else {
                ContentValues row=new ContentValues();
                row.put("day",date.toString());
                for (java.util.Map.Entry<DriverFinance.Cost,Long> item : amounts.entrySet())
                    row.put(expenseColumn(item.getKey()),item.getValue());
                if(db.replaceOrThrow("expenses",null,row)==-1)throw new IllegalStateException("Could not save expenses");
            }
            return true;
        });
    }

    private static void readExpenses(Cursor row, EnumMap<DriverFinance.Cost,Long> values){
        for(DriverFinance.Cost cost:DriverFinance.Cost.values()){
            int column=row.getColumnIndexOrThrow(expenseColumn(cost));
            if(!row.isNull(column))values.put(cost,row.getLong(column));
        }
    }

    private static String expenseColumn(DriverFinance.Cost cost){
        return cost.name().toLowerCase(java.util.Locale.ROOT);
    }
}
