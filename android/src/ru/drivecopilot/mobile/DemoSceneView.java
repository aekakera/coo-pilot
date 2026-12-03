package ru.drivecopilot.mobile;

import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.text.NumberFormat;
import java.util.Locale;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

final class DemoSceneView {
    private static final Locale RU = Locale.forLanguageTag("ru-RU");

    static String time(int remaining) {
        return String.format(Locale.ROOT, "%d:%02d", remaining / 60, remaining % 60);
    }

    private static String money(int amount) {
        return NumberFormat.getIntegerInstance(RU).format(amount) + " ₽";
    }

    private static String distance(int meters) {
        return meters < 1000 ? meters + " м" : NumberFormat.getNumberInstance(RU).format(meters / 1000.0) + " км";
    }

    static String offersKey(JSONObject scene) {
        StringBuilder key = new StringBuilder();
        JSONArray offers = scene.optJSONArray("offers");
        if (offers != null) for (int i = 0; i < offers.length(); i++) {
            JSONObject item = offers.optJSONObject(i);
            if (item != null) key.append(item.optString("order_id")).append(':').append(item.optInt("price")).append(',');
        }
        return key.toString();
    }

    static void offers(DriverUi ui, LinearLayout body, JSONObject scene, Consumer<String> accept) {
        JSONArray offers = scene.optJSONArray("offers");
        if (offers == null || offers.length() == 0) {
            ui.add(body, ui.text(ui.msg(scene.optBoolean("running")?R.string.driver_training_wait:R.string.driver_training_finished),
                18, ui.muted, false), 15);
            return;
        }
        boolean available = scene.optJSONObject("trip") == null;
        for (int i = 0; i < offers.length(); i++) {
            JSONObject order = offers.optJSONObject(i);
            if (order == null) continue;
            LinearLayout card = panel(ui, false);
            ui.add(card, ui.text(money(order.optInt("price")), 27, ui.text, true), 0);
            ui.add(card, ui.text(order.optString("pickup") + " → " + order.optString("destination"), 16, ui.text, false), 5);
            String estimate = distance(order.optInt("pickup_m")) + " до подачи · " + money(order.optInt("profit_hour")) + "/ч, оценка";
            ui.add(card, ui.text(estimate, 13, ui.muted, false), 5);
            TextView button = ui.button("Принять", true, () -> accept.accept(order.optString("order_id")));
            button.setEnabled(available);
            button.setAlpha(available ? 1f : .45f);
            ui.add(card, button, 10);
            ui.add(body, card, 11);
        }
    }

    private static LinearLayout panel(DriverUi ui, boolean highlight) {
        LinearLayout card = ui.column();
        ui.pad(card, 14);
        card.setBackground(ui.shape(highlight ? ui.soft : ui.surface, 18, !highlight));
        return card;
    }

    static final class Ride {
        private final TextView amount;
        private final ProgressBar progress;
        private final NativeDriverMap route;
        private final int total;
        private final FrameLayout mapFrame;
        private final TextView resize, subtitle;
        private final LinearLayout destination;
        private final int normalHeight, expandedHeight;
        private boolean expanded;

