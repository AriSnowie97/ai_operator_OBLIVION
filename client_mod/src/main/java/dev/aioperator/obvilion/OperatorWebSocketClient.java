package dev.aioperator.obvilion;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WebSocket-клиент для связи с ядром «ИИ Оператор OBLIVION» (Core Server).
 * Поддерживает автоматическое переключение URL, если его прислал серверный плагин OBLIVION.
 */
public class OperatorWebSocketClient implements WebSocket.Listener {

    private final OperatorConfig config;
    private final Gson gson = new Gson();
    private final HttpClient httpClient;
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean reconnecting = new AtomicBoolean(false);

    private volatile String activeCoreUrl;
    private WebSocket webSocket;
    private final CameraController cameraController;
    private final StringBuilder messageBuffer = new StringBuilder();
    private boolean discardingOversized = false;

    private long lastTelemetryMs = 0;

    public OperatorWebSocketClient(OperatorConfig config) {
        this.config = config;
        this.activeCoreUrl = config.getCoreUrl();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.cameraController = new CameraController();
    }

    /** Подключиться к Core-серверу */
    public void connect() {
        if (connected.get() || reconnecting.get()) return;

        final String url = this.activeCoreUrl;
        AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] Подключаемся к Core: {}", url);
        try {
            java.net.http.WebSocket.Builder wsBuilder = httpClient.newWebSocketBuilder()
                    .header("X-Mod-Version", AiOperatorClient.MOD_VERSION)
                    .connectTimeout(Duration.ofSeconds(5));
            // Token goes ONLY to the user-configured Core URL, never to a server-provided one.
            String wsTok = config.getToken();
            if (wsTok != null && !wsTok.isBlank() && url.equals(config.getCoreUrl())) {
                wsBuilder.header("X-Auth-Token", wsTok);
            }
            wsBuilder
                    .buildAsync(URI.create(url), this)
                    .thenAccept(ws -> {
                        this.webSocket = ws;
                    })
                    .exceptionally(t -> {
                        connected.set(false);
                        Throwable cause = (t instanceof java.util.concurrent.CompletionException && t.getCause() != null)
                                ? t.getCause() : t;
                        if (cause instanceof java.net.http.WebSocketHandshakeException whe && whe.getResponse() != null) {
                            int status = whe.getResponse().statusCode();
                            if (status == 403 || status == 401) {
                                AiOperatorClient.LOGGER.warn(
                                        "[ИИ Оператор OBLIVION] ❌ Core отклонил подключение (HTTP {}): проверь core.token в config/aioperator.properties и SECRET_TOKEN на сервере! Повтор через 5 сек...",
                                        status);
                            } else {
                                AiOperatorClient.LOGGER.warn(
                                        "[ИИ Оператор OBLIVION] ❌ Ошибка WebSocket handshake (HTTP {}). Повтор через 3 сек...",
                                        status);
                            }
                        } else {
                            AiOperatorClient.LOGGER.warn("[ИИ Оператор OBLIVION] ❌ Ошибка подключения: {}. Повтор через 3 сек...", cause.getMessage());
                        }
                        scheduleReconnect();
                        return null;
                    });
        } catch (Exception e) {
            connected.set(false);
            AiOperatorClient.LOGGER.error("[ИИ Оператор OBLIVION] Ошибка создания сокета: {}", e.getMessage());
            scheduleReconnect();
        }
    }

    /**
     * Вызывается при получении Core URL от серверного плагина AiOperatorOblivion (Zero-Config).
     */
    public synchronized void applyServerProvidedCoreUrl(String newUrl) {
        if (!config.isAutoCoreFromServer()) {
            AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] Авто-URL от сервера отключён в конфиге (core.auto_from_server=false)");
            return;
        }
        // Only TLS endpoints are accepted from a server (plain ws:// only for localhost).
        if (newUrl == null || newUrl.length() > 256
                || !(newUrl.startsWith("wss://") || newUrl.startsWith("ws://localhost") || newUrl.startsWith("ws://127.0.0.1"))) {
            AiOperatorClient.LOGGER.warn("[ИИ Оператор OBLIVION] Отклонён небезопасный Core URL от сервера");
            return;
        }
        if (newUrl.equals(this.activeCoreUrl) && connected.get()) {
            return;
        }

        AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] Серверный плагин передал адрес Core: {}", newUrl);
        this.activeCoreUrl = newUrl;

        WebSocket prev = this.webSocket;
        this.webSocket = null;
        this.connected.set(false);
        this.reconnecting.set(false);
        if (prev != null) {
            try {
                prev.sendClose(WebSocket.NORMAL_CLOSURE, "Switching to server-provided Core URL");
            } catch (Throwable ignored) {}
        }
        connect();
    }

    // ─── WebSocket Callbacks ───────────────────────────────────────────────────

    @Override
    public void onOpen(WebSocket webSocket) {
        this.webSocket = webSocket;
        connected.set(true);
        reconnecting.set(false);
        AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] ✅ Подключено к Core! Готов к работе.");

        // Приветственный пакет
        JsonObject hello = new JsonObject();
        hello.addProperty("type", "CLIENT_HELLO");
        hello.addProperty("brand", MinecraftBridge.BRAND_NAME);
        hello.addProperty("mod_version", AiOperatorClient.MOD_VERSION);
        hello.addProperty("minecraft_version", MinecraftBridge.getMinecraftVersion());
        hello.addProperty("player_name", MinecraftBridge.getPlayerName());
        hello.addProperty("has_flashback", MinecraftBridge.isFlashbackLoaded());
        sendJson(hello);

        WebSocket.Listener.super.onOpen(webSocket);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        // Cap accumulated message size (fragments are summed) so a hostile Core cannot exhaust memory
        if (discardingOversized) {
            if (last) discardingOversized = false;
            return WebSocket.Listener.super.onText(webSocket, data, last);
        }
        if (messageBuffer.length() + data.length() > RemoteInput.MAX_WS_MESSAGE_CHARS) {
            messageBuffer.setLength(0);
            discardingOversized = !last;
            AiOperatorClient.LOGGER.warn("[ИИ Оператор OBLIVION] Сообщение от Core превышает лимит {} симв. — отброшено", RemoteInput.MAX_WS_MESSAGE_CHARS);
            webSocket.sendClose(1009, "message too big");
            return WebSocket.Listener.super.onText(webSocket, data, last);
        }
        messageBuffer.append(data);
        if (last) {
            String text = messageBuffer.toString();
            messageBuffer.setLength(0);
            dispatchMessage(text);
        }
        return WebSocket.Listener.super.onText(webSocket, data, last);
    }

    private void dispatchMessage(String text) {
        try {
            JsonObject packet = gson.fromJson(text, JsonObject.class);
            if (packet == null || !packet.has("type")) return;
            String type = packet.get("type").getAsString();

            AiOperatorClient.LOGGER.debug("[ИИ Оператор OBLIVION] Получена команда: {}", type);

            switch (type) {
                case "MOVE"              -> cameraController.handleMove(packet);
                case "FLY_PATH"          -> cameraController.handleFlyPath(packet);
                case "ORBIT"             -> cameraController.handleOrbit(packet);
                case "REPLAY_ACTION"     -> handleReplayAction(packet);
                case "RETURN_TO_PLAYER"  -> cameraController.handleReturnToPlayer();
                case "SET_FOV"           -> cameraController.handleSetFov(packet);
                case "SET_SHADER"        -> cameraController.handleSetShader(packet);
                case "START_RECORDING"   -> {
                    cameraController.startRecording();
                    ObsLocalBridge.getInstance().startRecording();
                }
                case "STOP_RECORDING"    -> {
                    cameraController.stopRecording();
                    ObsLocalBridge.getInstance().stopRecording();
                }
                case "TOAST"             -> {
                    String title = RemoteInput.text(packet.has("title") ? packet.get("title").getAsString() : "", 48);
                    String subtitle = RemoteInput.text(packet.has("subtitle") ? packet.get("subtitle").getAsString() : "", 80);
                    ToastNotifier.showCustom(title.isBlank() ? MinecraftBridge.BRAND_TOAST_TITLE : title, subtitle);
                }
                case "PRESET_ANGLE"      -> {
                    String angle = packet.has("angle") ? packet.get("angle").getAsString().toLowerCase() : "back";
                    cameraController.setManualOverride(false);
                    switch (angle) {
                        case "front" -> { cameraController.setPresetFront(); ToastNotifier.showCameraMode("Ракурс: спереди"); }
                        case "side"  -> { cameraController.setPresetSide(true); ToastNotifier.showCameraMode("Ракурс: сбоку"); }
                        case "top"   -> { cameraController.setPresetTop(); ToastNotifier.showCameraMode("Ракурс: сверху"); }
                        default      -> { cameraController.setPresetBehind(); ToastNotifier.showCameraMode("Ракурс: сзади"); }
                    }
                }
                case "PAUSE_OPERATOR"    -> cameraController.setManualOverride(true);
                case "PIN_CAMERA"        -> {
                    if (cameraController.isManualOverride()) break;
                    cameraController.pinCameraAtPlayer();
                    double[] pin = cameraController.getPreviewPosition();
                    MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§a📍 Камера поставлена здесь ("
                            + Math.round(pin[0]) + ", " + Math.round(pin[1]) + ", " + Math.round(pin[2])
                            + "). §7Можете свободно передвигаться, посмотреть кадр: .cam peek");
                }
                case "PEEK_CAMERA"       -> {
                    double secD = RemoteInput.number(packet, "seconds", 1.0, 30.0);
                    cameraController.toggleOrStartPeek(Double.isNaN(secD) ? 4.0f : (float) secD);
                }
                case "AI_REPLY"          -> {
                    String reply = RemoteInput.text(packet.has("reply") ? packet.get("reply").getAsString() : "Готово!", 300);
                    String model = RemoteInput.text(packet.has("model") ? packet.get("model").getAsString() : "", 64);
                    boolean ok = !packet.has("success") || packet.get("success").getAsBoolean();
                    String modelTag = !model.isBlank() ? " §8[" + model + "]§r " : " ";
                    MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + (ok ? "§f🤖" : "§c🤖") + modelTag + reply);
                    if (ok && packet.has("actions") && packet.get("actions").isJsonArray()
                            && !packet.getAsJsonArray("actions").isEmpty()) {
                        String shortSub = reply.length() > 42 ? reply.substring(0, 39) + "..." : reply;
                        ToastNotifier.showCameraMode(shortSub);
                    }
                }
                case "EMERGENCY_STOP"    -> cameraController.handleEmergencyStop(packet);
                default -> AiOperatorClient.LOGGER.warn("[ИИ Оператор OBLIVION] Неизвестная команда: {}", type);
            }
        } catch (Exception e) {
            AiOperatorClient.LOGGER.error("[ИИ Оператор OBLIVION] Ошибка разбора пакета: {}", e.getMessage());
        }
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        if (this.webSocket == webSocket) {
            connected.set(false);
            AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] Соединение закрыто ({}): {}. Переподключение...", statusCode, reason);
            scheduleReconnect();
        }
        return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        if (this.webSocket == webSocket || this.webSocket == null) {
            connected.set(false);
            AiOperatorClient.LOGGER.warn("[ИИ Оператор OBLIVION] ❌ Ошибка соединения: {}. Переподключение через 3 сек...", error.getMessage());
            scheduleReconnect();
        }
    }

    // ─── Tick Handler ──────────────────────────────────────────────────────────

    public void onTick() {
        if (!MinecraftBridge.isPlayerInWorld()) return;

        cameraController.tick();

        long now = System.currentTimeMillis();
        long interval = Math.max(25, config.getTelemetryIntervalMs());
        if (connected.get() && (now - lastTelemetryMs) >= interval) {
            lastTelemetryMs = now;
            sendTelemetry();
        }
    }

    // ─── Telemetry ─────────────────────────────────────────────────────────────

    private void sendTelemetry() {
        try {
            JsonObject telemetry = new JsonObject();
            telemetry.addProperty("type", "TELEMETRY");

            double[] pos = cameraController.getCurrentPosition();
            float[] rot = cameraController.getCurrentRotation();
            double[] playerPos = MinecraftBridge.getPlayerPos();

            telemetry.addProperty("x", pos[0]);
            telemetry.addProperty("y", pos[1]);
            telemetry.addProperty("z", pos[2]);
            telemetry.addProperty("pitch", rot[0]);
            telemetry.addProperty("yaw", rot[1]);
            float[] playerRot = MinecraftBridge.getPlayerRot();
            telemetry.addProperty("player_x", playerPos[0]);
            telemetry.addProperty("player_y", playerPos[1]);
            telemetry.addProperty("player_z", playerPos[2]);
            telemetry.addProperty("player_pitch", playerRot[0]);
            telemetry.addProperty("player_yaw", playerRot[1]);
            telemetry.add("nearby_players", collectNearbyPlayers(playerPos));
            telemetry.addProperty("roll", 0.0f);
            telemetry.addProperty("fov", cameraController.getCameraFov());
            telemetry.addProperty("fps", MinecraftBridge.getFps());
            telemetry.addProperty("ping", 0);
            telemetry.addProperty("is_recording", ObsLocalBridge.getInstance().isRecording() || cameraController.isRecording());
            telemetry.addProperty("obs_connected", ObsLocalBridge.getInstance().isConnected());
            telemetry.addProperty("shader", cameraController.getCurrentShader());
            telemetry.addProperty("freecam_active", cameraController.isFreecamActive());
            telemetry.addProperty("server_plugin_attached", ServerPluginBridge.getInstance().isServerAttached());

            sendJson(telemetry);
        } catch (Exception e) {
            AiOperatorClient.LOGGER.debug("[ИИ Оператор OBLIVION] Ошибка телеметрии: {}", e.getMessage());
        }
    }

    private static void handleReplayAction(JsonObject packet) {
        String action = packet.has("action") ? packet.get("action").getAsString().toLowerCase() : "play";
        String target = packet.has("target") ? packet.get("target").getAsString() : "me";
        String fileQuery = packet.has("file") ? packet.get("file").getAsString() : "last";
        ReplayPlayer rp = ReplayPlayer.getInstance();
        switch (action) {
            case "stop" -> rp.stopPlayback(true, true);
            case "orbit" -> {
                CinemaTimeline.getInstance().configureOrbit(target, 5.5, 25.0, 1.8);
                if (!rp.isActive()) {
                    var f = rp.resolveReplayFile(fileQuery);
                    if (f != null) rp.startPlayback(f, false);
                }
            }
            case "path" -> {
                CinemaTimeline.getInstance().setCameraMode(CinemaTimeline.CameraMode.PATH);
                if (!rp.isActive()) {
                    var f = rp.resolveReplayFile(fileQuery);
                    if (f != null) rp.startPlayback(f, false);
                }
            }
            case "render" -> {
                var f = rp.resolveReplayFile(fileQuery);
                if (f != null) rp.startPlayback(f, true);
            }
            default -> {
                var f = rp.resolveReplayFile(fileQuery);
                if (f != null) rp.startPlayback(f, false);
            }
        }
    }

    private static JsonArray collectNearbyPlayers(double[] selfPos) {
        JsonArray arr = new JsonArray();
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.level == null || mc.player == null) return arr;
            String selfName = mc.player.getScoreboardName();
            int count = 0;
            for (var p : mc.level.players()) {
                if (count >= 12) break;
                String name = p.getScoreboardName();
                if (name == null || name.isBlank() || name.equals(selfName) || "OblivionCam".equalsIgnoreCase(name)) {
                    continue;
                }
                double dx = p.getX() - selfPos[0];
                double dy = p.getY() - selfPos[1];
                double dz = p.getZ() - selfPos[2];
                if (dx * dx + dy * dy + dz * dz <= 80.0 * 80.0) {
                    JsonObject o = new JsonObject();
                    o.addProperty("name", name);
                    o.addProperty("x", Math.round(p.getX() * 10.0) / 10.0);
                    o.addProperty("y", Math.round(p.getY() * 10.0) / 10.0);
                    o.addProperty("z", Math.round(p.getZ() * 10.0) / 10.0);
                    arr.add(o);
                    count++;
                }
            }
        } catch (Throwable ignored) {}
        return arr;
    }

    // ─── Helpers ───────────────────────────────────────────────────────────────

    private void sendJson(JsonObject obj) {
        if (webSocket != null && connected.get()) {
            webSocket.sendText(gson.toJson(obj), true);
        }
    }

    private void scheduleReconnect() {
        if (reconnecting.getAndSet(true)) return;
        Thread reconnectThread = new Thread(() -> {
            try {
                Thread.sleep(3000);
                reconnecting.set(false);
                connect();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "ai-operator-reconnect");
        reconnectThread.setDaemon(true);
        reconnectThread.start();
    }

    public boolean isConnected() {
        return connected.get();
    }

    public String getActiveCoreUrl() {
        return activeCoreUrl;
    }

    public OperatorConfig getConfig() {
        return config;
    }

    /**
     * Отправляет естественно-языковой запрос встроенному ИИ-агенту (Gemini) на Core-сервере.
     * Работает через открытый WebSocket, а при его отсутствии — через HTTP POST /api/ai/chat.
     */
    public void sendAiPrompt(String prompt) {
        if (prompt == null || prompt.isBlank()) return;

        if (webSocket != null && connected.get()) {
            JsonObject pkt = new JsonObject();
            pkt.addProperty("type", "AI_PROMPT");
            pkt.addProperty("prompt", prompt);
            pkt.addProperty("player", MinecraftBridge.getPlayerName());
            sendJson(pkt);
            return;
        }

        // HTTP fallback, если WebSocket ещё переподключается
        try {
            String baseUrl = activeCoreUrl.replaceFirst("^ws(s)?://", "http$1://").replaceFirst("/ws/client$", "");
            JsonObject bodyObj = new JsonObject();
            bodyObj.addProperty("prompt", prompt);
            bodyObj.addProperty("player", MinecraftBridge.getPlayerName());
            bodyObj.addProperty("source", "minecraft_http");

            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/ai/chat"))
                    .header("Content-Type", "application/json")
                    // Auth is required by the Core; the token goes only to the user-configured URL
                    .header("X-Auth-Token", activeCoreUrl.equals(config.getCoreUrl()) && config.getToken() != null ? config.getToken() : "")
                    .timeout(Duration.ofSeconds(25))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(gson.toJson(bodyObj)))
                    .build();

            httpClient.sendAsync(req, java.net.http.HttpResponse.BodyHandlers.ofString())
                    .thenAccept(res -> {
                        try {
                            JsonObject resp = gson.fromJson(res.body(), JsonObject.class);
                            String reply = RemoteInput.text(resp != null && resp.has("reply") ? resp.get("reply").getAsString() : "Готово!", 300);
                            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§f🤖 " + reply);
                        } catch (Exception e) {
                            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cОшибка ответа ИИ: HTTP " + res.statusCode());
                        }
                    })
                    .exceptionally(t -> {
                        MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cИИ-сервер недоступен: " + t.getMessage());
                        return null;
                    });
        } catch (Exception e) {
            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cНе удалось отправить запрос ИИ: " + e.getMessage());
        }
    }

    public void unlockEmergency() {
        try {
            String baseUrl = activeCoreUrl.replaceFirst("^ws(s)?://", "http$1://").replaceFirst("/ws/client$", "");
            String token = config.getToken();
            if (token == null || token.isBlank() || !activeCoreUrl.equals(config.getCoreUrl())) {
                MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cТокен не задан (core.token) или Core задан сервером — разблокировка недоступна");
                return;
            }
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/emergency_reset"))
                    .header("Content-Type", "application/json")
                    .header("X-Auth-Token", token)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            httpClient.sendAsync(req, java.net.http.HttpResponse.BodyHandlers.ofString())
                    .thenAccept(res -> {
                        if (res.statusCode() == 200) {
                            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§aБлокировка стоп-крана на сервере успешно снята!");
                        } else {
                            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cОшибка разблокировки: HTTP " + res.statusCode());
                        }
                    });
        } catch (Exception e) {
            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cОшибка снятия блокировки: " + e.getMessage());
        }
    }

    public CameraController getCameraController() {
        return cameraController;
    }
}
