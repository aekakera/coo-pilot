package ru.drivecopilot.mobile;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import android.os.SystemClock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumMap;
import org.json.JSONObject;

/** Runs in a separate test application with its own sandbox and actual Android SQLite. */
public final class OrdersRegression extends Instrumentation {
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            exercise(getTargetContext());
            result.putString("stream","PASS · lifecycle, availability, reopen, duplicate finish, rating, isolation, ledger, migration, Sakha");
            finish(Activity.RESULT_OK,result);
        } catch (Throwable failure) {
            result.putString("stream",android.util.Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED,result);
        }
    }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void next(DriverOrders store) {
        SystemClock.sleep(Math.max(0,store.nextOfferAt() - System.currentTimeMillis()) + 5);
        check(store.tick(),"simulated offer missing");
    }
    private static void exercise(Context context) throws Exception {
        check(context.getPackageName().equals("ru.drivecopilot.orderscheck"),"unexpected sandbox");
        context.deleteDatabase("driver_live.db");
        context.deleteDatabase("driver_training.db");
        JSONObject offer;
        long since;
        try (DriverOrders sim = new DriverOrders(context,true,1,1)) {
            sim.setOnline(true);
            next(sim);
            offer = sim.order();
            sim.act("accept");
            sim.act("depart");
            sim.act("arrive",1200);
            sim.act("wait");
            since = sim.stageSince();
        }
        try (DriverOrders sim = new DriverOrders(context,true,1,1);
             DriverOrders live = new DriverOrders(context,false)) {
            check(sim.online() && sim.stage().equals("WAITING") && sim.stageSince()==since,"wait timer lost");
            check(sim.order().getString("id").equals(offer.getString("id")),"order lost");
            check(!live.online() && live.stage().equals("IDLE"),"shift leaked");
            sim.act("start");
            sim.act("finish",2800);
            try {
                sim.act("finish");
                throw new AssertionError("second finish accepted");
            } catch (IllegalStateException expected) { }
            check(sim.rate(offer.getString("id"),4),"rating rejected");
            check(sim.history().getJSONObject(0).getInt("rating")==4,"rating lost");
            check(sim.earnings()==offer.getLong("fare") && sim.shiftTrips()==1,"incorrect payout");
            check(sim.setOfferAvailability(false),"could not pause incoming offers");
            check(sim.online() && !sim.receivingOffers(),"pausing closed the shift");
            check(!sim.tick(),"paused shift received a new offer");
            try (DriverOrders reopened=new DriverOrders(context,true,1,1)) {
                check(reopened.online() && !reopened.receivingOffers() && reopened.shiftTrips()==1,
                    "pause or earnings lost after reopening the database");
                check(reopened.setOfferAvailability(true),"could not resume the shift");
            }
            next(sim);
            String pending=sim.order().getString("id");
            check(sim.setOfferAvailability(false),"could not pause with an open offer");
            check(sim.stage().equals("OFFERED") && sim.order().getString("id").equals(pending),"pause changed the open offer");
            sim.act("decline");
            check(!sim.tick() && sim.setOfferAvailability(true),"declining while busy resumed the feed");
            next(sim);
            sim.act("accept");
            sim.act("cancel");
            sim.setOnline(false);
            check(sim.history().length()==3 && sim.shiftTrips()==1 && sim.earnings()==offer.getLong("fare"),"extra payout");
            check(live.history().length()==0 && live.earnings()==0,"history leaked");
            live.setOnline(true);
            check(live.setOfferAvailability(false) && !live.offer(offer),"paused dispatcher accepted an incoming offer");
            check(live.setOfferAvailability(true),"dispatcher did not resume");
            check(!live.tick() && live.offer(offer),"source isolation failed");
            live.act("decline");
            check(!live.offer(offer),"replayed offer accepted");
            LocalDate today=LocalDate.now();
            EnumMap<DriverFinance.Cost,Long> costs=new EnumMap<>(DriverFinance.Cost.class);
            costs.put(DriverFinance.Cost.FUEL,10025L);
            costs.put(DriverFinance.Cost.OTHER,0L);
            sim.saveExpenses(today,costs);
            sim.saveExpenses(today,costs);
            check(live.expenses(today).isEmpty(),"expenses leaked between sources");
        }
        try (DriverOrders sim=new DriverOrders(context,true,1,1)) {
            long now=System.currentTimeMillis();
            DriverFinance.Report report=sim.report(7,ZoneId.systemDefault(),now);
            check(report.gross()==offer.getLong("fare")*100,"report counted unfinished trips");
            check(Long.valueOf(10025).equals(report.expenses()),"expenses duplicated or lost");
            check(Long.valueOf(0).equals(report.cost(DriverFinance.Cost.OTHER)),"zero recorded as unknown");
            check(report.perKilometer()!=null,"distance estimates lost");
            check(report.workingTimes.size()==1,"closed shift timing lost");
        }
        migrateV2(context);
        localization(context);
    }

    private static void migrateV2(Context context) throws Exception {
        context.deleteDatabase("driver_live.db");
        long now=System.currentTimeMillis();
        try (SQLiteDatabase old=context.openOrCreateDatabase("driver_live.db",Context.MODE_PRIVATE,null)) {
            old.execSQL("CREATE TABLE shift(id INTEGER PRIMARY KEY, online INTEGER, stage TEXT, since INTEGER, due INTEGER, payload TEXT, started INTEGER NOT NULL DEFAULT 0)");
            old.execSQL("INSERT INTO shift VALUES(1,0,'IDLE',0,0,'{}',0)");
            old.execSQL("CREATE TABLE trips(id TEXT PRIMARY KEY, ended INTEGER, result TEXT, fare INTEGER, payload TEXT)");
            JSONObject sample=new JSONObject().put("pickup","Өлөөн").put("dropoff","Үрүҥ Хайа");
            old.execSQL("INSERT INTO trips VALUES(?,?,?,?,?)",new Object[]{"legacy-1",now,"finish",350,sample.toString()});
            old.setVersion(2);
        }
        try (DriverOrders upgraded=new DriverOrders(context,false)) {
            check(upgraded.earnings()==350,"migration lost payout");
            check(upgraded.history().getJSONObject(0).getString("pickup").equals("Өлөөн"),"Unicode lost in migration");
            check(upgraded.expenses(LocalDate.now()).isEmpty(),"old wallet gained expenses");
            check(!upgraded.receivingOffers(),"migration changed driver availability");
        }
    }

    private static void localization(Context context) {
        DriverLocale.settings(context).edit().putString("language","sah").commit();
        DriverLocale yakut=new DriverLocale(context);
        check(yakut.isSakha(),"locale preference did not reload");
        check(yakut.get(R.string.driver_orders).equals("Сакаастар"),"Sakha resources were not loaded");
        String trainingLabel=yakut.get(R.string.driver_new_order_fare,250);
        check(trainingLabel.contains("250") && trainingLabel.contains("Саҥа"),"localized fare format lost");
        check(DriverLocale.searchKey("ӨЛӨӨН").equals("өлөөн"),"search lost Sakha case folding");
        check(yakut.requestLanguage("Үлэ").equals("sah"),"Sakha request language lost");
        DriverLocale.settings(context).edit().putString("language","ru").commit();
        DriverLocale russian=new DriverLocale(context);
        check(russian.get(R.string.driver_orders).equals("Заказы"),"Russian resources did not restore");
        check(russian.requestLanguage("Үлэ").equals("sah"),"mixed-language request not detected");
    }
}
