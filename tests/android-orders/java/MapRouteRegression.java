package ru.drivecopilot.mobile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONObject;

/** Reproducible checks for both 2GIS route response formats used by the native map. */
public final class MapRouteRegression {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        String nativeResponse="{\"status\":\"OK\",\"result\":[{\"total_distance\":2750,\"total_duration\":610,"
            +"\"maneuvers\":[{\"outcoming_path\":{\"geometry\":[{\"selection\":\"LINESTRING (129.732 62.0272,"
            +"129.74 62.035,129.74 62.035)\"},{\"selection\":\"LINESTRING Z (129.74 62.035 108,129.7558 62.0461 112)\"}]}},{}]}]}";
        NativeMapNetwork.Road direct=NativeMapNetwork.parseTwoGis(new JSONObject(nativeResponse));
        check(direct.points.size()==3 && direct.distance==2750 && direct.duration==610,"2GIS details or points lost");
        check(direct.points.get(0).latitude==62.0272 && direct.points.get(0).longitude==129.732,"WKT axes swapped");

        String proxyResponse="{\"provider\":\"2gis\",\"distance_m\":2750,\"duration_s\":610,\"points\":"
            +"[[62.0272,129.732],[62.035,129.74],[62.0461,129.7558]]}";
        NativeMapNetwork.Road proxy=NativeMapNetwork.proxyRoad(new JSONObject(proxyResponse));
        check(proxy.points.size()==3 && proxy.distance==direct.distance,"Proxy and native route measurements differ");
        check(NativeMapNetwork.Point.same(direct.points.get(0),proxy.points.get(0)),"Proxy axes swapped");
        try {
            NativeMapNetwork.proxyRoad(new JSONObject(proxyResponse.replace("62.0272,129.732","129.732,62.0272")));
            throw new AssertionError("Invalid latitude accepted");
        } catch (IOException expected) {}
        try {
            NativeMapNetwork.parseTwoGis(new JSONObject(nativeResponse.replace("\"OK\"","\"ROUTE_NOT_FOUND\"")));
            throw new AssertionError("Failed routing status accepted");
        } catch (IOException expected) {}
        if (args.length>0) {
            NativeMapNetwork.Road live=NativeMapNetwork.parseTwoGis(new JSONObject(Files.readString(Path.of(args[0]))));
            check(live.distance>0 && live.duration>0 && live.points.size()>2,"Live 2GIS response lost");
            System.out.printf("PASS: live 2GIS response %.0f m, %.0f s, %d points%n",live.distance,live.duration,live.points.size());
        }
        System.out.println("PASS: native WKT, proxy coordinates, invalid status and invalid coordinates");
    }
}
