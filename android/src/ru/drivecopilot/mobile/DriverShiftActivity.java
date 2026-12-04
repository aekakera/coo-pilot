package ru.drivecopilot.mobile;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.location.*;
import android.net.ConnectivityManager;
import android.os.*;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import org.json.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.EnumMap;
import java.util.Locale;

public final class DriverShiftActivity extends Activity implements LocationListener {
    private static final int EXPORT_COPILOT_DIAGNOSTICS=64;
    private enum Tab {
        SHIFT(R.string.driver_air,"car"), ORDERS(R.string.driver_orders,"list"),
        PILOT(R.string.driver_copilot,"wave");

        final int label;
        final String icon;
        Tab(int label,String icon) { this.label=label; this.icon=icon; }
    }

    private enum PilotMode {
        ADVICE(R.string.driver_advice_only), CONFIRM(R.string.driver_with_confirmation), AUTO(R.string.driver_auto_demo);

        final int label;
        PilotMode(int label) { this.label=label; }
    }

    private final Handler clock = new Handler(Looper.getMainLooper());
    private DriverOrders orders;
    private DriverUi ui;
    private SharedPreferences prefs;
    private DriverLocale language;
    private NativeDriverMap map;
    private LinearLayout shiftBar, sheet;
    private DriverBottomBar shiftNavigation;
    private Tab navigationTab=Tab.SHIFT;
    private DriverOrderFeed orderFeed;
    private DriverOrderFeed.Category feedCategory=DriverOrderFeed.Category.ALL;
    private DriverAvailability shiftAvailability, feedAvailability;
    private FrameLayout shiftRoot;
    private View shiftMenu, shiftBack, shiftSettings;
    private TextView shiftTitle, shiftBadge;
    private ShiftPanel panel;
    private int restoredLevel=ShiftPanel.MEDIUM;
    private TextView metrics, rideTime;
    private ProgressBar rideProgress;
    private DriveApi api;
    private CooPilot pilot;
    private DriverVoice voicePreview;
    private CooConnection.Call connectionCheck;
    private Runnable connectionCheckDeadline;
    private CooConnection mapBackend;
    private CooConnection assistantConnection;
    private boolean serverMapChecked, serverTiles;
    private PilotMode pilotMode=PilotMode.CONFIRM;
    private TextView pilotModeControl, autoStop;
    private int autoMinFare, autoMaxPickup;
    private LocationManager gps;
    private boolean simulated, ready, connected, foreground;
    private boolean driverRestricted;
    private boolean offerDetails;
    private Tab offerReturn=Tab.SHIFT;
    private String shownFeedState;
    private int financeDays=7;
    private String stage;
    private long since, offerAt;
    private JSONObject currentOrder;
    private boolean online, receivingOffers;
    private double lat, lon;
    private final Runnable pulse = new Runnable() {
        public void run() {
            if (!ready) return;
            boolean network = getSystemService(ConnectivityManager.class).getActiveNetwork() != null;
            boolean networkChanged = connected != network;
            connected = network;
            if (networkChanged && connected) {
                serverMapChecked=false;
                refreshMapProviders();
            }
            if ("IDLE".equals(stage) && receivingOffers && System.currentTimeMillis() >= offerAt && orders.tick()) {
                render();
                signal();
            } else if (networkChanged) render();
            updateMetrics();
            if(orderFeed!=null)orderFeed.updateAge(since);
            acceptEligibleDemoOrder();
            clock.postDelayed(this, 500);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if(saved!=null) restoredLevel=saved.getInt("panelLevel",ShiftPanel.MEDIUM);
        prefs = DriverLocale.settings(this);
        language = new DriverLocale(this);
        gps = getSystemService(LocationManager.class);
        api = getApplication() instanceof DriveApi.DeviceProvider ? ((DriveApi.DeviceProvider)getApplication()).openDevice()
            : new DriveApi(getString(R.string.default_server), getSharedPreferences("map-settings", MODE_PRIVATE));
        DriverAccount.authenticate(this, this::open);
    }

    private void open() {
        DriverOfferReceiver.foreground(this);
        dismissSection();
        simulated = prefs.getBoolean("simulator", false);
        restorePilotMode();
        driverRestricted = false;
        if (orders != null) orders.close();
        orders = new DriverOrders(this, simulated);
        ui = new DriverUi(this, !theme().equals("light"), theme().equals("night"));
        language = ui.language;
        lat = Double.longBitsToDouble(prefs.getLong("lat", Double.doubleToLongBits(62.0264)));
        lon = Double.longBitsToDouble(prefs.getLong("lon", Double.doubleToLongBits(129.7135)));
        if (map != null) map.close();
        FrameLayout root = new FrameLayout(this);
        shiftRoot=root;
        root.setBackgroundColor(ui.background);
        getWindow().setStatusBarColor(ui.background);
        getWindow().setNavigationBarColor(ui.background);
        getWindow().getDecorView().setSystemUiVisibility(theme().equals("light") ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
        root.setOnApplyWindowInsetsListener(DriverUi::applySafeInsets);
        map = new NativeDriverMap(this,!theme().equals("light"),false,api.hasMapKey() ? api : null,true);
        if(!api.hasMapKey() && mapBackend!=null)
            map.setProviders(serverTiles?mapBackend:null,null);
        map.setImmersive(true);
        map.setDriverHeaderInset(56);
        map.showRealMap();
        map.setLocateAction(this::locate);
        if (simulated) map.setLocation(lat,lon);
        shiftBar=ui.row();
        shiftBar.setMinimumHeight(ui.dp(56));
        shiftBar.setPadding(ui.dp(12),ui.dp(4),ui.dp(12),ui.dp(4));
        shiftMenu=ui.iconButton("menu",msg(R.string.driver_open_menu),this::menu,true);
        shiftBar.addView(shiftMenu,new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));
        shiftBack=ui.iconButton("back",msg(R.string.driver_back),this::closeOffer);
        shiftBar.addView(shiftBack,new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));
        shiftTitle=ui.text("",23,ui.text,true);
        shiftTitle.setPadding(ui.dp(8),0,ui.dp(8),0);
        if(Build.VERSION.SDK_INT>=28)shiftTitle.setAccessibilityHeading(true);
        shiftBar.addView(shiftTitle,new LinearLayout.LayoutParams(0,-2,1));
        shiftAvailability=addAvailability(shiftBar,ui);
        shiftBadge=ui.badge(msg(R.string.driver_training),false);
        shiftBadge.setMaxWidth(ui.dp(92));
        shiftBar.addView(shiftBadge);
        shiftSettings=ui.iconButton("settings",msg(R.string.driver_settings),()->settings(()->selectTab(Tab.SHIFT)),true);
        shiftBar.addView(shiftSettings,new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));

