package ru.drivecopilot.mobile;

import org.json.JSONException;
import org.json.JSONObject;
import java.util.Random;
import java.util.UUID;

/** Synthetic Yakutsk fixtures. Coordinates and fares are simulator inputs. */
final class SimulatedOfferSource {
    private static final String[] STOPS = {"Площадь Ленина", "Площадь Орджоникидзе", "Комсомольская площадь", "Площадь Победы", "Крытый рынок"};
    private static final double[] LAT = {62.0272,62.0298,62.0434,62.0461,62.0332};
    private static final double[] LON = {129.7320,129.7384,129.7224,129.7558,129.7519};
    private final Random random = new Random();
    private static final String[] PASSENGERS = {"Анна", "Михаил", "Ирина", "Александр", "Ольга", "Николай"};

    long delay(int minSeconds, int maxSeconds) {
        return 1000L * (minSeconds + random.nextInt(maxSeconds - minSeconds + 1));
    }

    String reply(String message){
        if(message.equals("Где вас ждать?") || message.equals("Ханна кэтэһиэбин?")) return "У главного входа.";
        if(message.equals("Я на месте") || message.equals("Тиийдим")) return "Спасибо, выхожу.";
        return "Сообщение получил.";
    }

    JSONObject generate() throws JSONException {
        int a = random.nextInt(STOPS.length);
        int b = (a + 1 + random.nextInt(STOPS.length - 1)) % STOPS.length;
        double km = Math.hypot((LAT[b]-LAT[a])*111, (LON[b]-LON[a])*52);
        return new JSONObject().put("id", UUID.randomUUID().toString()).put("pickup", STOPS[a])
            .put("dropoff", STOPS[b]).put("pickupLat", LAT[a]).put("pickupLon", LON[a])
            .put("dropoffLat", LAT[b]).put("dropoffLon", LON[b])
            .put("passenger", PASSENGERS[random.nextInt(PASSENGERS.length)])
            .put("passengerRating",(46 + random.nextInt(5))/10.0)
            .put("conditions",random.nextBoolean() ? "Встреча у главного входа" : "Без дополнительных условий")
            .put("payment",random.nextBoolean() ? "Наличные" : "Картой")
            .put("fare", 150 + 10 * Math.round(4 * km + random.nextInt(8))).put("simulated", true);
    }
}
