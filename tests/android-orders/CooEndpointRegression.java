package ru.drivecopilot.mobile;

import java.util.List;
import java.util.Map;

public final class CooEndpointRegression {
    public static void main(String[] args) {
        equal("https://taxi.example", CooEndpoint.normalizeOrigin(" https://taxi.example/ "));
        equal("https://taxi.example:8443", CooEndpoint.normalizeOrigin("https://taxi.example:8443"));
        equal("", CooEndpoint.normalizeOrigin(" "));
        for (String invalid : List.of("http://taxi.example", "https://taxi.example/a",
                "https://user@taxi.example/", "https://taxi.example?key=abc", "https://taxi.example#secret")) {
            equal(null, CooEndpoint.normalizeOrigin(invalid));
        }
        String demo = "drive_access=ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcd";
        String local = "drive_session=0123456789abcdef0123456789abcdef";
        equal(demo, CooEndpoint.sessionCookie(Map.of("set-cookie", List.of(local, demo + "; Secure; HttpOnly"))));
        equal(local, CooEndpoint.sessionCookie(Map.of("Set-Cookie", List.of("analytics=ignore", local + "; Path=/"))));
        equal("", CooEndpoint.sessionCookie(Map.of("Set-Cookie", List.of("untrusted=ignore", "drive_access=wrong"))));
        equal("true", String.valueOf(CooEndpoint.validAccessCookie(demo)));
        equal("false", String.valueOf(CooEndpoint.validAccessCookie(local)));
        equal("false", String.valueOf(CooEndpoint.validAccessCookie(demo + "; injected=yes")));
        System.out.println("CooEndpointRegression PASS");
    }

    private static void equal(String expected, String actual) {
        if (!java.util.Objects.equals(expected, actual)) throw new AssertionError("Unexpected endpoint or session result");
    }
}