        Ride(DriverUi ui, LinearLayout body, NativeDriverMap route, JSONObject trip, boolean active,
             Runnable microphone, Runnable chat, Runnable back) {
            this.route = route;
            total = Math.max(1, (int) Math.round(trip.optDouble("ends_at_s") - trip.optDouble("started_at_s")));
            JSONObject order = trip.optJSONObject("order");
            if (order == null) throw new IllegalArgumentException("Ride order required");
            int height = body.getResources().getConfiguration().screenHeightDp;
            normalHeight = ui.dp(Math.max(205, Math.min(380, height - 290)));
            expandedHeight = ui.dp(Math.max(280, height - 195));
            mapFrame = new FrameLayout(body.getContext());
            mapFrame.addView(route, new FrameLayout.LayoutParams(DriverUi.MATCH, DriverUi.MATCH));
            LinearLayout controls = ui.row();
            resize = ui.button("Развернуть карту", false, () -> setExpanded(!expanded));
            controls.addView(resize, new LinearLayout.LayoutParams(DriverUi.WRAP, ui.dp(46)));
            if (!order.isNull("pickup_lat") && !order.isNull("destination_lat")) {
                LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(ui.dp(46), ui.dp(46));
                space.leftMargin = ui.dp(7);
                controls.addView(ui.iconButton("pin", "Показать весь маршрут", route::fitDemoRoute), space);
            }
            FrameLayout.LayoutParams controlSpace = new FrameLayout.LayoutParams(DriverUi.WRAP, DriverUi.WRAP, Gravity.BOTTOM | Gravity.START);
            controlSpace.setMargins(ui.dp(12), 0, 0, ui.dp(16));
            mapFrame.addView(controls, controlSpace);
            body.addView(mapFrame, new LinearLayout.LayoutParams(DriverUi.MATCH, normalHeight));
            LinearLayout sheet = panel(ui, false);
            LinearLayout meter = panel(ui, true);
            LinearLayout label = ui.row();
            LinearLayout details = ui.column();
            ui.add(details, ui.text(active ? "В пути" : "Поездка завершена", 17, ui.accentInk, true), 0);
            subtitle = ui.text(active ? "До завершения поездки" : "Выручка за поездку", 12, ui.muted, false);
            ui.add(details, subtitle, 2);
            label.addView(details, new LinearLayout.LayoutParams(0, DriverUi.WRAP, 1));
            amount = ui.text(active ? time(trip.optInt("remaining_s")) : money(order.optInt("price")), 26, ui.accentInk, true);
            label.addView(amount);
            ui.add(meter, label, 0);
            progress = new ProgressBar(body.getContext(), null, android.R.attr.progressBarStyleHorizontal);
            progress.setMax(total);
            progress.setContentDescription(ui.msg(R.string.driver_training_progress));
            progress.setProgressTintList(ColorStateList.valueOf(ui.accentInk));
            LinearLayout.LayoutParams progressSpace = new LinearLayout.LayoutParams(DriverUi.MATCH, ui.dp(6));
            progressSpace.topMargin = ui.dp(7);
            meter.addView(progress, progressSpace);
            ui.add(sheet, meter, 0);
            destination = ui.column();
            ui.add(destination, ui.text(order.optString("destination"), 16, ui.text, true), 0);
            ui.add(destination, ui.text("Точка назначения · " + distance(order.optInt("distance_m")), 13, ui.muted, false), 4);
            ui.add(sheet, destination, 13);
            if (active) {
                LinearLayout actions = ui.row();
                actions.addView(ui.button("Голос", true, microphone), new LinearLayout.LayoutParams(0, DriverUi.WRAP, 1));
                LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(0, DriverUi.WRAP, 1);
                space.leftMargin = ui.dp(8);
                actions.addView(ui.button("Чат", false, chat), space);
                ui.add(sheet, actions, 12);
            } else ui.add(sheet, ui.button("К заказам", true, back), 12);
            ui.add(body, sheet, 0);
            if (active) update(trip.optInt("remaining_s"));
            else {
                progress.setProgress(total);
                route.setDemoProgress(1f);
            }
        }

        void update(int remaining) {
            amount.setText(time(remaining));
            progress.setProgress(Math.max(0, total - remaining), true);
            route.setDemoProgress(1f - (float) remaining / total);
        }

        private void setExpanded(boolean value) {
            expanded = value;
            resize.setText(value ? "Свернуть карту" : "Развернуть карту");
            destination.setVisibility(value ? View.GONE : View.VISIBLE);
            subtitle.setVisibility(value ? View.GONE : View.VISIBLE);
            mapFrame.getLayoutParams().height = value ? expandedHeight : normalHeight;
            mapFrame.requestLayout();
        }

        boolean collapseMap() {
            if (!expanded) return false;
            setExpanded(false);
            return true;
        }
    }
}