        root.addView(map,new FrameLayout.LayoutParams(-1,-1));
        root.addView(shiftBar,new FrameLayout.LayoutParams(-1,-2,Gravity.TOP));
        autoStop=null;
        if (simulated) {
            autoStop=ui.button(msg(R.string.driver_stop_auto),true,this::restorePilotMode);
            autoStop.setContentDescription(msg(R.string.driver_stop_auto_description));
            autoStop.setVisibility(View.GONE);
            FrameLayout.LayoutParams stopPos=new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.START);
            stopPos.setMargins(ui.dp(8),ui.dp(56),ui.dp(60),0);
            root.addView(autoStop,stopPos);
        }
        LinearLayout overlay=ui.column();
        overlay.addView(new Space(this),new LinearLayout.LayoutParams(-1,0,1));
        root.addView(overlay,new FrameLayout.LayoutParams(-1,-1));
        panel = new ShiftPanel(this,ui,panel==null ? restoredLevel : panel.level());
        sheet=panel.details;
        overlay.addView(panel,new LinearLayout.LayoutParams(-1,ui.dp(280)));
        ShiftPanel attachedPanel=panel;
        map.setExploreAction(panel::exploreMap);
        navigationTab=Tab.SHIFT;
        shiftNavigation=addNavigation(overlay,ui,Tab.SHIFT);
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,oright,ob)->
            fitPanel(attachedPanel));
        shiftNavigation.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,oright,ob)->fitPanel(attachedPanel));
        attachedPanel.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,oright,ob)->fitPanel(attachedPanel));
        shiftBar.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,oright,ob)->{
            if(b-t!=ob-ot)map.setDriverHeaderInset((int)Math.ceil((b-t)/getResources().getDisplayMetrics().density));
            fitPanel(attachedPanel);
        });
        setContentView(root);
        ready = true;
        connected = getSystemService(ConnectivityManager.class).getActiveNetwork() != null;
        refreshMapProviders();
        render();
        clock.removeCallbacks(pulse);
        clock.post(pulse);
    }

    private void fitPanel(ShiftPanel attached) {
        if(attached!=panel || shiftRoot==null)return;
        ViewGroup.MarginLayoutParams navigationSize=(ViewGroup.MarginLayoutParams)shiftNavigation.getLayoutParams();
        int navigation=shiftNavigation.getVisibility()==View.GONE ? 0
            : shiftNavigation.getHeight()+navigationSize.topMargin+navigationSize.bottomMargin;
        ViewGroup.MarginLayoutParams panelSize=(ViewGroup.MarginLayoutParams)attached.getLayoutParams();
        attached.viewport(shiftRoot.getHeight()-shiftRoot.getPaddingTop()-shiftRoot.getPaddingBottom()
            -navigation-panelSize.topMargin-ui.dp(4));
        map.setDriverBottomInset(attached.getHeight()+navigation+panelSize.topMargin);
    }

    private DriverBottomBar addNavigation(LinearLayout parent,DriverUi chrome,Tab selected) {
        Tab previous=navigationTab;
        DriverBottomBar nav=new DriverBottomBar(this,chrome,previous.ordinal());
        nav.setContentDescription(chrome.msg(R.string.driver_navigation));
        nav.setBackground(chrome.shape(theme().equals("dark")?0xff2c313c:chrome.surface,28,false));
        chrome.pad(nav,4);
        for(Tab tab:Tab.values()){
            View item=chrome.tab(chrome.msg(tab.label),tab.icon,tab==selected,()->selectTab(tab));
            nav.addView(item,new LinearLayout.LayoutParams(0,-2,1));
        }
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(-1,-2);
        size.setMargins(chrome.dp(12),chrome.dp(8),chrome.dp(12),chrome.dp(8));
        parent.addView(nav,size);
        navigationTab=selected;
        nav.move(previous.ordinal(),selected.ordinal());
        return nav;
    }

    private void selectTab(Tab tab) {
        if(driverRestricted && tab!=Tab.SHIFT && tab!=Tab.PILOT){
            Toast.makeText(this,msg(R.string.driver_driving_notice),Toast.LENGTH_SHORT).show();
            return;
        }
        switch(tab){
            case SHIFT:
                dismissSection();
                shiftNavigation.move(navigationTab.ordinal(),Tab.SHIFT.ordinal());
                if(navigationTab!=Tab.SHIFT)ui.enter(panel);
                navigationTab=Tab.SHIFT;
                break;
            case ORDERS: ordersTab(); break;
            case PILOT: if(pilot==null)assistant(); break;
        }
    }
    private void render() {
        sheet.removeAllViews();
        panel.clearActions();

        rideTime=null;
        rideProgress=null;
        String oldStage=stage;
        stage = orders.stage();
        boolean offer=stage.equals("OFFERED");
        boolean moving=stage.equals("TO_PICKUP") || stage.equals("IN_TRIP");
        boolean restricting = prefs.getBoolean("driving_mode", true)
            && moving;
        if (restricting != driverRestricted) {
            driverRestricted = restricting;
            panel.driving(restricting);
            map.driving(restricting);
            if (pilot != null) pilot.driving(restricting);
            else if (restricting) dismissSection();
        }
        online = orders.online();
        receivingOffers = orders.receivingOffers();
        offerAt = orders.nextOfferAt();
        currentOrder = orders.order();
        since = orders.stageSince();
        JSONObject o = currentOrder;
        if(!offer)offerDetails=false;
        updateShiftChrome(moving);
        boolean trip = stage.equals("IN_TRIP");
        if (!stage.equals("IDLE")) {
            map.setDriverStops(o.optDouble("pickupLat"),o.optDouble("pickupLon"),
                o.optDouble("dropoffLat"),o.optDouble("dropoffLon"));
            if(offer){
                if(offerDetails){
                    sheet.addView(figure(o.optLong("fare")+" ₽",34,ui.text));
                    ui.add(sheet,ui.text(msg(R.string.driver_passenger_fare),12,ui.muted,false),2);
                }else sheet.addView(offerHeading(o.optLong("fare")));
                offerStop(sheet,msg(R.string.driver_pickup),o.optString("pickup"),0xff56beef);
                offerStop(sheet,msg(R.string.driver_destination),o.optString("dropoff"),ui.accentInk);
                if(offerDetails){
                    LinearLayout route=ui.row();
                    String pickupLength=knownLength(o,"pickupEstimateM");
                    String tripLength=knownLength(o,"tripEstimateM");
                    if(pickupLength!=null)offerFact(route,R.string.driver_to_pickup,pickupLength);
                    if(tripLength!=null)offerFact(route,R.string.driver_trip,tripLength);
                    if(o.has("commission"))offerFact(route,R.string.driver_take_home,
                        (o.optLong("fare")-o.optLong("commission"))+" ₽");
                    if(route.getChildCount()>0){
                        ui.separator(sheet,8);
                        sheet.addView(route);
                    }
                    orderFacts(sheet,o);
                }
            } else if(moving) {
                rideHeader(trip?R.string.driver_in_trip:R.string.driver_to_pickup);
                stopRow(msg(trip?R.string.driver_destination:R.string.driver_pickup),
                    o.optString(trip?"dropoff":"pickup"),trip?ui.accentInk:0xff56beef);
                if(!driverRestricted)orderFacts(sheet,o);
            } else {
                int label=stage.equals("ACCEPTED")?R.string.driver_accepted
                    : stage.equals("ARRIVED")?R.string.driver_arrived:R.string.driver_waiting_passenger;
                sheet.addView(labelAndValue(msg(label),o.optLong("fare")+" ₽",ui.text));
                stopRow(msg(R.string.driver_pickup),o.optString("pickup"),0xff56beef);
                orderFacts(sheet,o);
            }
        } else {
            map.setDriverStops(Double.NaN,Double.NaN,Double.NaN,Double.NaN);
            sheet.addView(ui.text(msg(R.string.driver_shift),24,ui.text,true));
            ui.separator(sheet,12);
            LinearLayout figures=ui.row();
            financeCell(figures,R.string.driver_earnings,orders.shiftEarnings()+" ₽");
            financeCell(figures,R.string.driver_trip_count,String.valueOf(orders.shiftTrips()));
            sheet.addView(figures);
            ui.separator(sheet,0);
            LinearLayout nearby=ui.row();
            nearby.addView(ui.text(msg(R.string.driver_orders_nearby),17,ui.text,true),new LinearLayout.LayoutParams(0,-2,1));
            TextView all=ui.text(msg(R.string.driver_all_orders),13,ui.accentInk,true);
            all.setGravity(Gravity.CENTER);
            all.setMinimumHeight(ui.dp(44));
            ui.tappable(all,ui.surface,10,false,this::ordersTab);
            nearby.addView(all);
            sheet.addView(nearby);
            ui.add(sheet,ui.text(msg(idleFeedMessage()),13,ui.muted,false),4);
        }
        metrics=ui.text("",13,ui.muted,false);
        ui.add(sheet,metrics,8);
        switch(stage) {
            case "IDLE":
                if(!simulated){
                    button(msg(R.string.driver_start_training),true,this::startTraining);
                    break;
                }
                button(orders.online() ? msg(R.string.driver_shift_end) : msg(R.string.driver_shift_begin),true,()->{
                    orders.setOnline(!orders.online()); render();
                    if (orders.online()) DriverOfferReceiver.askPermission(this);
                }); break;
            case "OFFERED":
                if(!offerDetails){
                    button(msg(R.string.driver_request_details),true,()->openOffer(Tab.SHIFT));
                    if(!"OFFERED".equals(oldStage))panel.settle(ShiftPanel.MEDIUM,false);
                    break;
                }
                action(msg(R.string.driver_accept_fare,o.optLong("fare")),"accept");
                TextView skip=ui.button(msg(R.string.driver_skip_order),false,()->act("decline"));
                panel.secondaryActions(simulated
                    ? pairedActions(ui.button(msg(R.string.driver_own_price),false,this::bid),skip,.5f) : skip);
                break;
            case "ACCEPTED": action(msg(R.string.driver_depart),"depart"); break;
            case "TO_PICKUP": action(msg(R.string.driver_arrived),"arrive"); break;
            case "ARRIVED": action(msg(R.string.driver_wait_begin),"wait"); break;
            case "WAITING": action(msg(R.string.driver_trip_begin),"start"); break;
            case "IN_TRIP": action(msg(R.string.driver_trip_finish),"finish"); break;
        }
        if(moving){
            TextView action=(TextView)panel.actions.getChildAt(0);
            panel.clearActions();
            panel.actions.addView(pairedActions(action,ui.button(msg(R.string.driver_copilot),false,this::assistant),.6f));
        }
        if(!moving && "IDLE".equals(stage) && online)
            button(msg(R.string.driver_ask_copilot),false,this::assistant);
        if (!driverRestricted && !stage.equals("IDLE") && !stage.equals("OFFERED")) button(msg(R.string.driver_cancel_order),false,()->dialog()
            .setMessage(msg(R.string.driver_cancel_order_question)).setNegativeButton(msg(R.string.driver_continue_order),null).setPositiveButton(msg(R.string.driver_cancel_action),(d,w)->act("cancel")).show());
        if(simulated && (stage.equals("ARRIVED") || stage.equals("WAITING") || stage.equals("ACCEPTED"))) button(msg(R.string.driver_passenger_chat),false,this::passengerChat);

        updateMetrics();
        refreshOrderFeed();
        if(pilot!=null)pilot.shiftChanged();
        ui.enter(sheet);
    }

    private void updateShiftChrome(boolean moving) {
        shiftTitle.setText(offerDetails?msg(R.string.driver_request_details):moving?msg(R.string.driver_trip):msg(R.string.driver_shift));
        shiftTitle.setGravity(offerDetails||moving?Gravity.CENTER:Gravity.START);
        shiftTitle.setVisibility(offerDetails||moving?View.VISIBLE:View.GONE);
        shiftAvailability.setVisibility(offerDetails||moving?View.GONE:View.VISIBLE);
        shiftAvailability.update(receivingOffers&&canChangeAvailability(),canChangeAvailability());
        if(feedAvailability!=null)feedAvailability.update(receivingOffers&&canChangeAvailability(),canChangeAvailability());
        shiftBack.setVisibility(offerDetails?View.VISIBLE:View.GONE);
        shiftMenu.setVisibility(offerDetails||driverRestricted?View.GONE:View.VISIBLE);
        shiftSettings.setVisibility(offerDetails||driverRestricted?View.GONE:View.VISIBLE);
        shiftBadge.setVisibility(simulated && moving?View.VISIBLE:View.GONE);
        shiftBar.setBackgroundColor(offerDetails?ui.background:android.graphics.Color.TRANSPARENT);
        shiftNavigation.setVisibility(offerDetails||driverRestricted?View.GONE:View.VISIBLE);
        map.showDriverControls(!offerDetails);
        panel.orderDetails(offerDetails);
        panel.floating(false);
        shiftRoot.post(()->fitPanel(panel));
    }

    private DriverAvailability addAvailability(LinearLayout bar,DriverUi chrome){
        DriverAvailability control=new DriverAvailability(this,chrome,this::changeAvailability);
        LinearLayout.LayoutParams width=new LinearLayout.LayoutParams(0,-2,1);
        width.setMargins(chrome.dp(8),0,chrome.dp(8),0);
        bar.addView(control,width);
        return control;
    }

    private boolean canChangeAvailability(){
        return "IDLE".equals(stage) || "OFFERED".equals(stage);
    }

    private void changeAvailability(boolean available){
        if(!canChangeAvailability() || available==receivingOffers)return;
        if(!simulated){
            boolean fromFeed=orderFeed!=null;
            dialog().setTitle(msg(R.string.driver_demo_shift_begin_question))
                .setMessage(msg(R.string.driver_dispatch_unavailable))
                .setNegativeButton(msg(R.string.driver_cancel),null)
                .setPositiveButton(msg(R.string.driver_start_training),(d,w)->startTraining(fromFeed)).show();
            return;
        }
        if(!online)orders.setOnline(true);
        else orders.setOfferAvailability(available);
        if(!available){
            if(pilotMode==PilotMode.AUTO)restorePilotMode();
            DriverOfferReceiver.foreground(this);
        }
        render();
        if(available)DriverOfferReceiver.askPermission(this);
    }

    private void openOffer(Tab from) {
        if(!"OFFERED".equals(orders.stage())) {
            render();
            return;
        }
        offerReturn=from;
        offerDetails=true;
        dismissSection();
        render();
        panel.settle(ShiftPanel.EXPANDED,false);
    }

    private void closeOffer() {
        if(!offerDetails)return;
        offerDetails=false;
        render();
        panel.settle(ShiftPanel.MEDIUM,false);
        if(offerReturn==Tab.ORDERS)ordersTab();
    }

    private LinearLayout offerHeading(long amount) {
        LinearLayout row=ui.row();
        TextView fare=ui.text(amount+" ₽",32,ui.text,true);
        fare.setFontFeatureSettings("tnum");
        row.addView(fare,new LinearLayout.LayoutParams(0,-2,1));
        TextView marker=ui.badge(msg(R.string.driver_new_order),true);
        marker.setMaxWidth(ui.dp(112));
        row.addView(marker);
        return row;
    }

    private LinearLayout labelAndValue(String label,String amount,int ink) {
        LinearLayout row=ui.row();
        TextView name=ui.text(label,17,ink,true);
        name.setPadding(0,0,ui.dp(8),0);
        row.addView(name,new LinearLayout.LayoutParams(0,-2,1));
        TextView number=ui.text(amount,24,ink,true);
        number.setFontFeatureSettings("tnum");
        row.addView(number);
        return row;
    }

    private void orderFacts(LinearLayout parent,JSONObject order) {
        String passenger=order.optString("passenger");
        if(order.has("passengerRating"))passenger+=String.format(Locale.forLanguageTag("ru-RU"),
            "  ★ %.1f",order.optDouble("passengerRating"));
        String payment=language.payment(order.optString("payment"));
        String conditions=language.orderConditions(order.optString("conditions"));
        if(passenger.isEmpty() && payment.isEmpty() && conditions.isEmpty() && !order.has("commission"))return;
        ui.separator(parent,12);
        String details=passenger.isEmpty()?payment:payment.isEmpty()?passenger:passenger+" · "+payment;
        if(!details.isEmpty())ui.add(parent,ui.text(details,14,ui.muted,false),8);
        if(!conditions.isEmpty())ui.add(parent,ui.text(conditions,14,ui.muted,false),6);
        if(order.has("commission")){
            long commission=order.optLong("commission");
            ui.add(parent,ui.text(msg(R.string.driver_deduction,commission,order.optLong("fare")-commission),
                14,ui.text,true),6);
        }
    }

    private void rideHeader(int label) {
        LinearLayout card=ui.card(ui.soft);
        ui.pad(card,12);
        if(simulated){
            LinearLayout row=ui.row();
            LinearLayout text=ui.column();
            text.addView(ui.text(msg(label),17,ui.accentInk,true));
            ui.add(text,ui.text(msg(R.string.driver_trip_time_left),12,ui.muted,false),4);
            row.addView(text,new LinearLayout.LayoutParams(0,-2,1));
            rideTime=ui.text("",25,ui.accentInk,true);
            rideTime.setFontFeatureSettings("tnum");
            row.addView(rideTime);
            card.addView(row);
            rideProgress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
            rideProgress.setMax(30);
            rideProgress.setProgressTintList(android.content.res.ColorStateList.valueOf(ui.accentInk));
            rideProgress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(ui.raised));
            rideProgress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(-1,ui.dp(4));
            size.topMargin=ui.dp(8);
            card.addView(rideProgress,size);
        }else card.addView(ui.text(msg(label),17,ui.accentInk,true));
        sheet.addView(card);
    }

    private void startTraining() { startTraining(false); }

    private void startTraining(boolean showFeed) {
        prefs.edit().putBoolean("simulator",true).apply();
        open();
        if(!orders.online() && "IDLE".equals(orders.stage())) {
            orders.setOnline(true);
            render();
        }
        DriverOfferReceiver.askPermission(this);
        if(showFeed)ordersTab();
    }

    private void button(String text,boolean primary,Runnable action) { (primary ? panel.actions : sheet).addView(ui.button(text,primary,action)); }

    private LinearLayout pairedActions(TextView first,TextView second,float preferred) {
        int gap=ui.dp(8);
        int panelWidth=panel.getWidth()>0?panel.getWidth():getResources().getDisplayMetrics().widthPixels;
        int width=panelWidth-panel.actions.getPaddingLeft()-panel.actions.getPaddingRight()-gap;
        float minFirst=first.getPaint().measureText(first.getText().toString())+first.getPaddingLeft()+first.getPaddingRight();
        float minSecond=second.getPaint().measureText(second.getText().toString())+second.getPaddingLeft()+second.getPaddingRight();
        if(minFirst+minSecond>width){
            LinearLayout stack=ui.column();
            stack.addView(first);
            ui.add(stack,second,6);
            return stack;
        }
        LinearLayout row=ui.row();
        float firstWidth=Math.max(minFirst,Math.min(width-minSecond,width*preferred));
        row.addView(first,new LinearLayout.LayoutParams(0,-2,firstWidth));
        LinearLayout.LayoutParams rest=new LinearLayout.LayoutParams(0,-2,width-firstWidth);
        rest.setMarginStart(gap);
        row.addView(second,rest);
        return row;
    }
    private void action(String label,String command) { button(label,true,()->act(command)); }
    private void act(String command) { act(command, true); }

    private void act(String command, boolean showRating) {
        JSONObject o = orders.order();
        try {
            DriverOrders.transition(orders.stage(),command);
        } catch(IllegalStateException unavailable) {
            render();
            Toast.makeText(this,msg(R.string.driver_action_unavailable),Toast.LENGTH_SHORT).show();
            return;
        }
        orders.act(command);
        sheet.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        if (simulated && (command.equals("finish") || command.equals("arrive"))) {
            String stop = command.equals("finish") ? "dropoff" : "pickup";
            lat = o.optDouble(stop+"Lat"); lon = o.optDouble(stop+"Lon");
            prefs.edit().putLong("lat",Double.doubleToLongBits(lat)).putLong("lon",Double.doubleToLongBits(lon)).apply();
            map.setLocation(lat,lon);
        }
        render();
        if (showRating && command.equals("finish")) {
            RatingBar stars = new RatingBar(this,null,android.R.attr.ratingBarStyle);
            stars.setNumStars(5);
            stars.setStepSize(1);
            stars.setContentDescription(msg(R.string.driver_passenger_rating));
            LinearLayout summary = ui.column();
            ui.pad(summary,16);
            summary.addView(ui.text(msg(R.string.driver_credited, o.optLong("fare")),24,ui.text,true));
            summary.addView(ui.text(o.optString("pickup")+" → "+o.optString("dropoff"),15,ui.muted,false));
            summary.addView(ui.text(msg(R.string.driver_rating_optional),15,ui.text,false));
            summary.addView(stars,new LinearLayout.LayoutParams(-2,-2));
            final DriverOrders source = orders;
            dialog().setTitle(msg(R.string.driver_trip_finished)).setView(summary)
                .setPositiveButton(msg(R.string.driver_ready),(d,w)->{
                    int rating = Math.round(stars.getRating());
                    if (rating > 0) source.rate(o.optString("id"),rating);
                }).show();
        }
    }

    private void bid(){
        final String id=currentOrder.optString("id");
        EditText amount=new EditText(this);
        amount.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        amount.setSingleLine();
        amount.setText(String.valueOf(currentOrder.optLong("fare")));
        amount.setSelectAllOnFocus(true);
        ui.styleInput(amount);
        AlertDialog dialog=dialog().setTitle(msg(R.string.driver_own_price_rubles)).setMessage(msg(R.string.driver_bid_explanation)).setView(amount)
            .setNegativeButton(msg(R.string.driver_back),null).setPositiveButton(msg(R.string.driver_offer_price),null).create();
        dialog.show();
        dialog.getButton(-1).setOnClickListener(v->{
            String value=amount.getText().toString();
            if(!value.matches("[1-9][0-9]{0,5}") || Long.parseLong(value)>100000){amount.setError(msg(R.string.driver_price_error));return;}
            boolean accepted=orders.acceptTrainingBid(id,Long.parseLong(value));
            dialog.dismiss();
            render();
            if(!accepted)Toast.makeText(this,msg(R.string.driver_context_changed),Toast.LENGTH_SHORT).show();
        });
    }
    private void updateMetrics() {
        long seconds = Math.max(0,(System.currentTimeMillis()-since)/1000);
        String msg;
        switch(stage) {
            case "IDLE": msg = !simulated ? msg(R.string.driver_dispatch_unavailable)
                : receivingOffers ? msg(R.string.driver_online_search)
                : online ? msg(R.string.driver_status_paused) : msg(R.string.driver_offline_shift); break;
            case "WAITING": msg = msg(R.string.driver_waiting_time, seconds / 60, seconds % 60); break;
            case "ARRIVED": msg = msg(R.string.driver_arrived); break;
            case "OFFERED": msg = msg(R.string.driver_new_order); break;
            case "ACCEPTED": msg = msg(R.string.driver_accepted); break;
            case "TO_PICKUP": msg = msg(R.string.driver_departed); break;
            default: msg = msg(R.string.driver_trip);
        }
        if (!connected) msg += " · " + msg(R.string.driver_no_connection);
        panel.summarize(stage.equals("OFFERED") ? msg(R.string.driver_new_order_fare,currentOrder.optLong("fare")) : msg);
        if(rideTime!=null){
            int remaining=(int)Math.max(0,30-seconds);
            String timer=String.format(Locale.ROOT,"0:%02d",remaining);
            if(!timer.contentEquals(rideTime.getText()))rideTime.setText(timer);
            rideProgress.setProgress(30-remaining);
        }
        metrics.setVisibility(stage.equals("OFFERED")?View.GONE:View.VISIBLE);
        if (!msg.contentEquals(metrics.getText())) metrics.setText(msg);
    }
    private void signal() {
        if (prefs.getBoolean("sound",true)) {
            android.media.Ringtone tone = android.media.RingtoneManager.getRingtone(this,android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION));
            if (tone != null) tone.play();
        }
        sheet.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
    }
    private void info(String message) { dialog().setMessage(message).setPositiveButton(msg(R.string.driver_close),null).show(); }
    private String knownLength(JSONObject order,String field){
        double meters=order.optDouble(field);
        return Double.isFinite(meters) && meters>=0 ? length(meters) : null;
    }
    private String length(double meters){
        return meters<1000 ? Math.round(meters)+" м" : String.format(Locale.forLanguageTag("ru-RU"),"%.1f км",meters/1000);
    }
    private void offerFact(LinearLayout row,int label,String initial){
        LinearLayout cell=ui.column();
        cell.addView(ui.text(msg(label),12,ui.muted,false));
        TextView value=figure(initial,15,ui.text);
        ui.add(cell,value,3);
        row.addView(cell,new LinearLayout.LayoutParams(0,-2,1));
    }
    private void offerStop(LinearLayout parent,String label,String address,int color){
        LinearLayout row=ui.row();
        row.setGravity(Gravity.TOP);
        View dot=new View(this);
        dot.setBackground(ui.shape(color,5,false));
        LinearLayout.LayoutParams mark=new LinearLayout.LayoutParams(ui.dp(8),ui.dp(8));
        mark.topMargin=ui.dp(5);
        mark.setMarginEnd(ui.dp(10));
        row.addView(dot,mark);
        LinearLayout lines=ui.column();
        lines.addView(ui.text(label,12,ui.muted,false));
        ui.add(lines,ui.text(address,15,ui.text,true),2);
        row.addView(lines,new LinearLayout.LayoutParams(0,-2,1));
        ui.add(parent,row,8);
    }
    private void stopRow(String label,String address,int color) {
        LinearLayout row=ui.row();
        View dot=new View(this);
        dot.setBackground(ui.shape(color,5,false));
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(ui.dp(8),ui.dp(8));
        size.rightMargin=ui.dp(9);
        row.addView(dot,size);
        LinearLayout text=ui.column();
        text.addView(ui.text(address,16,ui.text,true));
        ui.add(text,ui.text(label,13,ui.muted,false),3);
        row.addView(text,new LinearLayout.LayoutParams(0,-2,1));
        ui.add(sheet,row,8);
    }
    private void menu() {
        if (driverRestricted) {
            Toast.makeText(this, msg(R.string.driver_driving_notice), Toast.LENGTH_SHORT).show();
            return;
        }
        Dialog drawer=new Dialog(this);
        LinearLayout list=ui.column();
        list.setPadding(ui.dp(12),ui.dp(16),ui.dp(12),ui.dp(16));
        list.setBackgroundColor(ui.background);
        list.addView(ui.actionRow(DriverAccount.name(this),msg(R.string.driver_profile),"person",()->{
            drawer.dismiss();
            profile();
        }));
        ui.separator(list,12);
        int[] labels={R.string.driver_shift,R.string.driver_orders,R.string.driver_copilot,
            R.string.driver_finance_title,R.string.driver_settings};
        String[] icons={"car","list","wave","chart","settings"};
        Runnable[] actions={()->selectTab(Tab.SHIFT),this::ordersTab,this::assistant,this::totals,
            ()->settings(()->selectTab(navigationTab))};
        for(int i=0;i<labels.length;i++){
            final Runnable action=actions[i];
            ui.add(list,ui.actionRow(msg(labels[i]),null,icons[i],()->{drawer.dismiss();action.run();}),i==0?0:8);
        }
        ScrollView scroll=new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(list);
        drawer.setContentView(scroll);
        Window win=drawer.getWindow();
        win.setBackgroundDrawableResource(android.R.color.transparent);
        win.setGravity(Gravity.START);
        win.setLayout(Math.min(ui.dp(310),getResources().getDisplayMetrics().widthPixels*4/5),-1);
        drawer.show();
    }
    private LinearLayout section;
    private Runnable sectionParent;
    private Runnable settingsParent=this::profile;

    String msg(int id, Object... args) { return language.get(id, args); }
    DriverLocale language() { return language; }
    boolean drivingRestricted() { return driverRestricted; }
    boolean hasInternet() { return connected; }
    CooConnection assistantServer(){
        if(assistantConnection==null)assistantConnection=new CooConnection(this);
        return assistantConnection;
    }

    private String theme() { return DriverUi.theme(prefs); }

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this, theme().equals("light")
            ? android.R.style.Theme_Material_Light_Dialog_Alert : android.R.style.Theme_Material_Dialog_Alert);
    }

    boolean closeSection() {
        if (section == null) return false;
        Runnable parent = sectionParent;
        dismissSection();
        if (parent != null) parent.run();
        else{
            shiftNavigation.move(navigationTab.ordinal(),Tab.SHIFT.ordinal());
            navigationTab=Tab.SHIFT;
        }
        return true;
    }

    private void dismissSection() {
        pilotModeControl=null;
        feedAvailability=null;
        orderFeed=null;
        shownFeedState=null;
        if (voicePreview != null) {
            voicePreview.shutdown();
            voicePreview=null;
        }
        cancelConnectionCheck();
        if (section != null && section.getParent() instanceof ViewGroup){
            if(section.hasFocus()){
                android.view.inputmethod.InputMethodManager keyboard=getSystemService(android.view.inputmethod.InputMethodManager.class);
                if(keyboard!=null)keyboard.hideSoftInputFromWindow(section.getWindowToken(),0);
            }
            ((ViewGroup)section.getParent()).removeView(section);
        }
        if(pilot!=null){
            pilot.close();
            pilot=null;
            getWindow().setStatusBarColor(ui.background);
            getWindow().setNavigationBarColor(ui.background);
            getWindow().getDecorView().setSystemUiVisibility(theme().equals("light")
                ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
        }
        section = null;
        sectionParent = null;
        if(shiftRoot!=null)shiftRoot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    }

    private LinearLayout page(String title, Runnable parent) {
        return page(title,parent,ui,null,false);
    }

    private LinearLayout page(String title,Runnable parent,DriverUi chrome,Tab tab,boolean full) {
        dismissSection();
        sectionParent = parent;
        section = chrome.column();
        section.setBackgroundColor(chrome.background);
        section.setClickable(true);
        section.setFocusableInTouchMode(true);
        section.setOnApplyWindowInsetsListener(DriverUi::applySafeInsets);
        LinearLayout bar=chrome.row();
        bar.setPadding(chrome.dp(16),chrome.dp(4),chrome.dp(16),chrome.dp(4));
        bar.setMinimumHeight(chrome.dp(56));
        boolean assistantScreen=tab==Tab.PILOT && full;
        boolean feedScreen=tab==Tab.ORDERS && parent==null;
        if(feedScreen) {
            bar.addView(chrome.iconButton("menu",msg(R.string.driver_open_menu),this::menu,true));
            feedAvailability=addAvailability(bar,chrome);
            feedAvailability.update(receivingOffers&&canChangeAvailability(),canChangeAvailability());
            bar.addView(chrome.iconButton("settings",msg(R.string.driver_settings),()->settings(this::ordersTab),true));
        }else if(assistantScreen ? driverRestricted : parent!=null || full){
            View back=chrome.iconButton("back",msg(R.string.driver_back),this::closeSection,tab!=Tab.PILOT);
            bar.addView(back,new LinearLayout.LayoutParams(chrome.dp(48),chrome.dp(48)));
        }
        if(!feedScreen){
            TextView heading=chrome.text(title,22,chrome.text,true);
            heading.setPadding(chrome.dp(4),0,chrome.dp(8),0);
            if(Build.VERSION.SDK_INT>=28)heading.setAccessibilityHeading(true);
            bar.addView(heading,new LinearLayout.LayoutParams(0,-2,1));
        }
        if(assistantScreen && !driverRestricted){
            bar.setBackgroundColor(chrome.surface);
            bar.addView(chrome.iconButton("settings",msg(R.string.driver_voice_settings),
                ()->pilotVoiceSettings(this::assistant)));
        }
        section.addView(bar,new LinearLayout.LayoutParams(-1,-2));
        if(feedScreen)chrome.separator(section,0);
        LinearLayout body=chrome.column();
        View content=body;
        if (full) section.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        else {
            ScrollView scroll = new ScrollView(this);
            content=scroll;
            body.setPadding(chrome.dp(16),chrome.dp(12),chrome.dp(16),chrome.dp(16));
            scroll.addView(body);
            section.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        }
        DriverBottomBar navigation=tab!=null && !driverRestricted?addNavigation(section,chrome,tab):null;
        if(assistantScreen && navigation!=null && Build.VERSION.SDK_INT>=30){
            section.setOnApplyWindowInsetsListener((view,insets)->{
                DriverUi.applySafeInsets(view,insets);
                boolean keyboard=insets.isVisible(WindowInsets.Type.ime());
                navigation.setVisibility(keyboard?View.GONE:View.VISIBLE);
                if(pilot!=null)pilot.keyboardVisible(keyboard);
                return insets;
            });
        }
        FrameLayout host = findViewById(android.R.id.content);
        host.addView(section,new FrameLayout.LayoutParams(-1,-1));
        if(shiftRoot!=null)shiftRoot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        section.requestFocus();
        chrome.enter(content);
        section.requestApplyInsets();
        return body;
    }

    private void detail(LinearLayout body,String value,int size,boolean strong) {
        TextView line = ui.text(value,size,strong ? ui.text : ui.muted,strong);
        line.setPadding(0,ui.dp(7),0,ui.dp(7));
        body.addView(line);
    }

    private void pref(LinearLayout body,String name,boolean checked,Runnable action) {
        Switch toggle = new Switch(this);
        toggle.setText(name);
        toggle.setTextSize(17);
        toggle.setTextColor(ui.text);
        toggle.setMinHeight(ui.dp(56));
        toggle.setChecked(checked);
        toggle.setOnClickListener(v->action.run());
        body.addView(toggle);
    }

    private void assistant() {
        DriverUi pilotUi=new DriverUi(this,!theme().equals("light"),theme().equals("night"));
        Runnable previous=orderFeed!=null?this::ordersTab:null;
        LinearLayout body=page(msg(R.string.driver_copilot),previous,pilotUi,Tab.PILOT,true);
        pilot=new CooPilot(this,pilotUi,api,body,simulated);
        pilot.activate();
    }

    String orderToken() {
        return orderToken(orders.receivingOffers(),orders.stage(),orders.stageSince(),orders.order().optString("id"));
    }

    private String orderToken(boolean onLine,String phase,long since,String id) {
        return simulated+"/"+onLine+"/"+phase+"/"+since+"/"+id;
    }

    JSONObject pilotState() throws JSONException {
        String liveStage = orders.stage();
        JSONObject order = orders.order();
        JSONObject state = new JSONObject().put("simulated",simulated).put("stage",liveStage)
            .put("online",orders.receivingOffers());
        if (!simulated) return state;
        state.put("earnings",orders.shiftEarnings()).put("trips",orders.shiftTrips());
        if ("IDLE".equals(liveStage)) return state;
        String id = order.optString("id");
        if (!id.isEmpty()) state.put("order_id",id).put("fare",order.getLong("fare"));
        if (id.isEmpty() || !liveStage.equals(stage) || !id.equals(currentOrder.optString("id"))) return state;
        putRouteEstimate(state,"trip_m",order.optDouble("tripEstimateM"));
        putRouteEstimate(state,"pickup_m",order.optDouble("pickupEstimateM"));
        return state;
    }

    private static void putRouteEstimate(JSONObject state,String key,double value) throws JSONException {
        if (Double.isFinite(value) && value>=0) state.put(key,Math.round(value));
    }

    String pilotAdvice() {
        if ("IDLE".equals(stage)) return receivingOffers ? msg(R.string.driver_advice_no_orders)
            : online ? msg(R.string.driver_status_paused) : msg(R.string.driver_shift_closed);
        long fare=currentOrder.optLong("fare");
        if (!"OFFERED".equals(stage)) return msg(R.string.driver_advice_current, fare, metrics.getText().toString().split("\n")[0]);
        return msg(R.string.driver_advice_no_route, fare, language.payment(currentOrder.optString("payment")));
    }
    String pilotRead(String action) {
        switch(action){
            case "earnings": case "shift_review": return msg(R.string.driver_read_earnings, orders.shiftEarnings(), orders.shiftTrips());
            case "explain": case "compare_orders": case "strategy": case "repeat": return pilotAdvice();
            case "help": return msg(R.string.driver_local_help);
            default: return msg(R.string.driver_local_no_data);
        }
    }
    String pilotRestriction(String action,long price,String token) {
        if (!simulated) return msg(R.string.driver_training_only);
        if (pilotMode==PilotMode.ADVICE) return msg(R.string.driver_advice_only_active);
        if (!orderToken().equals(token)) return msg(R.string.driver_context_changed);
        String liveStage = orders.stage();
        if (action.equals("bid")) {
            if (price<1 || price>100000) return msg(R.string.driver_price_error);
            return liveStage.equals("OFFERED") ? null : msg(R.string.driver_price_change_unavailable);
        }
        if (action.equals("online") || action.equals("offline")) {
            return liveStage.equals("IDLE") ? null : msg(R.string.driver_finish_order_first);
        }
        try {
            DriverOrders.transition(liveStage,action);
            return null;
        } catch (IllegalStateException unavailable) {
            return msg(R.string.driver_action_unavailable);
        }
    }

    private void acceptEligibleDemoOrder() {
        if (!foreground || !receivingOffers || pilotMode!=PilotMode.AUTO || autoMinFare<1 || !simulated || !"OFFERED".equals(stage)
                || !currentOrder.optBoolean("simulated") || currentOrder.optLong("fare")<autoMinFare) return;
        if (autoMaxPickup>0) {
            double distance=currentOrder.optDouble("pickupEstimateM");
            if (!Double.isFinite(distance) || distance<0 || distance>autoMaxPickup) return;
        }
        String token=orderToken(receivingOffers,stage,since,currentOrder.optString("id"));
        String result=pilotAction("accept",0,token);
        if ("ACCEPTED".equals(stage)) Toast.makeText(this,msg(R.string.driver_auto_accepted),Toast.LENGTH_SHORT).show();
        else {
            restorePilotMode();
            Toast.makeText(this,result,Toast.LENGTH_SHORT).show();
        }
    }

    String pilotAction(String action,long price,String token) {
        String blocked = pilotRestriction(action,price,token);
        if (blocked!=null) return blocked;
        JSONObject order = orders.order();
        String id = order.optString("id");
        if (action.equals("bid")) {
            if (!orders.acceptTrainingBid(id,price)) return msg(R.string.driver_price_change_unavailable);
            render();
            return "ACCEPTED".equals(stage) && id.equals(currentOrder.optString("id"))
                && currentOrder.optLong("fare")==price ? msg(R.string.driver_accepted_for, price) : msg(R.string.driver_check_price);
        }
        if (action.equals("online") || action.equals("offline")) {
            boolean next = action.equals("online");
            if (next && online)orders.setOfferAvailability(true);
            else orders.setOnline(next);
            render();
            if (online!=next) return msg(R.string.driver_check_shift);
            if (online) DriverOfferReceiver.askPermission(this);
            return online?msg(R.string.driver_online):msg(R.string.driver_shift_closed);
        }
        String next = DriverOrders.transition(orders.stage(),action);
        act(action,false);
        if (!next.equals(stage) || (!"IDLE".equals(next) && !id.equals(currentOrder.optString("id"))))
            return msg(R.string.driver_check_order);
        switch(action){
            case "accept": return msg(R.string.driver_accepted);
            case "decline": return msg(R.string.driver_declined);
            case "depart": return msg(R.string.driver_departed);
            case "arrive": return msg(R.string.driver_arrival_marked);
            case "wait": return msg(R.string.driver_waiting_started);
            case "start": return msg(R.string.driver_trip_started);
            case "finish": return msg(R.string.driver_trip_finished);
            case "cancel": return msg(R.string.driver_order_cancelled);
            default: return msg(R.string.driver_check_order);
        }
    }

    private void passengerChat(){
        final JSONObject item=orders.order();
        final String id=item.optString("id");
        LinearLayout body=page(msg(R.string.driver_passenger_chat),null);
        detail(body,msg(R.string.driver_simulator_passenger,item.optString("passenger",msg(R.string.driver_passenger))),16,true);
        JSONArray chats=item.optJSONArray("messages");
        if(chats==null)detail(body,msg(R.string.driver_passenger_chat_empty),16,false);
        else for(int i=0;i<chats.length();i++){
            JSONObject pair=chats.optJSONObject(i);
            detail(body,msg(R.string.driver_you_speaker,pair.optString("driver")),16,true);
            detail(body,msg(R.string.driver_passenger_speaker,language.simulatorReply(pair.optString("passenger"))),16,false);
        }
        for(int preset:new int[]{R.string.driver_chat_where,R.string.driver_chat_arrived})
            body.addView(ui.button(msg(preset),false,()->{if(orders.sendTrainingMessage(id,msg(preset))) passengerChat();}));
        EditText text=new EditText(this);
        text.setHint(msg(R.string.driver_message));
        ui.styleInput(text);
        text.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(400)});
        body.addView(text);
        ui.addSakhaKeys(body,text);
        body.addView(ui.button(msg(R.string.driver_send),true,()->{
            String value=text.getText().toString().trim();
            if(value.isEmpty()){text.setError(msg(R.string.driver_message_required));return;}
            if(orders.sendTrainingMessage(id,value)){
                getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(text.getWindowToken(),0);
                passengerChat();
            }
        }));
    }

    private void totals() {
        LinearLayout body=page(msg(R.string.driver_finance_title),this::profile);
        LinearLayout periods=ui.row();
        periods.setBackground(ui.shape(ui.surface,16,true));
        ui.pad(periods,4);
        financePeriod(periods,1,R.string.driver_profile_report_old_day);
        financePeriod(periods,7,R.string.driver_profile_report_week);
        financePeriod(periods,30,R.string.driver_profile_report_month);
        body.addView(periods);
        DriverFinance.Report report=financeReport();
        Long costs=report.expenses();
        LinearLayout headline=ui.card(ui.surface);
        headline.setPadding(0,0,0,0);
        headline.setClipToOutline(true);
        LinearLayout result=ui.column();
        ui.pad(result,14);
        result.setBackgroundColor(ui.soft);
        result.addView(ui.text(msg(R.string.driver_estimated_profit),14,ui.muted,true));
        TextView profit=figure(costs==null?"—":money(report.gross()-costs),34,ui.text);
        if(costs==null)profit.setContentDescription(msg(R.string.driver_no_data));
        ui.add(result,profit,6);
        if(costs==null)ui.add(result,ui.text(msg(R.string.driver_no_expenses),13,ui.muted,false),6);
        else if(report.rideDays()>0)ui.add(result,ui.text(msg(R.string.driver_expense_coverage,
            report.rideDaysWithExpenses(),report.rideDays()),13,ui.muted,false),6);
        LinearLayout pair=ui.row();
        pair.setBaselineAligned(false);
        financeCell(pair,R.string.driver_earnings,money(report.gross()));
        View divider=new View(this);
        divider.setBackgroundColor(ui.border);
        pair.addView(divider,new LinearLayout.LayoutParams(ui.dp(1),-1));
        financeCell(pair,R.string.driver_expenses,costs==null?"—":money(costs));
        headline.addView(result);
        headline.addView(pair);
        ui.add(body,headline,12);
        if(financeDays>1)financeChart(body,report);

        LinearLayout measures=ui.column();
        financialLine(measures,R.string.driver_mean_fare,report.averageFare(),false);
        Long perHour=report.perHour(),perKm=report.perKilometer();
        financialLine(measures,R.string.driver_hour_income,perHour,false);
        if(perHour!=null)ui.add(measures,ui.text(msg(R.string.driver_native_shift_hours),13,ui.muted,false),4);
        financialLine(measures,R.string.driver_distance_income,perKm,false);
        if(perKm!=null)ui.add(measures,ui.text(msg(R.string.driver_estimated_distance),13,ui.muted,false),4);
        ui.separator(measures,10);
        ui.add(measures,ui.text(msg(R.string.driver_shift_number,orders.shiftEarnings(),orders.shiftTrips()),14,ui.text,true),8);
        ui.add(measures,ui.text(msg(R.string.driver_lifetime_income,orders.earnings()),13,ui.muted,false),6);
        ui.add(measures,ui.actionRow(msg(R.string.driver_payments),null,"history",this::payments),8);
        financeDisclosure(body,R.string.driver_finance_breakdown,"chart",measures);

        LinearLayout expenseTypes=ui.column();
        for(DriverFinance.Cost category:DriverFinance.Cost.values())
            financialLine(expenseTypes,costLabel(category),report.cost(category),false);
        financeDisclosure(body,R.string.driver_expenses,"list",expenseTypes);
        ui.add(body,ui.actionRow(msg(R.string.driver_edit_expenses),null,"list",()->editExpenses(LocalDate.now())),12);
    }

    private void financePeriod(LinearLayout row,int days,int label) {
        boolean selected=financeDays==days;
        TextView option=ui.text(msg(label),14,selected?ui.text:ui.muted,selected);
        option.setGravity(Gravity.CENTER);
        option.setMinimumHeight(ui.dp(44));
        option.setSelected(selected);
        ui.tappable(option,selected?ui.raised:ui.surface,11,false,()->{
            if(financeDays==days)return;
            financeDays=days;
            totals();
        });
        row.addView(option,new LinearLayout.LayoutParams(0,-2,1));
    }

    private TextView figure(String value,int size,int ink) {
        TextView view=ui.text(value,size,ink,true);
        view.setFontFeatureSettings("tnum");
        return view;
    }

    private void financeCell(LinearLayout row,int label,String value) {
        LinearLayout cell=ui.column();
        ui.pad(cell,14);
        cell.addView(ui.text(msg(label),13,ui.muted,false));
        TextView amount=figure(value,20,ui.text);
        if("—".equals(value))amount.setContentDescription(msg(R.string.driver_no_data));
        ui.add(cell,amount,4);
        row.addView(cell,new LinearLayout.LayoutParams(0,-2,1));
    }

    private void financeDisclosure(LinearLayout parent,int label,String icon,LinearLayout content) {
        LinearLayout group=ui.column();
        group.setBackground(ui.shape(ui.surface,16,true));
        content.setVisibility(View.GONE);
        content.setPadding(ui.dp(12),0,ui.dp(12),ui.dp(12));
        View header=ui.actionRow(msg(label),null,icon,()->{
            boolean expand=content.getVisibility()!=View.VISIBLE;
            content.setVisibility(expand?View.VISIBLE:View.GONE);
            group.setSelected(expand);
            if(Build.VERSION.SDK_INT>=30)
                group.setStateDescription(msg(expand?R.string.driver_finance_hide:R.string.driver_finance_show));
        });
        group.addView(header);
        group.addView(content);
        ui.add(parent,group,8);
    }

    private DriverFinance.Report financeReport() {
        return orders.report(financeDays,ZoneId.systemDefault(),System.currentTimeMillis());
    }

    private static int costLabel(DriverFinance.Cost cost) {
        switch(cost) {
            case FUEL:return R.string.driver_expense_fuel;
            case COMMISSION:return R.string.driver_expense_commission;
            case DEPRECIATION:return R.string.driver_expense_depreciation;
            case REPAIR:return R.string.driver_expense_repair;
            default:return R.string.driver_expense_other;
        }
    }

    private String money(long cents) {
        java.text.NumberFormat formatter=java.text.NumberFormat.getNumberInstance(Locale.forLanguageTag("ru-RU"));
        formatter.setMaximumFractionDigits(2);
        return formatter.format(BigDecimal.valueOf(cents,2))+" ₽";
    }

    private void financialLine(LinearLayout body,int label,Long cents,boolean strong) {
        LinearLayout row=ui.row();
        row.setPadding(0,ui.dp(7),0,ui.dp(7));
        row.addView(ui.text(msg(label),15,strong?ui.text:ui.muted,strong),new LinearLayout.LayoutParams(0,-2,1));
        TextView amount=ui.text(cents==null?"—":money(cents),17,ui.text,strong);
        amount.setGravity(Gravity.END);
        amount.setPadding(ui.dp(8),0,0,0);
        if(cents==null)amount.setContentDescription(msg(R.string.driver_no_data));
        row.addView(amount);
        body.addView(row);
    }

    private void financeChart(LinearLayout body,DriverFinance.Report report) {
        LinearLayout chart=ui.card(ui.surface);
        chart.addView(ui.text(msg(R.string.driver_period_earnings),18,ui.text,true));
        long peak=1L;
        for(DriverFinance.Day day:report.days.values()) {
            Long costs=day.expenses();
            peak=Math.max(peak,Math.max(day.gross,costs==null?0:costs));
        }
        LinearLayout legend=ui.row();
        legend.addView(chartKey(R.string.driver_earnings,ui.accentInk),new LinearLayout.LayoutParams(0,-2,1));
        legend.addView(chartKey(R.string.driver_expenses,ui.muted),new LinearLayout.LayoutParams(0,-2,1));
        ui.add(chart,legend,8);
        for(DriverFinance.Day day:report.days.values()) {
            Long costs=day.expenses();
            if(financeDays>7 && day.trips==0 && costs==null)continue;
            LinearLayout row=ui.row();
            String dateLabel=day.date.format(DateTimeFormatter.ofPattern("dd.MM",language.locale));
            TextView date=ui.text(dateLabel,12,ui.muted,true);
            date.setPadding(0,0,ui.dp(8),0);
            row.addView(date);
            LinearLayout bars=ui.column();
            row.addView(bars,new LinearLayout.LayoutParams(0,-2,1));
            financeBar(bars,day.gross,peak,ui.accentInk,0);
            financeBar(bars,costs,peak,ui.muted,3);
            TextView amount=figure(money(day.gross),12,ui.text);
            amount.setPadding(ui.dp(8),0,0,0);
            row.addView(amount);
            row.setContentDescription(dateLabel+" · "+msg(R.string.driver_earnings)+" "+money(day.gross)
                +" · "+msg(R.string.driver_expenses)+" "+(costs==null?msg(R.string.driver_no_data):money(costs)));
            row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            date.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            amount.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            ui.add(chart,row,6);
        }
        ui.add(body,chart,12);
    }

    private View chartKey(int label,int color) {
        LinearLayout key=ui.row();
        View mark=new View(this);
        mark.setBackground(ui.shape(color,2,false));
        key.addView(mark,new LinearLayout.LayoutParams(ui.dp(8),ui.dp(8)));
        TextView text=ui.text(msg(label),12,ui.muted,false);
        text.setPadding(ui.dp(5),0,0,0);
        key.addView(text,new LinearLayout.LayoutParams(0,-2,1));
        return key;
    }

    private void financeBar(LinearLayout body,Long amount,long max,int color,int gap) {
        if(amount==null || (amount==0 && gap>0))return;
        ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        bar.setMax(1000);
        bar.setProgress((int)Math.round(1000.0*amount/max));
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(color));
        bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(ui.raised));
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(-1,ui.dp(5));
        size.topMargin=ui.dp(gap);
        body.addView(bar,size);
    }

    private void editExpenses(LocalDate day) {
        LinearLayout body=page(msg(R.string.driver_edit_expenses),this::totals);
        body.addView(ui.button(msg(R.string.driver_date)+" · "+day.format(DateTimeFormatter.ofPattern("dd.MM.yyyy")),
            false,()->{
                DatePickerDialog calendar=new DatePickerDialog(this,
                    (view,year,month,date)->editExpenses(LocalDate.of(year,month+1,date)),
                    day.getYear(),day.getMonthValue()-1,day.getDayOfMonth());
                calendar.getDatePicker().setMaxDate(System.currentTimeMillis());
                calendar.show();
            }));
        detail(body,msg(R.string.driver_expense_hint),14,false);
        EnumMap<DriverFinance.Cost,Long> saved=orders.expenses(day);
        EnumMap<DriverFinance.Cost,EditText> fields=new EnumMap<>(DriverFinance.Cost.class);
        for(DriverFinance.Cost cost:DriverFinance.Cost.values()){
            String label=msg(costLabel(cost));
            EditText input=new EditText(this);
            input.setId(View.generateViewId());
            input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
            input.setSingleLine(true);
            input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(14)});
            ui.styleInput(input);
            Long value=saved.get(cost);
            if(value!=null)input.setText(BigDecimal.valueOf(value,2).stripTrailingZeros().toPlainString().replace('.',','));
            TextView title=ui.text(label,15,ui.text,true);
            title.setLabelFor(input.getId());
            ui.add(body,title,8);
            ui.add(body,input,4);
            fields.put(cost,input);
        }
        ui.add(body,ui.button(msg(R.string.driver_save),true,()->{
            EnumMap<DriverFinance.Cost,Long> values=new EnumMap<>(DriverFinance.Cost.class);
            for(java.util.Map.Entry<DriverFinance.Cost,EditText> field:fields.entrySet()){
                try {
                    Long value=DriverFinance.expense(field.getValue().getText().toString());
                    if(value!=null)values.put(field.getKey(),value);
                } catch(IllegalArgumentException invalid) {
                    field.getValue().setError(msg(R.string.driver_expense_invalid));
                    field.getValue().requestFocus();
                    return;
                }
            }
            orders.saveExpenses(day,values);
            getSystemService(android.view.inputmethod.InputMethodManager.class)
                .hideSoftInputFromWindow(body.getWindowToken(),0);
            totals();
        }),16);
        detail(body,msg(R.string.driver_exp_report_only),14,false);
    }

    private void payments(){
        LinearLayout body=page(msg(R.string.driver_payments),this::totals);
        JSONArray rows=orders.history();
        int count=0;
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.optJSONObject(i);
            if(!"finish".equals(row.optString("result"))) continue;
            count++;
            detail(body,row.optLong("earned")+" ₽  ·  "+language.payment(row.optString("payment",msg(R.string.driver_payment_unknown))),19,true);
            detail(body,android.text.format.DateFormat.format("dd.MM.yyyy HH:mm",row.optLong("ended"))+" · "+row.optString("dropoff"),15,false);
        }
        if(count==0) detail(body,msg(R.string.driver_payments_empty),17,false);
    }

    private void ordersTab() {
        LinearLayout body=page(msg(R.string.driver_orders),null,ui,Tab.ORDERS,false);
        TextView title=ui.text(msg(R.string.driver_orders_nearby),20,ui.text,true);
        if(Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        body.addView(title);
        orderFeed=new DriverOrderFeed(this,ui,feedCategory,category->{
            if(category==feedCategory)return;
            feedCategory=category;
            orderFeed.highlight(category);
            refreshOrderFeed();
        });
        ui.add(body,orderFeed,8);
        refreshOrderFeed();
        ui.add(body,ui.actionRow(msg(R.string.driver_order_history),null,"history",this::history),12);
    }

    private void refreshOrderFeed() {
        if(orderFeed==null || stage==null)return;
        String id=currentOrder.optString("id");
        String identity=orderToken(receivingOffers,stage,since,id)+"/"+feedCategory;
        if(identity.equals(shownFeedState))return;
        shownFeedState=identity;
        if("OFFERED".equals(stage) && feedCategory.matches(currentOrder)){
            orderFeed.showOrder(currentOrder,knownLength(currentOrder,"pickupEstimateM"),since,
                ()->openFeedOrder(id),anchor->orderMenu(anchor,id));
            return;
        }
        LinearLayout card=ui.card(ui.surface);
        if("OFFERED".equals(stage) || feedCategory==DriverOrderFeed.Category.COURIER
                || feedCategory==DriverOrderFeed.Category.CORPORATE){
            card.addView(ui.text(msg(R.string.driver_filter_empty),15,ui.muted,false));
        }else if(!"IDLE".equals(stage)){
            card.addView(labelAndValue(msg(R.string.driver_trip),currentOrder.optLong("fare")+" ₽",ui.text));
            ui.add(card,ui.text(currentOrder.optString("pickup")+" → "+currentOrder.optString("dropoff"),15,ui.muted,false),8);
            ui.add(card,ui.button(msg(R.string.driver_active_trip),true,this::dismissSection),12);
        }else{
            card.addView(ui.text(msg(idleFeedMessage()),15,ui.muted,false));
            if(!simulated)ui.add(card,ui.button(msg(R.string.driver_start_training),true,()->startTraining(true)),12);
        }
        orderFeed.show(card);
    }

    private int idleFeedMessage(){
        if(receivingOffers)return R.string.driver_training_wait;
        if(online)return R.string.driver_status_paused;
        return simulated?R.string.driver_offline_shift:R.string.driver_training_intro;
    }

    private boolean hasOffer(String id){
        return "OFFERED".equals(orders.stage()) && id.equals(orders.order().optString("id"));
    }

    private void openFeedOrder(String id){
        if(hasOffer(id))openOffer(Tab.ORDERS);
        else render();
    }

    private void orderMenu(View anchor,String id){
        PopupMenu options=new PopupMenu(this,anchor);
        options.getMenu().add(0,1,0,msg(R.string.driver_request_details));
        options.getMenu().add(0,2,1,msg(R.string.driver_skip_order));
        options.setOnMenuItemClickListener(item->{
            if(item.getItemId()==1)openFeedOrder(id);
            else if(hasOffer(id))act("decline");
            else render();
            return true;
        });
        options.show();
    }

    private void history() {
        LinearLayout body=page(msg(R.string.driver_order_history),this::ordersTab,ui,Tab.ORDERS,false);
        JSONArray rows = orders.history();
        detail(body,simulated ? msg(R.string.driver_training_orders) : msg(R.string.driver_driver_orders),16,false);
        if (rows.length() == 0) {
            detail(body,msg(R.string.driver_history_empty),18,true);
            return;
        }
        EditText search = new EditText(this);
        search.setSingleLine();
        search.setHint(msg(R.string.driver_history_search));
        ui.styleInput(search);
        body.addView(search);
        ui.addSakhaKeys(body,search);
        LinearLayout results = ui.column();
        body.addView(results);
        renderHistory(results, rows, "");
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                renderHistory(results, rows, DriverLocale.searchKey(value.toString().trim()));
            }
            @Override public void afterTextChanged(android.text.Editable value) {}
        });
    }

    private void renderHistory(LinearLayout body, JSONArray rows, String query) {
        body.removeAllViews();
        int matches = 0;
        for (int i=0;i<rows.length();i++) {
            JSONObject row = rows.optJSONObject(i);
            String pickup = row.optString("pickup"), destination = row.optString("dropoff");
            if (!query.isEmpty() && !DriverLocale.searchKey(pickup+" "+destination).contains(query)) continue;
            matches++;
            String result = row.optString("result");
            String status = "finish".equals(result) ? row.optLong("earned")+" ₽" :
                "cancel".equals(result) ? msg(R.string.driver_cancelled_label) : msg(R.string.driver_declined_label);
            LinearLayout card=ui.card(theme().equals("dark")?0xff4e5b63:ui.surface);
            card.addView(ui.text(android.text.format.DateFormat.format("dd.MM HH:mm",row.optLong("ended"))+" · "+status,
                16,ui.text,true));
            ui.add(card,ui.text(pickup+" → "+destination,15,ui.text,false),8);
            if(row.has("payment"))ui.add(card,ui.text(msg(R.string.driver_payment_value,
                language.payment(row.optString("payment"))),13,ui.muted,false),6);
            if(row.optInt("rating")>0)ui.add(card,ui.text(msg(R.string.driver_rating_value,row.optInt("rating")),
                13,ui.muted,false),4);
            ui.add(body,card,8);
        }
        if (matches == 0) detail(body,msg(R.string.driver_history_not_found),16,false);
    }

    private void settings() { settings(settingsParent); }

    private void settings(Runnable parent) {
        settingsParent=parent;
        LinearLayout body=page(msg(R.string.driver_settings),parent);
        ui.add(body,ui.actionRow(msg(R.string.driver_language),
            msg(language.isSakha()?R.string.driver_sakha:R.string.driver_russian),"list",
            ()->language.choose(this,()->{open();settings();})),0);
        ui.add(body,ui.actionRow(msg(R.string.driver_theme),msg(themeLabel(theme())),"settings",this::themeSettings),8);
        LinearLayout preferences=ui.card(ui.surface);
        pref(preferences,msg(R.string.driver_simulator_enable),simulated,()->{
            if (orders.online()) { settings(); Toast.makeText(this,msg(R.string.driver_finish_shift_first),Toast.LENGTH_LONG).show(); return; }
            gps.removeUpdates(this);
            prefs.edit().putBoolean("simulator",!simulated).apply(); dismissSection(); open(); settings();
        });
        ui.separator(preferences,0);
        pref(preferences,msg(R.string.driver_driving_mode),prefs.getBoolean("driving_mode",true),()->{
            prefs.edit().putBoolean("driving_mode",!prefs.getBoolean("driving_mode",true)).apply();
            render();
        });
        ui.add(preferences,ui.text(msg(R.string.driver_driving_detail),13,ui.muted,false),0);
        ui.separator(preferences,12);
        pref(preferences,msg(R.string.driver_order_sound),prefs.getBoolean("sound",true),()->prefs.edit()
            .putBoolean("sound",!prefs.getBoolean("sound",true)).apply());
        ui.add(body,preferences,12);
        if (getApplication() instanceof DriveApi.DeviceProvider) {
            ui.add(body,ui.actionRow("Полуфинал Drivee",null,"play",
                    ()->startActivity(new Intent(this,CompetitionActivity.class))),8);
        }
        pilotModeControl=ui.button(pilotModeLabel(),false,this::pilotModeSettings);
        ui.add(body,pilotModeControl,12);
        ui.add(body,ui.actionRow(msg(R.string.driver_voice_settings),null,"wave",this::pilotVoiceSettings),8);
        ui.add(body,ui.actionRow(msg(R.string.driver_ai_status),null,"chat",this::connectionSettings),8);
        ui.add(body,ui.actionRow(msg(R.string.driver_download_ai_logs),null,"history",this::downloadDiagnostics),8);
        ui.add(body,ui.actionRow(msg(R.string.driver_my_location),null,"pin",()->{dismissSection();locate();}),8);
        ui.add(body,ui.actionRow(msg(R.string.driver_map_key),null,"map",this::mapKey),8);
        ui.add(body,ui.actionRow(msg(R.string.driver_order_notifications),null,"bell",()->startActivity(
            new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,getPackageName()))),8);
        ui.add(body,ui.actionRow(msg(R.string.driver_help),null,"chat",this::help),8);
    }

    private static int themeLabel(String theme) {
        switch (theme) {
            case "light":return R.string.driver_theme_light;
            case "night":return R.string.driver_theme_night;
            default:return R.string.driver_theme_dark;
        }
    }

    private void themeSettings() {
        String[] values = {"light", "dark", "night"};
        String[] labels = {msg(themeLabel(values[0])), msg(themeLabel(values[1])), msg(themeLabel(values[2]))};
        int selected = java.util.Arrays.asList(values).indexOf(theme());
        dialog().setTitle(msg(R.string.driver_theme)).setSingleChoiceItems(labels, selected, (dialog, index)->{
            dialog.dismiss();
            prefs.edit().putString("theme",values[index]).apply();
            open();
            settings();
        }).setNegativeButton(msg(R.string.driver_close),null).show();
    }

    private String pilotModeLabel() { return msg(R.string.driver_mode_value,msg(pilotMode.label)); }
    String pilotModeName() { return msg(pilotMode.label); }

    private void restorePilotMode() {
        pilotMode=prefs.getBoolean("coo_advice_only",false) ? PilotMode.ADVICE : PilotMode.CONFIRM;
        autoMinFare=autoMaxPickup=0;
        updatePilotModeControls();
    }

    private void updatePilotModeControls() {
        if (pilotModeControl!=null) pilotModeControl.setText(pilotModeLabel());
        if (autoStop!=null) autoStop.setVisibility(pilotMode==PilotMode.AUTO ? View.VISIBLE : View.GONE);
    }

    private void pilotModeSettings() {
        String[] labels={msg(PilotMode.ADVICE.label),msg(PilotMode.CONFIRM.label),msg(PilotMode.AUTO.label)};
        dialog().setTitle(msg(R.string.driver_pilot_mode))
            .setSingleChoiceItems(labels,pilotMode.ordinal(),(dialog,index)->{
                dialog.dismiss();
                PilotMode selected=PilotMode.values()[index];
                if (selected==PilotMode.AUTO) {
                    if (simulated) autoPilotSettings();
                    else info(msg(R.string.driver_auto_training_only));
                } else {
                    prefs.edit().putBoolean("coo_advice_only",selected==PilotMode.ADVICE).apply();
                    restorePilotMode();
                }
            }).setNegativeButton(msg(R.string.driver_close),null).show();
    }

    private void autoPilotSettings() {
        LinearLayout form=ui.column();
        ui.pad(form,18);
        detail(form,msg(R.string.driver_auto_explanation),16,false);
        EditText fare=thresholdField(form,msg(R.string.driver_minimum_price),autoMinFare);
        EditText pickup=thresholdField(form,msg(R.string.driver_maximum_pickup),autoMaxPickup);
        AlertDialog dialog=dialog().setTitle(msg(PilotMode.AUTO.label)).setView(form)
            .setNegativeButton(msg(R.string.driver_cancel),null).setPositiveButton(msg(R.string.driver_enable),null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            int minimum=thresholdValue(fare);
            int maximum=thresholdValue(pickup);
            if (minimum<1 || minimum>100000) { fare.setError(msg(R.string.driver_price_error)); return; }
            if (maximum<0 || maximum>500000) { pickup.setError(msg(R.string.driver_maximum_pickup_error)); return; }
            if (!foreground || !simulated) { dialog.dismiss(); return; }
            autoMinFare=minimum;
            autoMaxPickup=maximum;
            pilotMode=PilotMode.AUTO;
            updatePilotModeControls();
            dialog.dismiss();
        });
    }

    private EditText thresholdField(LinearLayout form,String hint,int value) {
        EditText input=new EditText(this);
        input.setSingleLine();
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(6)});
        input.setHint(hint);
        if (value>0) input.setText(String.valueOf(value));
        ui.styleInput(input);
        ui.add(form,input,8);
        return input;
    }

    private static int thresholdValue(EditText input) {
        String text=input.getText().toString().trim();
        return text.isEmpty() ? 0 : text.matches("[1-9][0-9]{0,5}") ? Integer.parseInt(text) : -1;
    }

    private void pilotVoiceSettings() {
        pilotVoiceSettings(this::settings,null);
    }

    private void pilotVoiceSettings(Runnable parent) {
        pilotVoiceSettings(parent,Tab.PILOT);
    }

    private void pilotVoiceSettings(Runnable parent,Tab tab) {
        LinearLayout body=page(msg(R.string.driver_voice_settings),parent,ui,tab,false);
        if (language.isSakha()) {
            detail(body,msg(R.string.driver_voice_sah_text_only),16,false);
            return;
        }
        detail(body,msg(R.string.driver_voice_russian),14,false);
        pref(body,msg(R.string.driver_voice_wake),prefs.getBoolean(CooPilot.WAKE_PREF,true),()->prefs.edit()
            .putBoolean(CooPilot.WAKE_PREF,!prefs.getBoolean(CooPilot.WAKE_PREF,true)).apply());
        String[] wake = DriverVoice.WAKE_NAMES;
        String current = DriverVoice.safeWakeName(prefs.getString(CooPilot.WAKE_NAME_PREF,DriverVoice.DEFAULT_WAKE));
        body.addView(ui.button(msg(R.string.driver_voice_call,current),false,()->dialog()
            .setTitle(msg(R.string.driver_voice_call_title))
            .setSingleChoiceItems(wake,java.util.Arrays.asList(wake).indexOf(current),(dialog,index)->{
                prefs.edit().putString(CooPilot.WAKE_NAME_PREF,wake[index]).apply();
                dialog.dismiss();
                pilotVoiceSettings(parent,tab);
            }).setNegativeButton(msg(R.string.driver_close),null).show()));
        pref(body,msg(R.string.driver_speak_replies),prefs.getBoolean(CooPilot.SPEECH_PREF,true),()->prefs.edit()
            .putBoolean(CooPilot.SPEECH_PREF,!prefs.getBoolean(CooPilot.SPEECH_PREF,true)).apply());
        float speed = DriverVoice.safeSpeed(prefs.getFloat(CooPilot.SPEECH_SPEED_PREF,1f));
        float[] speeds = {.8f,1f,1.25f};
        String[] speedLabels = {"0,8 ×","1 ×","1,25 ×"};
        int speedIndex = speed==speeds[0]?0:speed==speeds[2]?2:1;
        body.addView(ui.button(msg(R.string.driver_voice_speed,speedLabels[speedIndex]),false,()->dialog()
            .setTitle(msg(R.string.driver_voice_speed_title))
            .setSingleChoiceItems(speedLabels,speedIndex,(dialog,index)->{
                prefs.edit().putFloat(CooPilot.SPEECH_SPEED_PREF,speeds[index]).apply();
                dialog.dismiss();
                pilotVoiceSettings(parent,tab);
            }).setNegativeButton(msg(R.string.driver_close),null).show()));
        if (api.isLocal()) {
            int speaker = prefs.getInt(CooPilot.SPEAKER_PREF,0)==1 ? 1 : 0;
            String[] options = {msg(R.string.driver_voice_female),msg(R.string.driver_voice_male)};
            String[] sources = {"Fish Audio",msg(R.string.driver_voice_on_device)};
            int selectedSource = prefs.getBoolean(CooPilot.ON_DEVICE_VOICE_PREF,true) ? 1 : 0;
            body.addView(ui.button(msg(R.string.driver_voice_source,sources[selectedSource]),false,()->dialog()
                .setTitle(msg(R.string.driver_voice_source_title))
                .setSingleChoiceItems(sources,selectedSource,(dialog,index)->{
                    prefs.edit().putBoolean(CooPilot.ON_DEVICE_VOICE_PREF,index==1).apply();
                    dialog.dismiss();
                    pilotVoiceSettings(parent,tab);
                }).setNegativeButton(msg(R.string.driver_close),null).show()));
            body.addView(ui.button(msg(R.string.driver_voice_speaker,options[speaker]),false,()->
                dialog().setTitle(msg(R.string.driver_voice_speaker_title))
                    .setSingleChoiceItems(options,speaker,(dialog,selected)->{
                        prefs.edit().putInt(CooPilot.SPEAKER_PREF,selected).apply();
                        dialog.dismiss();
                        pilotVoiceSettings(parent,tab);
                    }).setNegativeButton(msg(R.string.driver_close),null).show()));
            detail(body,msg(R.string.driver_fish_fallback),14,false);
            body.addView(ui.button(msg(R.string.driver_voice_preview),false,()->previewVoice(speaker,speed)));
        }
    }

    private void previewVoice(int speaker,float speed) {
        if (voicePreview == null) voicePreview = new DriverVoice(this,api,new DriverVoice.Listener(){
            @Override public void onVoiceState(DriverVoice.State state) {}
            @Override public void onTranscript(String text,String endedAt) {}
            @Override public void onVoiceError(String message) {
                if (foreground) Toast.makeText(DriverShiftActivity.this,message,Toast.LENGTH_SHORT).show();
            }
        });
        voicePreview.setSpeaker(speaker);
        voicePreview.setSpeed(speed);
        voicePreview.previewVoice();
    }

    private void connectionSettings() {
        LinearLayout body = page(msg(R.string.driver_ai_status),this::settings);
        CooConnectionPanel panel=new CooConnectionPanel(this,ui,CooConnection.savedOrigin(this),
            assistantServer().activeOrigin(),this::checkConnection,this::saveConnection,this::enterConnectionCode,
            this::downloadDiagnostics);
        body.addView(panel);
        checkConnection(panel);
    }

    private void enterConnectionCode(CooConnectionPanel panel) {
        EditText code=new EditText(this);
        code.setSingleLine(true);
        code.setTextDirection(View.TEXT_DIRECTION_LTR);
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        code.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(128)});
        code.setHint(R.string.driver_ai_access_code);
        code.setContentDescription(msg(R.string.driver_ai_access_code));
        ui.styleInput(code);
        LinearLayout form=ui.column();
        ui.pad(form,16);
        form.addView(code);
        AlertDialog prompt=dialog().setTitle(msg(R.string.driver_ai_access_code)).setView(form)
            .setNegativeButton(msg(R.string.driver_cancel),null).setPositiveButton(msg(R.string.driver_confirm),null)
            .create();
        prompt.show();
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String value=code.getText().toString().trim();
            if(value.isEmpty()){
                code.setError(msg(R.string.driver_ai_access_code));
                return;
            }
            code.setText("");
            prompt.dismiss();
            checkConnection(panel,value);
        });
    }

    private void saveConnection(CooConnectionPanel panel,String origin) {
        if(!CooConnection.saveOrigin(this,origin))return;
        assistantConnection=null;
        resetMapProviders();
        InputMethodManager keyboard=getSystemService(InputMethodManager.class);
        if(keyboard!=null)keyboard.hideSoftInputFromWindow(panel.getWindowToken(),0);
        panel.serverSaved(origin,assistantServer().activeOrigin());
        checkConnection(panel);
    }

    private void resetMapProviders() {
        mapBackend=null;
        serverTiles=serverMapChecked=false;
        if (!api.hasMapKey()) map.setProviders(null,null);
        refreshMapProviders();
    }

    private void refreshMapProviders() {
        if (!connected || api.hasMapKey() || serverMapChecked) return;
        if (mapBackend==null) mapBackend=new CooConnection(this);
        CooConnection backend=mapBackend;
        serverMapChecked=true;
        new Thread(()->{
            JSONObject providers;
            try { providers=backend.mapProviders(); }
            catch(java.io.IOException | JSONException unavailable) { return; }
            boolean tiles="2gis".equals(providers.optString("map_provider"));
            runOnUiThread(()->{
                if(isDestroyed() || mapBackend!=backend || api.hasMapKey())return;
                serverTiles=tiles;
                map.setProviders(tiles?backend:null,null);
            });
        },"DriveMapProviders").start();
    }

    private void cancelConnectionCheck(){
        if(connectionCheckDeadline!=null)clock.removeCallbacks(connectionCheckDeadline);
        connectionCheckDeadline=null;
        if(connectionCheck!=null)connectionCheck.cancel();
        connectionCheck=null;
    }

    private void checkConnection(CooConnectionPanel panel) {
        checkConnection(panel,null);
    }

    private void checkConnection(CooConnectionPanel panel,String code) {
        cancelConnectionCheck();
        if(getSystemService(ConnectivityManager.class).getActiveNetwork()==null) {
            panel.show(CooConnectionPanel.State.FAILED,msg(R.string.driver_no_connection),msg(R.string.driver_ai_local_hint));
            return;
        }
        panel.show(CooConnectionPanel.State.CHECKING,msg(R.string.driver_ai_status_checking),"");
        CooConnection server=assistantServer();
        CooConnection.Call call=server.call();
        connectionCheck=call;
        long start=android.os.SystemClock.elapsedRealtime();
        connectionCheckDeadline=()->{
            if(connectionCheck!=call)return;
            cancelConnectionCheck();
            CooDiagnostics.add(this,"connection","deadline","",android.os.SystemClock.elapsedRealtime()-start);
            panel.show(CooConnectionPanel.State.FAILED,msg(R.string.driver_ai_status_slow),msg(R.string.driver_ai_server_hint_check));
        };
        clock.postDelayed(connectionCheckDeadline,9000);
        new Thread(()->{
            try {
                if(code!=null)call.unlock(code);
                JSONObject health=call.providerStatus();
                runOnUiThread(()->{
                    if(!finishConnectionCheck(panel,call))return;
                    String model=health.optString("model","");
                    if(!model.matches("[A-Za-z0-9][A-Za-z0-9_.:/+-]{0,100}"))model="";
                    CooDiagnostics.add(this,"connection",health.optString("status","unknown"),model,
                        android.os.SystemClock.elapsedRealtime()-start);
                    if("ready".equals(health.optString("status"))){
                        panel.show(CooConnectionPanel.State.READY,msg(R.string.driver_ai_ready_title),"");
                    }else{
                        panel.show(CooConnectionPanel.State.FAILED,connectionText(health),msg(R.string.driver_ai_local_hint));
                    }
                });
            } catch(java.io.IOException | JSONException failure) {
                runOnUiThread(()->{
                    if(!finishConnectionCheck(panel,call))return;
                    CooDiagnostics.add(this,"connection",CooDiagnostics.errorCode(failure),"",
                        android.os.SystemClock.elapsedRealtime()-start);
                    if(failure instanceof javax.net.ssl.SSLException || failure instanceof JSONException){
                        panel.show(CooConnectionPanel.State.FAILED,msg(R.string.driver_ai_status_invalid_server),
                            msg(R.string.driver_ai_server_hint_check));
                    }else if(failure instanceof CooConnection.ServiceError){
                        CooConnection.ServiceError service=(CooConnection.ServiceError)failure;
                        if(service.status==401 && server.activeOrigin().startsWith("https://") &&
                                (service.code.isEmpty() || "access_code".equals(service.code))){
                            int title=code==null?R.string.driver_ai_status_restricted:R.string.driver_ai_code_wrong;
                            panel.show(CooConnectionPanel.State.FAILED,msg(title),"");
                            panel.offerCode();
                        }else if(service.status==401 || service.status==403){
                            panel.show(CooConnectionPanel.State.FAILED,msg(R.string.driver_ai_status_restricted),
                                msg(R.string.driver_ai_local_hint));
                        }else if(service.status==429){
                            panel.show(CooConnectionPanel.State.FAILED,msg(R.string.driver_ai_overloaded),"");
                        }else{
                            panel.show(CooConnectionPanel.State.FAILED,msg(R.string.driver_ai_status_no_server),
                                msg(R.string.driver_ai_server_hint_check));
                        }
                    }else{
                        panel.show(CooConnectionPanel.State.FAILED,msg(R.string.driver_ai_status_no_server),
                            msg(R.string.driver_ai_server_hint_check));
                    }
                });
            }
        },"DriveCopilotConnectionCheck").start();
    }

    private boolean finishConnectionCheck(CooConnectionPanel panel,CooConnection.Call call){
        if(connectionCheck!=call || !panel.isAttachedToWindow())return false;
        clock.removeCallbacks(connectionCheckDeadline);
        connectionCheckDeadline=null;
        connectionCheck=null;
        return true;
    }

    private void downloadDiagnostics(){
        Intent destination=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/csv").putExtra(Intent.EXTRA_TITLE,"copilot-diagnostics.csv");
        try{startActivityForResult(destination,EXPORT_COPILOT_DIAGNOSTICS);}
        catch(ActivityNotFoundException unavailable){Toast.makeText(this,msg(R.string.driver_ai_logs_failed),Toast.LENGTH_LONG).show();}
    }

    @Override protected void onActivityResult(int requestCode,int resultCode,Intent data){
        super.onActivityResult(requestCode,resultCode,data);
        if(requestCode!=EXPORT_COPILOT_DIAGNOSTICS || resultCode!=RESULT_OK || data==null || data.getData()==null)return;
        android.net.Uri target=data.getData();
        new Thread(()->{
            boolean saved=false;
            try(java.io.OutputStream out=getContentResolver().openOutputStream(target,"wt")){
                if(out==null)throw new java.io.IOException("No output stream");
                out.write(CooDiagnostics.csv(this).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                saved=true;
            }catch(java.io.IOException | SecurityException ignored){saved=false;}
            int message=saved?R.string.driver_ai_logs_saved:R.string.driver_ai_logs_failed;
            runOnUiThread(()->Toast.makeText(this,msg(message),Toast.LENGTH_SHORT).show());
        },"DriveCopilotLogExport").start();
    }

    private String connectionText(JSONObject health) {
        switch(health.optString("status")){
            case "unconfigured": return msg(R.string.driver_ai_status_unconfigured);
        }
        switch(health.optString("code")){
            case "auth": case "authentication": case "authorization": case "auth_error": case "unauthorized":
                return msg(R.string.driver_ai_status_auth_error);
            case "model_unavailable": case "model_missing":
                return msg(R.string.driver_ai_status_model_error);
            case "rate_limit":case "rate_limited":return msg(R.string.driver_ai_overloaded);
            default: return msg(R.string.driver_ai_status_unavailable);
        }
    }

    private void help() {
        LinearLayout body = page(msg(R.string.driver_help),this::settings);
        detail(body,msg(R.string.driver_help_start),19,true);
        detail(body,msg(R.string.driver_help_start_detail),16,false);
        detail(body,msg(R.string.driver_help_map),19,true);
        detail(body,msg(R.string.driver_help_map_detail),16,false);
    }

    private void profile() {
        LinearLayout body=page(msg(R.string.driver_profile),()->selectTab(navigationTab));
        LinearLayout header=ui.card(ui.surface);
        LinearLayout identity=ui.row();
        LinearLayout avatar=ui.row();
        avatar.setGravity(Gravity.CENTER);
        avatar.setBackground(ui.shape(ui.soft,24,false));
        avatar.addView(ui.icon("person",ui.accentInk),new LinearLayout.LayoutParams(ui.dp(24),ui.dp(24)));
        identity.addView(avatar,new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));
        LinearLayout who=ui.column();
        who.setPadding(ui.dp(12),0,0,0);
        who.addView(ui.text(DriverAccount.name(this),21,ui.text,true));
        String vehicle=prefs.getString("vehicle","");
        if(!vehicle.isEmpty())ui.add(who,ui.text(vehicle,14,ui.muted,false),3);
        identity.addView(who,new LinearLayout.LayoutParams(0,-2,1));
        header.addView(identity);
        ui.add(header,ui.text(msg(R.string.driver_shift_number,orders.shiftEarnings(),orders.shiftTrips()),15,ui.muted,false),12);
        body.addView(header);
        ui.add(body,ui.actionRow(msg(R.string.driver_finance_title),null,"chart",this::totals),12);
        ui.add(body,ui.actionRow(msg(R.string.driver_profile_vehicle),null,"car",this::editProfile),8);
        ui.add(body,ui.actionRow(msg(R.string.driver_settings),null,"settings",()->settings(this::profile)),8);
    }

    private void editProfile() {
        LinearLayout body=page(msg(R.string.driver_profile_vehicle),this::profile);
        ui.add(body,ui.text(DriverAccount.name(this),24,ui.text,true),0);
        detail(body,msg(R.string.driver_vehicle),16,false);
        EditText car = new EditText(this);
        car.setSingleLine();
        ui.styleInput(car);
        car.setHint(msg(R.string.driver_vehicle_hint)); car.setText(prefs.getString("vehicle",""));
        body.addView(car);
        ui.addSakhaKeys(body,car);
        ui.add(body,ui.button(msg(R.string.driver_save),true,()->{
            prefs.edit().putString("vehicle",car.getText().toString().trim()).apply();
            profile();
        }),8);
        body.addView(ui.button(msg(R.string.driver_driver_documents),false,this::documents));
        body.addView(ui.button(msg(R.string.driver_logout),false,()->{ DriverAccount.logout(this); recreate(); }));
    }

    private void documents(){
        LinearLayout body=page(msg(R.string.driver_driver_documents),this::editProfile);
        detail(body,msg(R.string.driver_checklist),20,true);
        detail(body,msg(R.string.driver_checklist_hint),16,false);
        int[] labels={R.string.driver_driver_license,R.string.driver_car_registration,R.string.driver_insurance};
        String[] oldKeys={"Водительское удостоверение","Свидетельство о регистрации автомобиля","Полис ОСАГО"};
        for(int i=0;i<labels.length;i++){
            String key="checklist."+oldKeys[i];
            pref(body,msg(labels[i]),prefs.getBoolean(key,false),()->prefs.edit().putBoolean(key,!prefs.getBoolean(key,false)).apply());
        }
    }

    private void mapKey() {
        LinearLayout body = page(msg(R.string.driver_map_key),this::settings);
        TextView state=ui.text(msg(mapSetupLabel()),16,ui.text,false);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(state);
        if(api.hasMapKey() || serverTiles){
            TextView verify=ui.button(msg(R.string.driver_map_verify),false,()->{});
            verify.setOnClickListener(v->verifyMap(state,verify));
            ui.add(body,verify,12);
        }
        EditText input = new EditText(this);
        input.setSingleLine(); input.setSaveEnabled(false);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint(msg(R.string.driver_map_key_hint));
        ui.styleInput(input);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(128)});
        ui.add(body,input,12);
        ui.add(body,ui.button(msg(R.string.driver_save),true,()->{
            String key = input.getText().toString().trim();
            if (!key.matches("[A-Za-z0-9_-]{1,128}")) { input.setError(msg(R.string.driver_verify_key)); return; }
            api.setMapKey(key); open(); mapKey();
        }),8);
        if (api.hasMapKey()) ui.add(body,ui.button(msg(R.string.driver_delete_key),false,()->{
            api.setMapKey(""); open(); resetMapProviders(); mapKey();
        }),8);
    }

    private int mapSetupLabel() {
        if (api.hasMapKey()) return R.string.driver_map_key_configured;
        if (serverTiles) return R.string.driver_map_proxy_tiles;
        return R.string.driver_map_key_missing;
    }

    private void verifyMap(TextView state,TextView button) {
        if(!connected) {
            state.setText(msg(R.string.driver_no_connection));
            return;
        }
        String key=api.routingKey();
        CooConnection backend=mapBackend;
        boolean checkTiles=serverTiles;
        button.setEnabled(false);
        state.setText(msg(R.string.driver_map_checking));
        new Thread(()->{
            boolean tiles=false;
            if(!key.isEmpty() || checkTiles && backend!=null){
                try {
                    // This is a fixed Yakutsk tile. The check never uses the driver's location.
                    String tile="16/56384/18269";
                    byte[] image=key.isEmpty()?backend.mapTile(tile):NativeMapNetwork.twoGisTile(tile,key);
                    android.graphics.BitmapFactory.Options info=new android.graphics.BitmapFactory.Options();
                    info.inJustDecodeBounds=true;
                    android.graphics.BitmapFactory.decodeByteArray(image,0,image.length,info);
                    tiles=info.outWidth==512 && info.outHeight==512;
                } catch(java.io.IOException unavailable) {}
            }
            int result=tiles?R.string.driver_map_tile_verified:R.string.driver_map_unreachable;
            runOnUiThread(()->{
                if(state.isAttachedToWindow()){
                    state.setText(msg(result));
                    button.setEnabled(true);
                }
            });
        },"DriveMapCheck").start();
    }
    private void locate() {
        if (simulated) { map.setLocation(lat,lon); return; }
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)!=PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},9); return;
        }
        boolean found=false;
        for(String provider: gps.getProviders(true)) {
            if (!provider.equals("gps") && !provider.equals("network")) continue;
            try { gps.requestLocationUpdates(provider,3000,10,this); found=true; } catch(SecurityException ignored) {}
        }
        if (!found) info(msg(R.string.driver_location_enable));
    }
    @Override public void onRequestPermissionsResult(int code,String[] names,int[] results) {
        super.onRequestPermissionsResult(code,names,results);
        if(code==61 && pilot!=null){pilot.permission(results.length>0 && results[0]==PackageManager.PERMISSION_GRANTED);return;}
        if(code==9 && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)==PackageManager.PERMISSION_GRANTED) locate();
        else if(code==9) info(msg(R.string.driver_location_permission));
    }
    public void onLocationChanged(Location location) {
        if (simulated || !ready) return;
        lat = location.getLatitude();
        lon = location.getLongitude();
        map.setLocation(lat,lon);
    }
    public void onStatusChanged(String p,int s,Bundle b) {}
    public void onProviderEnabled(String p) {}
    public void onProviderDisabled(String p) {}
    @Override protected void onPause() {
        foreground=false;
        if(pilotMode==PilotMode.AUTO)restorePilotMode();
        if(pilot!=null)pilot.pause();
        if(voicePreview!=null)voicePreview.stopSpeaking();
        clock.removeCallbacks(pulse);
        if (ready && simulated) DriverOfferReceiver.schedule(this,orders);
        gps.removeUpdates(this);
        super.onPause();
    }
    @Override protected void onResume() {
        super.onResume();
        foreground=true;
        if(ready) {
            DriverOfferReceiver.foreground(this);
            if (!orders.stage().equals(stage)) render();
            clock.removeCallbacks(pulse);
            clock.post(pulse);
        }
        if(pilot!=null)pilot.resume();
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration config){
        super.onConfigurationChanged(config);
    }
    @Override public void onBackPressed(){
        if(closeSection()) return;
        if(offerDetails){closeOffer();return;}
        if(panel!=null && panel.level()==ShiftPanel.EXPANDED){panel.settle(ShiftPanel.MEDIUM,true);return;}
        super.onBackPressed();
    }
    @Override protected void onSaveInstanceState(Bundle out){super.onSaveInstanceState(out); if(panel!=null)out.putInt("panelLevel",panel.level());}
    @Override protected void onDestroy() { dismissSection(); clock.removeCallbacks(pulse); if(map!=null)map.close(); if(orders!=null)orders.close(); super.onDestroy(); }
}
