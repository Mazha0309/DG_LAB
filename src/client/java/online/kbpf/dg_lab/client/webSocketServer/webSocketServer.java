package online.kbpf.dg_lab.client.webSocketServer;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import online.kbpf.dg_lab.client.entity.DGStrength;
import online.kbpf.dg_lab.client.entity.Waveform.Waveform;
import online.kbpf.dg_lab.client.entity.clientInfo;
import online.kbpf.dg_lab.protocol.DgLabV4Protocol;
import org.java_websocket.WebSocket;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshake;
import org.java_websocket.server.WebSocketServer;
import org.slf4j.Logger;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static online.kbpf.dg_lab.client.Dg_labClient.waveformMap;

public class webSocketServer extends WebSocketServer {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new Gson();
    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\d+");
    private static final long V3_HEARTBEAT_INTERVAL_MS = 60_000L;
    private static final long V4_HEARTBEAT_INTERVAL_MS = 30_000L;
    private static final long NO_DEVICE_WARNING_INTERVAL_MS = 10_000L;
    private static final long RELAY_RECONNECT_DELAY_MS = 2_000L;

    private enum ConnectionProtocol {
        NONE,
        V3,
        V4_LOCAL,
        V4_RELAY
    }

    // Stable for this Minecraft process. V4 uses the same eight-hex ID shape as
    // the official relay server, and the QR passes this value as tid.
    private final String controllerId = randomV4ClientId();
    private final AtomicLong requestSequence = new AtomicLong();
    private final Map<String, V4DeviceState> v4Devices = new LinkedHashMap<>();
    private final Object relayMonitor = new Object();

    private volatile boolean isRunning;
    private volatile boolean isConnected;
    private volatile WebSocket client;
    private volatile String appId = "";
    private volatile String activeSlotId = "";
    private volatile ConnectionProtocol protocol = ConnectionProtocol.NONE;
    private volatile clientInfo v3ClientInfo = new clientInfo();
    private volatile DGStrength dgStrength = new DGStrength();
    private volatile WebSocketClient relayClient;
    private volatile String relayControllerId = "";
    private Timer heartbeatTimer;
    private long lastNoDeviceWarning;

    public webSocketServer(InetSocketAddress address) {
        super(address);
        // Java-WebSocket uses native ping/pong frames for dead-connection cleanup.
        setConnectionLostTimeout(30);
    }

    public void ensureRelayConnected() {
        final WebSocketClient nextClient;
        synchronized (relayMonitor) {
            if (relayClient != null) {
                return;
            }
            nextClient = createRelayClient();
            relayClient = nextClient;
        }

        try {
            nextClient.connect();
        } catch (RuntimeException exception) {
            synchronized (relayMonitor) {
                if (relayClient == nextClient) {
                    relayClient = null;
                    relayMonitor.notifyAll();
                }
            }
            LOGGER.warn("Could not start the DG-LAB official relay connection", exception);
            scheduleRelayReconnect();
        }
    }

    public String awaitRelayPairingUrl(long timeoutMillis) throws InterruptedException {
        ensureRelayConnected();
        long remainingNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(timeoutMillis, 0L));
        long deadline = System.nanoTime() + remainingNanos;
        String assignedId;

        synchronized (relayMonitor) {
            while (relayControllerId.isBlank() && remainingNanos > 0L) {
                TimeUnit.NANOSECONDS.timedWait(relayMonitor, remainingNanos);
                remainingNanos = deadline - System.nanoTime();
            }
            assignedId = relayControllerId;
        }

