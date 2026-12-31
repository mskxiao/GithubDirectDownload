package com.github.directdownload;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/** Only fixed public GitHub names go to the resolver, never a request URL or a repository name. */
final class GitHubDns {
    private final ConcurrentHashMap<String, Answer> cache = new ConcurrentHashMap<>();
    private final ThreadLocal<Boolean> querying = new ThreadLocal<>();

    private static boolean supported(String host) {
        return switch (host) {
            case "github.com", "api.github.com", "github.githubassets.com",
                 "avatars.githubusercontent.com", "raw.githubusercontent.com",
                 "user-images.githubusercontent.com", "private-user-images.githubusercontent.com",
                 "objects.githubusercontent.com", "release-assets.githubusercontent.com",
                 "codeload.github.com" -> true;
            default -> false;
        };
    }

    // null tells the interceptor to use the original resolver, including its exception semantics.
    InetAddress[] lookup(String hostname) {
        String host = hostname.toLowerCase(Locale.ROOT);
        if (!supported(host) || querying.get() != null) return null;
        querying.set(true);
        try {
            Answer answer = cache.compute(host, (name, old) -> {
                if (old != null && System.nanoTime() - old.expiresAt < 0) return old;
                try {
                    return query(name);
                } catch (IOException | JSONException | RuntimeException e) {
                    // Don't add another timeout to every retry on networks without AliDNS.
                    return new Answer(null, 30);
                }
            });
            return answer.addresses == null ? null : answer.addresses.clone();
        } finally {
            querying.remove();
        }
    }

    private static Answer query(String host) throws IOException, JSONException {
        URL url = new URL("https://dns.alidns.com/resolve?type=A&name=" + host);
        HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(1500);
            conn.setRequestProperty("Accept", "application/dns-json");
            if (conn.getResponseCode() != 200) throw new IOException("DNS HTTP status");
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                for (int n; (n = in.read(buf)) != -1; ) {
                    if (bytes.size() + n > 16384) throw new IOException("DNS response size");
                    bytes.write(buf, 0, n);
                }
                return parse(host, new JSONObject(bytes.toString(StandardCharsets.UTF_8.name())));
            }
        } finally {
            conn.disconnect();
        }
    }

    private static Answer parse(String host, JSONObject json) throws IOException, JSONException {
        JSONObject question = json.getJSONObject("Question");
        if (json.getInt("Status") != 0 || json.optBoolean("TC") || question.getInt("type") != 1
                || !(host + ".").equalsIgnoreCase(question.getString("name"))) {
            throw new IOException("Invalid DNS response");
        }
        JSONArray answers = json.getJSONArray("Answer");
        ArrayList<InetAddress> ips = new ArrayList<>();
        int ttl = 300;
        for (int i = 0; i < answers.length(); i++) {
            JSONObject item = answers.getJSONObject(i);
            if (item.optInt("type") != 1 || !(host + ".").equalsIgnoreCase(item.optString("name"))) continue;
            byte[] address = ipv4(item.optString("data"));
            if (address == null) continue;
            InetAddress ip = InetAddress.getByAddress(host, address);
            if (ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress()) continue;
            if (!ips.contains(ip)) ips.add(ip);
            ttl = Math.min(ttl, Math.max(0, item.optInt("TTL", 0)));
        }
        if (ips.isEmpty()) throw new IOException("No usable DNS answer");
        return new Answer(ips.toArray(new InetAddress[0]), ttl);
    }

    // Do not call getByName on resolver-controlled input. getByAddress retains the TLS hostname.
    private static byte[] ipv4(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] result = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (!parts[i].matches("[0-9]{1,3}")) return null;
            int n = Integer.parseInt(parts[i]);
            if (n > 255) return null;
            result[i] = (byte) n;
        }
        int first = result[0] & 255;
        if (first == 0 || first >= 224 || (first == 100 && (result[1] & 0xc0) == 64)) return null;
        return result;
    }

    private static final class Answer {
        final InetAddress[] addresses;
        final long expiresAt;

        Answer(InetAddress[] addresses, int ttl) {
            this.addresses = addresses;
            expiresAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(ttl);
        }
    }
}
