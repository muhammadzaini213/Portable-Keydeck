package id.keydeck.app;

import android.net.Uri;

import java.util.Locale;

/** Validated receiver address from a pairing URL or QR code (see spec/pairing.md). */
final class PairingAddress {
    static final int DEFAULT_PORT = 8090;

    final String host;
    final int port;
    final String token;

    PairingAddress(String host, int port, String token) {
        this.host = host;
        this.port = port;
        this.token = token;
    }

    String url() {
        return "http://" + host + ":" + port + "/?t=" + token;
    }

    /** Lowercase 32-hex token, or null when missing or malformed. */
    static String normalizeToken(String token) {
        if (token == null) return null;
        token = token.trim().toLowerCase(Locale.US);
        return token.matches("[0-9a-f]{32}") ? token : null;
    }

    /** Returns the address for a pairing URL, or null when invalid. */
    static PairingAddress parse(String raw) {
        if (raw == null) return null;
        String value = raw.trim();
        if (value.isEmpty()) return null;

        if (value.startsWith("keydeck://")) {
            try {
                Uri uri = Uri.parse(value);
                String host = uri.getHost();
                int port = uri.getPort();
                if (host == null || host.isEmpty()) {
                    host = uri.getQueryParameter("host");
                    String portParam = uri.getQueryParameter("port");
                    if (portParam != null && !portParam.isEmpty()) {
                        port = Integer.parseInt(portParam);
                    }
                }
                if (host == null || host.isEmpty()) return null;
                if (port <= 0) port = DEFAULT_PORT;
                String token = normalizeToken(uri.getQueryParameter("t"));
                if (token == null) return null;
                return new PairingAddress(host, port, token);
            } catch (Exception exc) {
                return null;
            }
        }

        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "http://" + value;
        }
        try {
            Uri uri = Uri.parse(value);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty()) return null;
            if (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) {
                return null;
            }
            int port = uri.getPort();
            if (port <= 0) port = DEFAULT_PORT;
            String token = normalizeToken(uri.getQueryParameter("t"));
            if (token == null) return null;
            return new PairingAddress(host, port, token);
        } catch (Exception exc) {
            return null;
        }
    }
}
