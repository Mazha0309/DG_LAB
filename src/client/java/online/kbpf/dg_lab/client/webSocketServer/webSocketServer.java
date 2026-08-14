package online.kbpf.dg_lab.client.webSocketServer;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.mojang.logging.LogUtils;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import online.kbpf.dg_lab.client.entity.DGStrength;
import online.kbpf.dg_lab.client.entity.clientInfo;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.slf4j.Logger;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static online.kbpf.dg_lab.client.Dg_labClient.waveformMap;

public class webSocketServer extends WebSocketServer {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new Gson();
    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\d+");
    private static final long HEARTBEAT_INTERVAL_MS = 60_000L;

    // The controller ID stays stable for this Minecraft session and is embedded in the QR code.
    private final String controllerId = UUID.randomUUID().toString();
    private volatile boolean isRunning = false;
    private volatile boolean isConnected = false;
    private volatile WebSocket client;
    private volatile String appId = "";
    private volatile clientInfo clientInfo = new clientInfo();
    private volatile DGStrength dgStrength = new DGStrength();
    private Timer heartbeatTimer;

    /**
     * @param address address used by the local WebSocket server
     */
    public webSocketServer(InetSocketAddress address) {
        super(address);
    }

    @Override
    public synchronized void onOpen(WebSocket conn, ClientHandshake handshake) {
        if (client != null && client.isOpen()) {
            sendJson(conn, new clientInfo("error", controllerId, appId, "400"));
            conn.close(1008, "already_connected");
            LOGGER.warn("Rejected an additional DG-LAB WebSocket connection from {}", conn.getRemoteSocketAddress());
            return;
        }

        stopHeartbeat();
        dgStrength = new DGStrength();
        isConnected = false;
        client = conn;
        appId = UUID.randomUUID().toString();
        clientInfo = createUnboundClientInfo();

        // Both legacy and current apps expect an ID assignment first.
        if (!sendJson(conn, clientInfo)) {
            conn.close(1011, "initial_bind_failed");
            return;
        }

        showSafetyNotice();

        String requestedTargetId = extractRequestedTargetId(handshake);
        LOGGER.info("DG-LAB WebSocket opened from {}, resource={}, targetId={}",
                conn.getRemoteSocketAddress(),
                handshake == null ? "" : handshake.getResourceDescriptor(),
                requestedTargetId);

        // DG-LAB 4 supplies the controller ID in the WebSocket URL and waits for
        // bind:200. Older apps send an additional DGLAB bind frame, handled below.
        if (controllerId.equals(requestedTargetId)) {
            completeBinding(conn, "request target");
        }
    }

    @Override
    public synchronized void onClose(WebSocket conn, int code, String reason, boolean remote) {
        LOGGER.info("DG-LAB WebSocket closed: remote={}, code={}, reason={}, peer={}",
                remote, code, reason == null || reason.isBlank() ? "-" : reason, conn.getRemoteSocketAddress());

        if (conn.equals(client)) {
            stopHeartbeat();
            isConnected = false;
            client = null;
            appId = "";
            clientInfo = createUnboundClientInfo();
        }
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        if (conn != client) {
            LOGGER.warn("Ignoring DG-LAB message from a non-active connection");
            return;
        }

        final clientInfo incoming;
        try {
            incoming = GSON.fromJson(message, clientInfo.class);
        } catch (JsonParseException exception) {
            LOGGER.warn("Ignoring malformed DG-LAB JSON", exception);
            sendJson(conn, new clientInfo("error", "", "", "403"));
            return;
        }

        if (incoming == null) {
            LOGGER.warn("Ignoring empty DG-LAB message");
            return;
        }

        if ("bind".equals(incoming.getType())) {
            boolean knownHandshake = "DGLAB".equals(incoming.getMessage())
                    || "targetId".equals(incoming.getMessage());
            boolean matchingIds = controllerId.equals(incoming.getClientId())
                    && appId.equals(incoming.getTargetId());

            if (knownHandshake && matchingIds) {
                // Reply again even if URL-based pairing already succeeded. This is
                // required by old apps that send a follow-up DGLAB bind frame.
                completeBinding(conn, "legacy bind frame");
            } else {
                LOGGER.warn("Rejected DG-LAB bind frame: clientId={}, targetId={}, message={}",
                        incoming.getClientId(), incoming.getTargetId(), incoming.getMessage());
                sendJson(conn, new clientInfo("bind", incoming.getClientId(), incoming.getTargetId(), "401"));
            }
            return;
        }

        if ("msg".equals(incoming.getType())) {
            updateStrength(incoming.getMessage());
        }
    }

