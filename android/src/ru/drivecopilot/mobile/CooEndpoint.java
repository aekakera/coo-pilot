package ru.drivecopilot.mobile;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Map;

final class CooEndpoint {
    private CooEndpoint() {}

    static boolean validAccessCookie(String cookie) {
        return cookie.matches("drive_access=[A-Za-z0-9_-]{20,128}");
    }

    static String normalizeOrigin(String input) {
        String value = input.trim();
        if (value.isEmpty()) return "";
        try {
            URI origin = new URI(value);
            String path = origin.getRawPath();
            if (!"https".equalsIgnoreCase(origin.getScheme()) || origin.getHost() == null
                    || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                    || origin.getPort() > 65535 || origin.getPort() == 0
                    || (path != null && !path.isEmpty() && !"/".equals(path))) return null;
            return "https://" + origin.getRawAuthority();
        } catch (URISyntaxException ignored) {
            return null;
        }
    }

    static String sessionCookie(Map<String, List<String>> headers) {
        for (String name : new String[]{"drive_access=", "drive_session="}) {
            for (Map.Entry<String, List<String>> header : headers.entrySet()) {
                if (!"Set-Cookie".equalsIgnoreCase(header.getKey())) continue;
                for (String value : header.getValue()) {
                    String token = value.split(";", 2)[0].trim();
                    if (token.startsWith(name) && token.substring(name.length()).matches("[A-Za-z0-9_-]{20,128}")) {
                        return token;
                    }
                }
            }
        }
        return "";
    }
}
