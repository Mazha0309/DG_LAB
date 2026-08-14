package online.kbpf.dg_lab.protocol;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Builders and parsers for the DG-LAB 4 Socket protocol.
 *
 * <p>The Minecraft-facing server stays in the client source set, while this
 * protocol-only class deliberately has no Minecraft dependencies so its wire
 * format can be covered by ordinary unit tests.</p>
 */
public final class DgLabV4Protocol {
    public static final int CHANNEL_A = 0;
    public static final int CHANNEL_B = 1;
    public static final String OFFICIAL_RELAY_URL = "wss://trex.dungeon-lab.cn/v4";

    private static final String PAIRING_PAGE = "https://dungeon-lab.cn/s/?v=1&action=socket&url=";
    private static final Pattern V3_HEX_FRAME = Pattern.compile("(?i)[0-9a-f]{16}");

    private DgLabV4Protocol() {
    }

    public record TargetQuery(boolean present, String value) {
    }

    public static String pairingQrUrl(String address, int port, String controllerId) {
        String host = address;
        if (host.contains(":") && !host.startsWith("[")) {
            host = '[' + host + ']';
        }
        String socketUrl = "ws://" + host + ':' + port + "/?tid=" + encodeComponent(controllerId);
        return pairingQrUrl(socketUrl);
    }

    public static String pairingQrUrl(String socketUrl) {
        return PAIRING_PAGE + encodeComponent(socketUrl);
    }

    public static String relaySocketUrl(String controllerId) {
        return OFFICIAL_RELAY_URL + "?tid=" + encodeComponent(controllerId);
    }

    public static TargetQuery targetQuery(String resource) {
        if (resource == null) {
            return new TargetQuery(false, "");
        }

        int queryIndex = resource.indexOf('?');
        if (queryIndex < 0) {
            return new TargetQuery(false, "");
        }

        String query = resource.substring(queryIndex + 1);
        int fragmentIndex = query.indexOf('#');
        if (fragmentIndex >= 0) {
            query = query.substring(0, fragmentIndex);
        }

        for (String pair : query.split("&")) {
            int equalsIndex = pair.indexOf('=');
            String rawKey = equalsIndex < 0 ? pair : pair.substring(0, equalsIndex);
            if (!"tid".equals(decodeComponent(rawKey))) {
                continue;
            }
            String rawValue = equalsIndex < 0 ? "" : pair.substring(equalsIndex + 1);
            return new TargetQuery(true, decodeComponent(rawValue));
        }
        return new TargetQuery(false, "");
    }

    public static JsonObject hello(String clientId) {
        JsonObject frame = new JsonObject();
        frame.addProperty("type", "hello");
        frame.addProperty("clientId", clientId);
        return frame;
    }

    public static JsonObject controllerAttached(String controllerId) {
        JsonObject frame = new JsonObject();
        frame.addProperty("type", "controller_attached");
        frame.addProperty("clientId", controllerId);
        return frame;
    }

    public static JsonObject heartbeat() {
        JsonObject frame = new JsonObject();
        frame.addProperty("type", "heartbeat");
        return frame;
    }

    public static JsonObject pong(long timestamp) {
        JsonObject frame = new JsonObject();
        frame.addProperty("type", "pong");
        frame.addProperty("ts", timestamp);
        return frame;
    }

    public static JsonObject error(String code) {
        JsonObject frame = new JsonObject();
        frame.addProperty("type", "error");
        frame.addProperty("code", code);
        return frame;
    }

    public static JsonObject devicesGet(String requestId) {
        return appMessage(request(requestId, "devices.get", null));
    }

    public static JsonObject socketReject(String requestId) {
        return appMessage(request(requestId, "socket.reject", null));
    }

    public static JsonObject relayTarget(JsonObject messageFrame, String clientId) {
        if (messageFrame == null || !"message".equals(stringValue(messageFrame, "type"))) {
            throw new IllegalArgumentException("relay target can only be added to a message frame");
        }
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalArgumentException("relay clientId is empty");
        }

        JsonObject targeted = messageFrame.deepCopy();
        targeted.addProperty("clientId", clientId);
        return targeted;
    }

    public static JsonObject addIntensity(String requestId, String slotId, int channel, int value) {
        JsonObject operation = operationBase(slotId, channel, 3);
        operation.addProperty("v", value);
        return appMessage(request(requestId, "device.op", operation));
    }

    public static JsonObject resetIntensity(String requestId, String slotId, int channel) {
        JsonObject operation = operationBase(slotId, channel, 7);
        operation.addProperty("v", 0);
        return appMessage(request(requestId, "device.op", operation));
    }

    public static JsonObject appendPulse(
            String requestId,
            String slotId,
            int channel,
            int durationMs,
            JsonArray frames
    ) {
        JsonObject operation = operationBase(slotId, channel, 0);
        operation.addProperty("d", Math.max(durationMs, 0));
        operation.addProperty("im", true);
        operation.add("v", frames.deepCopy());
        operation.addProperty("ver", 3);
        return appMessage(request(requestId, "device.op", operation));
    }

    public static JsonObject clearOperations(String requestId, String slotId, int channel) {
        JsonObject data = new JsonObject();
        data.addProperty("s", slotId);
        data.addProperty("c", channel);
        return appMessage(request(requestId, "device.op.clear", data));
    }

    public static JsonArray parseWaveformFrames(String waveform) {
        if (waveform == null || waveform.isBlank()) {
            throw new IllegalArgumentException("waveform is empty");
        }

        final JsonElement parsed;
        try {
            parsed = JsonParser.parseString('[' + waveform + ']');
        } catch (JsonParseException exception) {
            throw new IllegalArgumentException("waveform is not a JSON frame list", exception);
        }

        if (!parsed.isJsonArray() || parsed.getAsJsonArray().isEmpty()) {
            throw new IllegalArgumentException("waveform contains no frames");
        }

        JsonArray frames = new JsonArray();
        for (JsonElement element : parsed.getAsJsonArray()) {
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("waveform frame must be a hexadecimal string");
            }
            String frame = element.getAsString();
            if (!V3_HEX_FRAME.matcher(frame).matches()) {
                throw new IllegalArgumentException("invalid V3 waveform frame: " + frame);
            }
            frames.add(frame.toUpperCase());
        }
        return frames;
    }

    private static JsonObject operationBase(String slotId, int channel, int action) {
        if (channel != CHANNEL_A && channel != CHANNEL_B) {
            throw new IllegalArgumentException("channel must be 0 or 1");
        }
        JsonObject operation = new JsonObject();
        operation.addProperty("s", slotId);
        operation.addProperty("t", action);
        operation.addProperty("c", channel);
        operation.addProperty("p", 1);
        return operation;
    }

    private static JsonObject request(String requestId, String method, JsonObject data) {
        JsonObject request = new JsonObject();
        request.addProperty("t", "req");
        request.addProperty("reqId", requestId);
        request.addProperty("m", method);
        if (data != null) {
            request.add("data", data);
        }
        return request;
    }

    private static JsonObject appMessage(JsonObject data) {
        JsonObject frame = new JsonObject();
        frame.addProperty("type", "message");
        frame.add("data", data);
        return frame;
    }

    private static String encodeComponent(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String decodeComponent(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException exception) {
            return value;
        }
    }

    private static String stringValue(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                ? element.getAsString()
                : "";
    }
}
