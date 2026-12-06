package cn.edu.swust.mc.report;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

public final class ReportClient {
    private final ReportConfig config;

    public ReportClient(ReportConfig config) {
        this.config = config;
    }

    public boolean send(List<PlayerTime> players, int maxPlayers, String version, String loader, long sequence) {
        if (!config.valid()) {
            if (config.debug) {
                System.out.println("[minecraft-server-report] server-id 或 api-key 未配置，跳过上报");
            }
            return false;
        }
        String payload = json(players, maxPlayers, version, loader, sequence);
        HttpURLConnection connection = null;
        try {
            URL url = new URL(config.baseUrl + "/api/plugins/minecraft-server/report");
            connection = (HttpURLConnection) url.openConnection();
            int timeout = config.httpTimeoutSeconds * 1000;
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Authorization", "Bearer " + config.apiKey);
            byte[] body = payload.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            String response = read(stream);
            boolean ok = status >= 200 && status < 300;
            if (!ok || config.debug) {
                System.out.println("[minecraft-server-report] HTTP " + status + " " + response);
            }
            return ok;
        } catch (Exception e) {
            if (config.debug) {
                System.out.println("[minecraft-server-report] 上报失败：" + e.getMessage());
            }
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private String json(List<PlayerTime> players, int maxPlayers, String version, String loader, long sequence) {
        StringBuilder json = new StringBuilder(512);
        json.append('{')
                .append("\"serverId\":\"").append(escape(config.serverId)).append("\",")
                .append("\"observedAt\":\"").append(Instant.now()).append("\",")
                .append("\"sequence\":").append(sequence).append(',')
                .append("\"meta\":{")
                .append("\"version\":\"").append(escape(version)).append("\",")
                .append("\"loader\":\"").append(escape(loader)).append("\",")
                .append("\"maxPlayers\":").append(Math.max(0, maxPlayers))
                .append("},")
                .append("\"online\":[");
        boolean first = true;
        for (PlayerTime player : players) {
            if (!player.online()) continue;
            if (!first) json.append(',');
            first = false;
            json.append('{')
                    .append("\"uuid\":\"").append(escape(player.uuid())).append("\",")
                    .append("\"name\":\"").append(escape(player.name())).append("\",")
                    .append("\"afk\":").append(player.afk())
                    .append(",\"sessionStartedAt\":");
            appendString(json, player.sessionStartedAt());
            json.append('}');
        }
        json.append("],\"players\":[");
        first = true;
        for (PlayerTime player : players) {
            if (!first) json.append(',');
            first = false;
            json.append('{')
                    .append("\"uuid\":\"").append(escape(player.uuid())).append("\",")
                    .append("\"name\":\"").append(escape(player.name())).append("\",")
                    .append("\"totalMillis\":").append(Math.max(0, player.totalMillis())).append(',')
                    .append("\"afkMillis\":").append(Math.max(0, player.afkMillis())).append(',')
                    .append("\"lastSeenAt\":");
            appendString(json, player.lastSeenAt());
            json.append('}');
        }
        json.append("]}");
        return json.toString();
    }

    private static String read(InputStream stream) throws Exception {
        if (stream == null) return "";
        StringBuilder result = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (result.length() > 0) result.append('\n');
                result.append(line);
            }
        }
        return result.toString();
    }

    private static void appendString(StringBuilder json, String value) {
        if (value == null || value.trim().isEmpty()) json.append("null");
        else json.append('"').append(escape(value)).append('"');
    }

    private static String escape(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    out.append("\\\\");
                    break;
                case '"':
                    out.append("\\\"");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        return out.toString();
    }
}