    @Override
    public void onError(WebSocket conn, Exception exception) {
        if (conn == null) {
            LOGGER.error("DG-LAB WebSocket server error", exception);
        } else {
            LOGGER.error("DG-LAB WebSocket error from {}", conn.getRemoteSocketAddress(), exception);
        }
    }

    @Override
    public void onStart() {
        isRunning = true;
        LOGGER.info("DG-LAB WebSocket server listening on {}", getAddress());
    }

    private synchronized void completeBinding(WebSocket conn, String source) {
        if (conn != client || !conn.isOpen()) {
            return;
        }

        boolean firstBinding = !isConnected;
        clientInfo boundInfo = new clientInfo("bind", controllerId, appId, "200");
        clientInfo = boundInfo;

        if (!sendJson(conn, boundInfo)) {
            isConnected = false;
            return;
        }

        isConnected = true;
        if (firstBinding) {
            startHeartbeat(conn);
            LOGGER.info("DG-LAB app bound successfully via {}", source);
        } else {
            LOGGER.debug("Repeated DG-LAB bind acknowledged via {}", source);
        }
    }

    private synchronized void startHeartbeat(WebSocket connection) {
        stopHeartbeat();
        heartbeatTimer = new Timer("DG-LAB heartbeat", true);
        heartbeatTimer.schedule(new TimerTask() {
            @Override
            public void run() {
                if (isConnected && connection == client && connection.isOpen()) {
                    sendEnvelope(connection, "heartbeat", "200");
                } else {
                    cancel();
                }
            }
        }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS);
    }

    private synchronized void stopHeartbeat() {
        if (heartbeatTimer != null) {
            heartbeatTimer.cancel();
            heartbeatTimer.purge();
            heartbeatTimer = null;
        }
    }

    private clientInfo createUnboundClientInfo() {
        return new clientInfo("bind", appId, "", "targetId");
    }

    private static String extractRequestedTargetId(ClientHandshake handshake) {
        if (handshake == null || handshake.getResourceDescriptor() == null) {
            return "";
        }

        String resource = handshake.getResourceDescriptor().trim();
        int queryIndex = resource.indexOf('?');
        if (queryIndex >= 0 && queryIndex + 1 < resource.length()) {
            String query = resource.substring(queryIndex + 1);
            for (String pair : query.split("&")) {
                int equalsIndex = pair.indexOf('=');
                if (equalsIndex <= 0) {
                    continue;
                }
                String key = decodeUrlComponent(pair.substring(0, equalsIndex));
                if ("tid".equals(key) || "targetId".equals(key)) {
                    return decodeUrlComponent(pair.substring(equalsIndex + 1));
                }
            }
            resource = resource.substring(0, queryIndex);
        }

        while (resource.startsWith("/")) {
            resource = resource.substring(1);
        }
        while (resource.endsWith("/")) {
            resource = resource.substring(0, resource.length() - 1);
        }

        int slashIndex = resource.lastIndexOf('/');
        String lastSegment = slashIndex >= 0 ? resource.substring(slashIndex + 1) : resource;
        return decodeUrlComponent(lastSegment);
    }