        return assignedId.isBlank()
                ? ""
                : DgLabV4Protocol.pairingQrUrl(DgLabV4Protocol.relaySocketUrl(assignedId));
    }

    public String getRelayPairingSocketUrl() {
        String assignedId = relayControllerId;
        return assignedId.isBlank() ? "" : DgLabV4Protocol.relaySocketUrl(assignedId);
    }

    private WebSocketClient createRelayClient() {
        WebSocketClient connection = new WebSocketClient(URI.create(DgLabV4Protocol.OFFICIAL_RELAY_URL)) {
            @Override
            public void onOpen(ServerHandshake handshake) {
                handleRelayOpen(this, handshake);
            }

            @Override
            public void onMessage(String message) {
                handleRelayMessage(this, message);
            }

            @Override
            public void onClose(int code, String reason, boolean remote) {
                handleRelayClose(this, code, reason, remote);
            }

            @Override
            public void onError(Exception exception) {
                handleRelayError(this, exception);
            }
        };
        connection.setConnectionLostTimeout(30);
        return connection;
    }

    private void handleRelayOpen(WebSocketClient source, ServerHandshake handshake) {
        if (source != relayClient) {
            source.close();
            return;
        }
        LOGGER.info("Connected to the DG-LAB official V4 relay: status={}", handshake.getHttpStatus());
    }

    private void handleRelayMessage(WebSocketClient source, String message) {
        if (source != relayClient) {
            return;
        }

        final JsonObject frame;
        try {
            JsonElement parsed = JsonParser.parseString(message);
            if (!parsed.isJsonObject()) {
                throw new JsonParseException("root is not an object");
            }
            frame = parsed.getAsJsonObject();
        } catch (JsonParseException exception) {
            LOGGER.warn("Ignoring malformed JSON from the DG-LAB official relay", exception);
            return;
        }

        String type = stringValue(frame, "type");
        switch (type) {
            case "hello" -> acceptRelayControllerId(source, stringValue(frame, "clientId"));
            case "client_attached" -> handleRelayClientAttached(stringValue(frame, "clientId"));
            case "client_disconnected" -> handleRelayClientDisconnected(stringValue(frame, "clientId"));
            case "message" -> {
                String senderId = stringValue(frame, "clientId");
                JsonElement data = frame.get("data");
                if (senderId.equals(appId) && data != null && data.isJsonObject()) {
                    handleV4Payload(data.getAsJsonObject());
                } else {
                    LOGGER.debug("Ignoring DG-LAB relay message from an inactive client={}", senderId);
                }
            }
            case "error" -> LOGGER.warn("DG-LAB official relay error: code={}", stringValue(frame, "code"));
            case "heartbeat", "pong" -> {
                // The relay owns application heartbeats; native ping/pong is handled by Java-WebSocket.
            }
            case "idle_timeout" -> LOGGER.info("DG-LAB official relay pairing ID expired; reconnecting");
            default -> LOGGER.debug("Ignoring unsupported DG-LAB relay frame type={}", type);
        }
    }

    private void acceptRelayControllerId(WebSocketClient source, String assignedId) {
        if (assignedId.isBlank() || source != relayClient) {
            return;
        }
        synchronized (relayMonitor) {
            if (source != relayClient) {
                return;
            }
            relayControllerId = assignedId;
            relayMonitor.notifyAll();
        }
        LOGGER.info("DG-LAB official relay assigned controllerId={}", assignedId);
    }

    private synchronized void handleRelayClientAttached(String clientId) {
        if (clientId.isBlank()) {
            return;
        }
        if (isConnected && (protocol != ConnectionProtocol.V4_RELAY || !clientId.equals(appId))) {
            sendRelayFrame(DgLabV4Protocol.socketReject(nextRequestId()), clientId);
            LOGGER.warn("Rejected an additional DG-LAB relay client={}", clientId);
            return;
        }
        if (protocol == ConnectionProtocol.V4_RELAY && clientId.equals(appId)) {
            return;
        }

        stopHeartbeat();
        resetDeviceState();
        appId = clientId;
        protocol = ConnectionProtocol.V4_RELAY;
        isConnected = true;
        showSafetyNotice();
        LOGGER.info("DG-LAB V4 app attached through the official relay: appId={}, controllerId={}",
                appId, relayControllerId);
    }

    private synchronized void handleRelayClientDisconnected(String clientId) {
        if (protocol != ConnectionProtocol.V4_RELAY || !clientId.equals(appId)) {
            return;
        }
        LOGGER.info("DG-LAB V4 relay app disconnected: appId={}", clientId);
        clearRelayAppState();
    }

    private void handleRelayClose(WebSocketClient source, int code, String reason, boolean remote) {
        synchronized (relayMonitor) {
            if (relayClient != source) {
                return;
            }
            relayClient = null;
            relayControllerId = "";
            relayMonitor.notifyAll();
        }
        synchronized (this) {
            if (protocol == ConnectionProtocol.V4_RELAY) {
                clearRelayAppState();
            }
        }
        LOGGER.info("DG-LAB official relay closed: remote={}, code={}, reason={}",
                remote, code, reason == null || reason.isBlank() ? "-" : reason);
        scheduleRelayReconnect();
    }

    private void handleRelayError(WebSocketClient source, Exception exception) {
        if (source == relayClient) {
            LOGGER.warn("DG-LAB official relay connection error", exception);
        }
    }

    private synchronized void clearRelayAppState() {
        isConnected = false;
        appId = "";
        protocol = ConnectionProtocol.NONE;
        resetDeviceState();
    }

    private void scheduleRelayReconnect() {
        CompletableFuture.delayedExecutor(RELAY_RECONNECT_DELAY_MS, TimeUnit.MILLISECONDS)
                .execute(this::ensureRelayConnected);
    }

    @Override
    public synchronized void onOpen(WebSocket conn, ClientHandshake handshake) {
        String resource = handshake == null ? "/" : handshake.getResourceDescriptor();
        DgLabV4Protocol.TargetQuery target = DgLabV4Protocol.targetQuery(resource);

        if ((client != null && client.isOpen())
                || (isConnected && protocol == ConnectionProtocol.V4_RELAY)) {
            rejectAdditionalConnection(conn, target.present());
            return;
        }

        stopHeartbeat();
        resetDeviceState();
        client = conn;
        appId = target.present() ? randomV4ClientId() : UUID.randomUUID().toString();

        if (target.present()) {
            openV4Connection(conn, resource, target.value());
        } else {
            openV3Connection(conn, resource);
        }
    }

    private void openV4Connection(WebSocket conn, String resource, String requestedControllerId) {
        protocol = ConnectionProtocol.V4_LOCAL;
        LOGGER.info("DG-LAB V4 WebSocket opened from {}, resource={}", conn.getRemoteSocketAddress(), resource);

        if (!sendJson(conn, DgLabV4Protocol.hello(appId))) {
            conn.close(1011, "hello_failed");
            return;
        }

        if (!controllerId.equals(requestedControllerId)) {
            sendJson(conn, DgLabV4Protocol.error("controller_not_found"));
            LOGGER.warn("Rejected DG-LAB V4 connection with invalid tid={}", requestedControllerId);
            conn.close(4001, "controller_not_found");
            return;
        }

        if (!sendJson(conn, DgLabV4Protocol.controllerAttached(controllerId))) {
            conn.close(1011, "controller_attach_failed");
            return;
        }

        isConnected = true;
        showSafetyNotice();
        startHeartbeat(conn, V4_HEARTBEAT_INTERVAL_MS);
        LOGGER.info("DG-LAB V4 app attached successfully: appId={}, controllerId={}", appId, controllerId);

        // The APP sends devices.snapshot after controller_attached. Do not race
        // its slot initialization with an eager devices.get request.
    }

    private void openV3Connection(WebSocket conn, String resource) {
        protocol = ConnectionProtocol.V3;
        v3ClientInfo = createUnboundV3ClientInfo();
        LOGGER.info("DG-LAB V3 WebSocket opened from {}, resource={}", conn.getRemoteSocketAddress(), resource);

        if (!sendJson(conn, v3ClientInfo)) {
            conn.close(1011, "initial_bind_failed");
            return;
        }
        showSafetyNotice();
    }

    private void rejectAdditionalConnection(WebSocket conn, boolean v4) {
        if (v4) {
            sendJson(conn, DgLabV4Protocol.error("connection_limit"));
        } else {
            sendJson(conn, new clientInfo("error", controllerId, appId, "400"));
        }
        conn.close(1008, "already_connected");
        LOGGER.warn("Rejected an additional DG-LAB WebSocket connection from {}", conn.getRemoteSocketAddress());
    }

    @Override
    public synchronized void onClose(WebSocket conn, int code, String reason, boolean remote) {
        LOGGER.info("DG-LAB {} WebSocket closed: remote={}, code={}, reason={}, peer={}",
                protocol,
                remote,
                code,
                reason == null || reason.isBlank() ? "-" : reason,
                conn.getRemoteSocketAddress());

        if (conn.equals(client)) {
            stopHeartbeat();
            isConnected = false;
            client = null;
            appId = "";
            protocol = ConnectionProtocol.NONE;
            v3ClientInfo = new clientInfo();
            resetDeviceState();
        }
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        if (conn != client) {
            LOGGER.warn("Ignoring DG-LAB message from a non-active connection");
            return;
        }

        LOGGER.debug("DG-LAB {} received: {}", protocol, message);
        if (protocol == ConnectionProtocol.V4_LOCAL) {
            handleV4Message(conn, message);
        } else if (protocol == ConnectionProtocol.V3) {
            handleV3Message(conn, message);
        }
    }

    private void handleV3Message(WebSocket conn, String message) {
        final clientInfo incoming;
        try {
            incoming = GSON.fromJson(message, clientInfo.class);
        } catch (JsonParseException exception) {
            LOGGER.warn("Ignoring malformed DG-LAB V3 JSON", exception);
            sendJson(conn, new clientInfo("error", "", "", "403"));
            return;
        }

        if (incoming == null) {
            return;
        }

        if ("bind".equals(incoming.getType())) {
            boolean knownHandshake = "DGLAB".equals(incoming.getMessage())
                    || "targetId".equals(incoming.getMessage());
            boolean matchingIds = controllerId.equals(incoming.getClientId())
                    && appId.equals(incoming.getTargetId());

            if (knownHandshake && matchingIds) {
                completeV3Binding(conn);
            } else {
                LOGGER.warn("Rejected DG-LAB V3 bind frame: clientId={}, targetId={}, message={}",
                        incoming.getClientId(), incoming.getTargetId(), incoming.getMessage());
                sendJson(conn, new clientInfo("bind", incoming.getClientId(), incoming.getTargetId(), "401"));
            }
            return;
        }

        if ("msg".equals(incoming.getType())) {
            updateV3Strength(incoming.getMessage());
        }
    }

    private synchronized void completeV3Binding(WebSocket conn) {
        if (conn != client || !conn.isOpen()) {
            return;
        }

        boolean firstBinding = !isConnected;
        v3ClientInfo = new clientInfo("bind", controllerId, appId, "200");
        if (!sendJson(conn, v3ClientInfo)) {
            isConnected = false;
            return;
        }

        isConnected = true;
        if (firstBinding) {
            startHeartbeat(conn, V3_HEARTBEAT_INTERVAL_MS);
            LOGGER.info("DG-LAB V3 app bound successfully: appId={}, controllerId={}", appId, controllerId);
        }
    }

    private void handleV4Message(WebSocket conn, String message) {
        final JsonObject frame;
        try {
            JsonElement parsed = JsonParser.parseString(message);
            if (!parsed.isJsonObject()) {
                throw new JsonParseException("root is not an object");
            }
            frame = parsed.getAsJsonObject();
        } catch (JsonParseException exception) {
            LOGGER.warn("Ignoring malformed DG-LAB V4 JSON", exception);
            return;
        }

        String type = stringValue(frame, "type");
        if ("ping".equals(type)) {
            sendJson(conn, DgLabV4Protocol.pong(System.currentTimeMillis()));
            return;
        }
        if ("message".equals(type)) {
            JsonElement data = frame.get("data");
            if (data != null && data.isJsonObject()) {
                handleV4Payload(data.getAsJsonObject());
            } else {
                LOGGER.warn("Ignoring DG-LAB V4 message without object data");
            }
            return;
        }
        if (!"heartbeat".equals(type) && !"pong".equals(type)) {
            LOGGER.debug("Ignoring unsupported DG-LAB V4 frame type={}", type);
        }
    }

    private synchronized void handleV4Payload(JsonObject payload) {
        String payloadType = stringValue(payload, "t");
        if ("ev".equals(payloadType)) {
            handleV4Event(payload);
            return;
        }
        if (!"resp".equals(payloadType)) {
            LOGGER.debug("Ignoring unsupported DG-LAB V4 payload type={}", payloadType);
            return;
        }

        String error = stringValue(payload, "error");
        if (!error.isBlank()) {
            LOGGER.warn("DG-LAB V4 request {} failed: {}", stringValue(payload, "reqId"), error);
            return;
        }

        JsonElement result = payload.get("result");
        if (result != null && result.isJsonObject()) {
            JsonElement devices = result.getAsJsonObject().get("devices");
            if (devices != null && devices.isJsonArray()) {
                replaceV4Devices(devices.getAsJsonArray());
            }
        }
    }

    private void handleV4Event(JsonObject event) {
        String eventName = stringValue(event, "ev");
        switch (eventName) {
            case "devices.snapshot" -> {
                JsonElement devices = event.get("devices");
                replaceV4Devices(devices != null && devices.isJsonArray() ? devices.getAsJsonArray() : new JsonArray());
            }
            case "devices.patch" -> patchV4Devices(event);
            case "slots.patch" -> patchV4Slots(event);
            case "custom.action" -> LOGGER.info("DG-LAB V4 custom action={}", integerValue(event, "action", -1));
            default -> LOGGER.debug("Ignoring unsupported DG-LAB V4 event={}", eventName);
        }
    }

    private void replaceV4Devices(JsonArray devices) {
        v4Devices.clear();
        for (JsonElement element : devices) {
            if (!element.isJsonObject()) {
                continue;
            }
            V4DeviceState state = V4DeviceState.fromFullInfo(element.getAsJsonObject());
            if (state != null) {
                v4Devices.put(state.slotId, state);
            }
        }
        chooseActiveV4Device();
        LOGGER.info("DG-LAB V4 device snapshot: count={}, activeSlot={}",
                v4Devices.size(), activeSlotId.isBlank() ? "-" : activeSlotId);
        if (v4Devices.isEmpty()) {
            showStatusMessage("DG-LAB 4 已连接，但 App 尚未发现设备", 0xFFFF55);
        }
    }

    private void patchV4Devices(JsonObject event) {
        JsonElement added = event.get("added");
        if (added != null && added.isJsonArray()) {
            for (JsonElement element : added.getAsJsonArray()) {
                if (!element.isJsonObject()) {
                    continue;
                }
                V4DeviceState state = V4DeviceState.fromFullInfo(element.getAsJsonObject());
                if (state != null) {
                    v4Devices.put(state.slotId, state);
                }
            }
        }

        JsonElement removed = event.get("removed");
        if (removed != null && removed.isJsonArray()) {
            for (JsonElement element : removed.getAsJsonArray()) {
                if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
                    v4Devices.remove(element.getAsString());
                }
            }
        }
        chooseActiveV4Device();
    }

    private void patchV4Slots(JsonObject event) {
        JsonElement slots = event.get("slots");
        if (slots == null || !slots.isJsonArray()) {
            return;
        }

        for (JsonElement element : slots.getAsJsonArray()) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject patch = element.getAsJsonObject();
            String slotId = stringValue(patch, "slotId");
            V4DeviceState state = v4Devices.get(slotId);
            if (state != null) {
                state.applyPatch(patch);
            }
        }
        chooseActiveV4Device();
    }

    private void chooseActiveV4Device() {
        String previousSlotId = activeSlotId;
        V4DeviceState selected = v4Devices.values().stream()
                .min(Comparator.comparingInt(V4DeviceState::selectionRank))
                .orElse(null);
        activeSlotId = selected == null ? "" : selected.slotId;

        if (selected == null) {
            dgStrength = new DGStrength();
            return;
        }

        updateStrengthFromDevice(selected);
        if (!activeSlotId.equals(previousSlotId)) {
            LOGGER.info("DG-LAB V4 active device: slotId={}, type={}, name={}",
                    selected.slotId, selected.type, selected.name);
            showStatusMessage("DG-LAB 4 设备已连接: " + selected.name, 0x55FF55);
        }
    }

    private void updateStrengthFromDevice(V4DeviceState device) {
        dgStrength.setAStrength(integerValue(device.props, "intensityA", dgStrength.getAStrength()));
        dgStrength.setBStrength(integerValue(device.props, "intensityB", dgStrength.getBStrength()));

        int maxA = nestedInteger(device.slotState, "channelA", "intensityMax", dgStrength.getAMaxStrength());
        int maxB = nestedInteger(device.slotState, "channelB", "intensityMax", dgStrength.getBMaxStrength());
        dgStrength.setAMaxStrength(maxA > 0 ? maxA : 200);
        dgStrength.setBMaxStrength(maxB > 0 ? maxB : 200);
    }

    private synchronized void startHeartbeat(WebSocket connection, long intervalMs) {
        stopHeartbeat();
        heartbeatTimer = new Timer("DG-LAB heartbeat", true);
        heartbeatTimer.schedule(new TimerTask() {
            @Override
            public void run() {
                if (!isConnected || connection != client || !connection.isOpen()) {
                    cancel();
                    return;
                }
                if (protocol == ConnectionProtocol.V4_LOCAL) {
                    sendJson(connection, DgLabV4Protocol.heartbeat());
                } else if (protocol == ConnectionProtocol.V3) {
                    sendV3Envelope(connection, "heartbeat", "200");
                }
            }
        }, intervalMs, intervalMs);
    }

    private synchronized void stopHeartbeat() {
        if (heartbeatTimer != null) {
            heartbeatTimer.cancel();
            heartbeatTimer.purge();
            heartbeatTimer = null;
        }
    }

    private synchronized void resetDeviceState() {
        v4Devices.clear();
        activeSlotId = "";
        dgStrength = new DGStrength();
    }

    private clientInfo createUnboundV3ClientInfo() {
        return new clientInfo("bind", appId, "", "targetId");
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

    private static void showStatusMessage(String message, int color) {
        MinecraftClient minecraft = MinecraftClient.getInstance();
        minecraft.execute(() -> {
            if (minecraft.player != null) {
                minecraft.player.sendMessage(Text.literal(message).withColor(color), false);
            }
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

    private void updateV3Strength(String message) {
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
            LOGGER.warn("Ignoring invalid DG-LAB V3 strength message: {}", message);
            return;
        }

        if (numbers.size() == 1 && numbers.getFirst() == 405) {
            showMessageTooLongError();
            return;
        }
        if (numbers.size() < 4) {
            return;
        }

        dgStrength.setAStrength(numbers.get(0));
        dgStrength.setBStrength(numbers.get(1));
        dgStrength.setAMaxStrength(numbers.get(2));
        dgStrength.setBMaxStrength(numbers.get(3));
    }

    private static boolean sendJson(WebSocket connection, Object payload) {
        if (connection == null || !connection.isOpen()) {
            return false;
        }
        try {
            connection.send(GSON.toJson(payload));
            return true;
        } catch (RuntimeException exception) {
            LOGGER.warn("Failed to send DG-LAB WebSocket message", exception);
            return false;
        }
    }

    private static boolean sendRelayJson(WebSocketClient connection, Object payload) {
        if (connection == null || !connection.isOpen()) {
            return false;
        }
        try {
            connection.send(GSON.toJson(payload));
            return true;
        } catch (RuntimeException exception) {
            LOGGER.warn("Failed to send a DG-LAB official relay message", exception);
            return false;
        }
    }

    private void sendV3Envelope(WebSocket connection, String type, String message) {
        clientInfo current = v3ClientInfo;
        sendJson(connection, new clientInfo(type, current.getClientId(), current.getTargetId(), message));
    }

    private void sendV3Message(String type, String message) {
        WebSocket activeClient = client;
        if (isConnected && protocol == ConnectionProtocol.V3 && activeClient != null && activeClient.isOpen()) {
            sendV3Envelope(activeClient, type, message);
        }
    }

    private boolean sendV4Frame(JsonObject frame) {
        if (!isConnected) {
            return false;
        }
        if (protocol == ConnectionProtocol.V4_RELAY) {
            return sendRelayFrame(frame, appId);
        }

        WebSocket activeClient = client;
        return protocol == ConnectionProtocol.V4_LOCAL
                && activeClient != null
                && activeClient.isOpen()
                && sendJson(activeClient, frame);
    }

    private boolean sendRelayFrame(JsonObject frame, String targetClientId) {
        if (targetClientId == null || targetClientId.isBlank()) {
            return false;
        }
        WebSocketClient activeRelay = relayClient;
        return sendRelayJson(activeRelay, DgLabV4Protocol.relayTarget(frame, targetClientId));
    }

    private String nextRequestId() {
        return "mc-" + requestSequence.incrementAndGet();
    }

    private static String randomV4ClientId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private boolean isV4Protocol() {
        return protocol == ConnectionProtocol.V4_LOCAL || protocol == ConnectionProtocol.V4_RELAY;
    }

    private String activeV4SlotOrWarn() {
        if (!activeSlotId.isBlank()) {
            return activeSlotId;
        }

        long now = System.currentTimeMillis();
        if (now - lastNoDeviceWarning >= NO_DEVICE_WARNING_INTERVAL_MS) {
            lastNoDeviceWarning = now;
            LOGGER.warn("DG-LAB V4 command skipped because the App exposed no device slot");
            showStatusMessage("DG-LAB 4 尚未连接设备，指令未发送", 0xFF5555);
        }
        return "";
    }

    public synchronized void sendStrengthToClient(int value, int mode, int A1or2B) {
        if (!isV4Protocol()) {
            sendV3Message("msg", "strength-" + A1or2B + '+' + mode + '+' + value);
            return;
        }

        String slotId = activeV4SlotOrWarn();
        if (slotId.isBlank()) {
            return;
        }

        int channel = A1or2B == 2 ? DgLabV4Protocol.CHANNEL_B : DgLabV4Protocol.CHANNEL_A;
        int current = channel == DgLabV4Protocol.CHANNEL_A
                ? dgStrength.getAStrength()
                : dgStrength.getBStrength();
        int maximum = channel == DgLabV4Protocol.CHANNEL_A
                ? dgStrength.getAMaxStrength()
                : dgStrength.getBMaxStrength();

        int target;
        if (mode == 0) {
            target = Math.max(0, current - Math.max(value, 0));
        } else if (mode == 1) {
            target = current + Math.max(value, 0);
        } else if (mode == 2) {
            target = Math.max(value, 0);
        } else {
            LOGGER.warn("Ignoring DG-LAB strength command with invalid mode={}", mode);
            return;
        }
        if (maximum > 0) {
            target = Math.min(target, maximum);
        }

        int delta = target - current;
        if (delta == 0) {
            return;
        }

        JsonObject frame = target == 0
                ? DgLabV4Protocol.resetIntensity(nextRequestId(), slotId, channel)
                : DgLabV4Protocol.addIntensity(nextRequestId(), slotId, channel, delta);
        if (sendV4Frame(frame)) {
            if (channel == DgLabV4Protocol.CHANNEL_A) {
                dgStrength.setAStrength(target);
            } else {
                dgStrength.setBStrength(target);
            }
        }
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

    public synchronized void sendStrength() {
        if (isV4Protocol()) {
            int strengthA = dgStrength.getAStrength();
            int strengthB = dgStrength.getBStrength();
            sendAbsoluteV4Strength(DgLabV4Protocol.CHANNEL_A, strengthA);
            sendAbsoluteV4Strength(DgLabV4Protocol.CHANNEL_B, strengthB);
            return;
        }
        if (isConnected) {
            sendV3Message("msg", "strength-1+2+" + Math.min(dgStrength.getAStrength(), dgStrength.getAMaxStrength()));
            sendV3Message("msg", "strength-2+2+" + Math.min(dgStrength.getBStrength(), dgStrength.getBMaxStrength()));
        }
    }

    private void sendAbsoluteV4Strength(int channel, int value) {
        String slotId = activeV4SlotOrWarn();
        if (slotId.isBlank()) {
            return;
        }

        int target = Math.max(value, 0);
        int maximum = channel == DgLabV4Protocol.CHANNEL_A
                ? dgStrength.getAMaxStrength()
                : dgStrength.getBMaxStrength();
        if (maximum > 0) {
            target = Math.min(target, maximum);
        }

        sendV4Frame(DgLabV4Protocol.resetIntensity(nextRequestId(), slotId, channel));
        if (target > 0) {
            sendV4Frame(DgLabV4Protocol.addIntensity(nextRequestId(), slotId, channel, target));
        }
    }

    public DGStrength getStrength() {
        return dgStrength;
    }

    public synchronized void CleanFrequency(int A1orB2) {
        if (isV4Protocol()) {
            String slotId = activeV4SlotOrWarn();
            if (slotId.isBlank()) {
                return;
            }
            int channel = A1orB2 == 2 ? DgLabV4Protocol.CHANNEL_B : DgLabV4Protocol.CHANNEL_A;
            sendV4Frame(DgLabV4Protocol.clearOperations(nextRequestId(), slotId, channel));
            return;
        }

        if (A1orB2 == 1) {
            sendV3Message("msg", "clear-1");
        } else if (A1orB2 == 2) {
            sendV3Message("msg", "clear-2");
        }
    }

    public synchronized void sendDgWaveform(int Damage2orHealth3, boolean cleanPrevious, int A1orB2) {
        if (!isConnected) {
            return;
        }
        if (cleanPrevious) {
            CleanFrequency(A1orB2);
        }

        String key;
        if (Damage2orHealth3 == 2) {
            key = A1orB2 == 2 ? "BDamage" : "ADamage";
        } else if (Damage2orHealth3 == 3) {
            key = A1orB2 == 2 ? "BHealing" : "AHealing";
        } else {
            return;
        }

        Waveform waveform = waveformMap.get(key);
        if (waveform != null) {
            sendWaveform(waveform.getWaveform(), A1orB2);
        }
    }

    public synchronized void sendDGWaveForm(String message, int A1orB2) {
        if (!isConnected) {
            return;
        }
        CleanFrequency(A1orB2);
        sendWaveform(message, A1orB2);
    }

    private void sendWaveform(String waveform, int A1orB2) {
        if (!isV4Protocol()) {
            String channel = A1orB2 == 2 ? "B" : "A";
            sendV3Message("msg", "pulse-" + channel + ":[" + waveform + "]");
            return;
        }

        String slotId = activeV4SlotOrWarn();
        if (slotId.isBlank()) {
            return;
        }

        final JsonArray frames;
        try {
            frames = DgLabV4Protocol.parseWaveformFrames(waveform);
        } catch (IllegalArgumentException exception) {
            LOGGER.warn("DG-LAB waveform was not sent: {}", exception.getMessage());
            showStatusMessage("波形格式无效，未发送", 0xFF5555);
            return;
        }

        int channel = A1orB2 == 2 ? DgLabV4Protocol.CHANNEL_B : DgLabV4Protocol.CHANNEL_A;
        int durationMs = Math.max(100, frames.size() * 100);
        sendV4Frame(DgLabV4Protocol.appendPulse(
                nextRequestId(), slotId, channel, durationMs, frames));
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
        ensureRelayConnected();
    }

    public boolean getState() {
        return isRunning;
    }

    public String getControllerId() {
        return relayControllerId.isBlank() ? controllerId : relayControllerId;
    }

    public String getLocalControllerId() {
        return controllerId;
    }

    public boolean getConnected() {
        WebSocket activeClient = client;
        if (!isConnected) {
            return false;
        }
        if (protocol == ConnectionProtocol.V4_RELAY) {
            WebSocketClient activeRelay = relayClient;
            return !appId.isBlank() && activeRelay != null && activeRelay.isOpen();
        }
        return activeClient != null && activeClient.isOpen();
    }

    private static String stringValue(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            return "";
        }
        return element.getAsString();
    }

    private static int integerValue(JsonObject object, String key, int fallback) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            return fallback;
        }
        try {
            return element.getAsInt();
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static int nestedInteger(JsonObject object, String parent, String key, int fallback) {
        JsonElement parentElement = object.get(parent);
        if (parentElement == null || !parentElement.isJsonObject()) {
            return fallback;
        }
        return integerValue(parentElement.getAsJsonObject(), key, fallback);
    }

    private static Boolean booleanValue(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            return null;
        }
        return element.getAsBoolean();
    }

    private static void mergeObject(JsonObject target, JsonObject patch) {
        for (Map.Entry<String, JsonElement> entry : patch.entrySet()) {
            JsonElement current = target.get(entry.getKey());
            JsonElement value = entry.getValue();
            if (current != null && current.isJsonObject() && value.isJsonObject()) {
                mergeObject(current.getAsJsonObject(), value.getAsJsonObject());
            } else {
                target.add(entry.getKey(), value.deepCopy());
            }
        }
    }

    private static final class V4DeviceState {
        private final String slotId;
        private String name;
        private String type;
        private JsonObject props;
        private JsonObject slotState;

        private V4DeviceState(String slotId, String name, String type, JsonObject props, JsonObject slotState) {
            this.slotId = slotId;
            this.name = name.isBlank() ? slotId : name;
            this.type = type;
            this.props = props;
            this.slotState = slotState;
        }

        private static V4DeviceState fromFullInfo(JsonObject info) {
            String slotId = stringValue(info, "slotId");
            if (slotId.isBlank()) {
                return null;
            }
            JsonElement props = info.get("props");
            JsonElement slotState = info.get("slotState");
            return new V4DeviceState(
                    slotId,
                    stringValue(info, "name"),
                    stringValue(info, "type"),
                    props != null && props.isJsonObject() ? props.getAsJsonObject().deepCopy() : new JsonObject(),
                    slotState != null && slotState.isJsonObject()
                            ? slotState.getAsJsonObject().deepCopy()
                            : new JsonObject()
            );
        }

        private void applyPatch(JsonObject patch) {
            String patchedName = stringValue(patch, "name");
            String patchedType = stringValue(patch, "type");
            if (!patchedName.isBlank()) {
                name = patchedName;
            }
            if (!patchedType.isBlank()) {
                type = patchedType;
            }

            JsonElement propsPatch = patch.get("props");
            if (propsPatch != null && propsPatch.isJsonObject()) {
                mergeObject(props, propsPatch.getAsJsonObject());
            }
            JsonElement statePatch = patch.get("slotState");
            if (statePatch != null && statePatch.isJsonObject()) {
                mergeObject(slotState, statePatch.getAsJsonObject());
            }
        }

        private int selectionRank() {
            boolean connected = Boolean.TRUE.equals(booleanValue(slotState, "hasDevice"));
            boolean coyote = type.startsWith("COYOTE_");
            if (connected && coyote) {
                return 0;
            }
            if (connected) {
                return 1;
            }
            return coyote ? 2 : 3;
        }
    }
}