    private static String decodeUrlComponent(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException exception) {
            return value;
        }
    }

    private static void showSafetyNotice() {
        MinecraftClient minecraft = MinecraftClient.getInstance();
        minecraft.execute(() -> {
            if (minecraft.player == null) {
                return;
            }
            minecraft.player.sendMessage(Text.literal("==="));
            minecraft.player.sendMessage(Text.literal("作者不对使用此模组造成的人身伤害和精神伤害负责"));
            minecraft.player.sendMessage(Text.literal("使用此模组请自行注意人身安全"));
            minecraft.player.sendMessage(Text.literal("==="));
        });
    }

    private static void showMessageTooLongError() {
        MinecraftClient minecraft = MinecraftClient.getInstance();
        minecraft.execute(() -> {
            if (minecraft.player != null) {
                minecraft.player.sendMessage(Text.literal("发送的消息长度超过1950")
                        .setStyle(Style.EMPTY.withColor(0xFF0000)));
            }
        });
    }

    private void updateStrength(String message) {
        if (message == null || message.isBlank()) {
            return;
        }

        List<Integer> numbers = new ArrayList<>();
        Matcher matcher = NUMBER_PATTERN.matcher(message);
        try {
            while (matcher.find()) {
                numbers.add(Integer.parseInt(matcher.group()));
            }
        } catch (NumberFormatException exception) {
            LOGGER.warn("Ignoring invalid DG-LAB strength message: {}", message);
            return;
        }

        if (numbers.size() == 1 && numbers.getFirst() == 405) {
            showMessageTooLongError();
            return;
        }

        if (numbers.size() < 4) {
            LOGGER.debug("Ignoring unrecognized DG-LAB status message: {}", message);
            return;
        }

        dgStrength.setAStrength(numbers.get(0));
        dgStrength.setBStrength(numbers.get(1));
        dgStrength.setAMaxStrength(numbers.get(2));
        dgStrength.setBMaxStrength(numbers.get(3));
    }

    private static boolean sendJson(WebSocket connection, clientInfo payload) {
        if (connection == null || !connection.isOpen()) {
            return false;
        }
        try {
            connection.send(GSON.toJson(payload, clientInfo.class));
            return true;
        } catch (RuntimeException exception) {
            LOGGER.warn("Failed to send DG-LAB WebSocket message", exception);
            return false;
        }
    }

    private void sendEnvelope(WebSocket connection, String type, String message) {
        clientInfo current = clientInfo;
        sendJson(connection, new clientInfo(type, current.getClientId(), current.getTargetId(), message));
    }

    private void sendMessage(String type, String message) {
        WebSocket activeClient = client;
        if (isConnected && activeClient != null && activeClient.isOpen()) {
            sendEnvelope(activeClient, type, message);
        }
    }

    /**
     * @param value strength value
     * @param mode strength mode (0: reduce, 1: increase, 2: set)
     * @param A1or2B channel (1: A, 2: B)
     */
    public void sendStrengthToClient(int value, int mode, int A1or2B) {
        sendMessage("msg", "strength-" + A1or2B + '+' + mode + '+' + value);
    }

    public void setDelayTime(int A, int B) {
        dgStrength.setADelayTime(A);
        dgStrength.setBDelayTime(B);
    }

    public void setADelayTime(int A) {
        dgStrength.setADelayTime(A);
    }

    public void setBDelayTime(int B) {
        dgStrength.setBDelayTime(B);
    }

    public void setStrength(DGStrength DGStrength) {
        dgStrength = DGStrength;
    }

    public void sendStrength() {
        if (isConnected) {
            sendMessage("msg", "strength-1+2+" + Math.min(dgStrength.getAStrength(), dgStrength.getAMaxStrength()));
            sendMessage("msg", "strength-2+2+" + Math.min(dgStrength.getBStrength(), dgStrength.getBMaxStrength()));
        }
    }

    public DGStrength getStrength() {
        return dgStrength;
    }

    public void CleanFrequency(int A1orB2) {
        if (A1orB2 == 1) {
            sendMessage("msg", "clear-1");
        } else if (A1orB2 == 2) {
            sendMessage("msg", "clear-2");
        }
    }

    public void sendDgWaveform(int Damage2orHealth3, boolean cleanPrevious, int A1orB2) {
        if (!isConnected) {
            return;
        }

        if (cleanPrevious) {
            CleanFrequency(A1orB2);
        }

        if (Damage2orHealth3 == 2) {
            if (A1orB2 == 1) {
                sendMessage("msg", "pulse-A:[" + waveformMap.get("ADamage").getWaveform() + "]");
            } else if (A1orB2 == 2) {
                sendMessage("msg", "pulse-B:[" + waveformMap.get("BDamage").getWaveform() + "]");
            }
        } else if (Damage2orHealth3 == 3) {
            if (A1orB2 == 1) {
                sendMessage("msg", "pulse-A:[" + waveformMap.get("AHealing").getWaveform() + "]");
            } else if (A1orB2 == 2) {
                sendMessage("msg", "pulse-B:[" + waveformMap.get("BHealing").getWaveform() + "]");
            }
        }
    }

    public void sendDGWaveForm(String message, int A1orB2) {
        if (!isConnected) {
            return;
        }

        CleanFrequency(A1orB2);
        if (A1orB2 == 1) {
            sendMessage("msg", "pulse-A:[" + message + "]");
        } else if (A1orB2 == 2) {
            sendMessage("msg", "pulse-B:[" + message + "]");
        }
    }

    public boolean getState() {
        return isRunning;
    }

    public String getControllerId() {
        return controllerId;
    }

    public boolean getConnected() {
        WebSocket activeClient = client;
        return isConnected && activeClient != null && activeClient.isOpen();
    }
}
