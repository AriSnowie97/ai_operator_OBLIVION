package dev.aioperator.obvilion;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ObsLocalBridge — связывает клиент Minecraft с локальным OBS Studio на том же ПК.
 * Позволяет удалённому Core-серверу (Railway), серверному плагину OBLIVION и самому игроку
 * управлять записью в локальном OBS и автоматически показывать уведомление «как ачивка»
 * («ИИ Оператор OBLIVION — ● Идёт запись») прямо во время обычной игры!
 */
public class ObsLocalBridge implements WebSocket.Listener {

    private static final ObsLocalBridge INSTANCE = new ObsLocalBridge();
    private static final String OBS_URL = "ws://localhost:4455";

    private final Gson gson = new Gson();
    private final HttpClient httpClient;
    private WebSocket webSocket;
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean recording = new AtomicBoolean(false);
    private volatile long recordingStartMs = 0L;
    private final StringBuilder messageBuffer = new StringBuilder();
    private volatile String password = "";

    public void setPassword(String password) {
        this.password = password == null ? "" : password;
    }

    /** OBS WebSocket v5: base64(sha256(base64(sha256(password + salt)) + challenge)). */
    static String computeAuth(String password, String salt, String challenge) throws java.security.NoSuchAlgorithmException {
        java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
        java.util.Base64.Encoder b64 = java.util.Base64.getEncoder();
        String secret = b64.encodeToString(sha.digest((password + salt).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return b64.encodeToString(sha.digest((secret + challenge).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private ObsLocalBridge() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    public static ObsLocalBridge getInstance() {
        return INSTANCE;
    }

    public void start() {
        connect();
    }

    public void connect() {
        if (connected.get()) return;
        try {
            httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .buildAsync(URI.create(OBS_URL), this)
                    .thenAccept(ws -> this.webSocket = ws)
                    .exceptionally(t -> {
                        connected.set(false);
                        scheduleReconnect();
                        return null;
                    });
        } catch (Exception e) {
            scheduleReconnect();
        }
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        if (messageBuffer.length() + data.length() > RemoteInput.MAX_WS_MESSAGE_CHARS) {
            messageBuffer.setLength(0);
            webSocket.sendClose(1009, "message too big");
            return null;
        }
        messageBuffer.append(data);
        if (last) {
            String fullMessage = messageBuffer.toString();
            messageBuffer.setLength(0);
            handleObsMessage(fullMessage);
        }
        webSocket.request(1);
        return null;
    }

    private void handleObsMessage(String raw) {
        try {
            JsonObject json = gson.fromJson(raw, JsonObject.class);
            if (json == null || !json.has("op")) return;
            int op = json.get("op").getAsInt();

            if (op == 0) { // Hello from OBS WebSocket v5
                JsonObject d = new JsonObject();
                d.addProperty("rpcVersion", 1);
                d.addProperty("eventSubscriptions", 33); // General + Outputs

                JsonObject hello = json.getAsJsonObject("d");
                if (hello != null && hello.has("authentication") && hello.get("authentication").isJsonObject()) {
                    JsonObject auth = hello.getAsJsonObject("authentication");
                    if (password.isEmpty()) {
                        AiOperatorClient.LOGGER.warn("[OBS Bridge] OBS требует пароль: задайте obs.password в aioperator.properties");
                    } else if (auth.has("challenge") && auth.has("salt")) {
                        try {
                            d.addProperty("authentication", computeAuth(password,
                                    auth.get("salt").getAsString(), auth.get("challenge").getAsString()));
                        } catch (Exception e) {
                            AiOperatorClient.LOGGER.warn("[OBS Bridge] Ошибка аутентификации OBS: {}", e.getMessage());
                        }
                    }
                }

                JsonObject identify = new JsonObject();
                identify.addProperty("op", 1);
                identify.add("d", d);
                sendJson(identify, true);

            } else if (op == 2) { // Identified successfully
                connected.set(true);
                AiOperatorClient.LOGGER.info("[OBS Bridge] ✅ Успешно подключено к OBS Studio на порту 4455!");
                ServerPluginBridge.getInstance().sendStateUpdate();

                // Запрашиваем текущий статус записи
                JsonObject req = new JsonObject();
                req.addProperty("op", 6);
                JsonObject d = new JsonObject();
                d.addProperty("requestType", "GetRecordStatus");
                d.addProperty("requestId", "init_rec_status");
                req.add("d", d);
                sendJson(req, false);

            } else if (op == 5) { // Event
                JsonObject d = json.getAsJsonObject("d");
                if (d != null && d.has("eventType") && "RecordStateChanged".equals(d.get("eventType").getAsString())) {
                    JsonObject evtData = d.getAsJsonObject("eventData");
                    if (evtData != null && evtData.has("outputActive")) {
                        boolean active = evtData.get("outputActive").getAsBoolean();
                        boolean previous = recording.getAndSet(active);

                        if (active && !previous) {
                            recordingStartMs = System.currentTimeMillis();
                            ToastNotifier.showRecordingStarted("OBS");
                            AiOperatorClient.LOGGER.info("[OBS Bridge] 🔴 OBS начал запись.");
                        } else if (!active && previous) {
                            recordingStartMs = 0L;
                            ToastNotifier.showRecordingStopped();
                            AiOperatorClient.LOGGER.info("[OBS Bridge] ⏹ OBS остановил запись.");
                        }
                        ServerPluginBridge.getInstance().sendStateUpdate();
                    }
                }
            } else if (op == 7) { // RequestResponse
                JsonObject d = json.getAsJsonObject("d");
                if (d != null && d.has("requestId") && "init_rec_status".equals(d.get("requestId").getAsString())) {
                    JsonObject respData = d.getAsJsonObject("responseData");
                    if (respData != null && respData.has("outputActive")) {
                        boolean active = respData.get("outputActive").getAsBoolean();
                        recording.set(active);
                        recordingStartMs = active ? System.currentTimeMillis() : 0L;
                        if (active && MinecraftBridge.isPlayerInWorld()) {
                            ToastNotifier.showRecordingStarted("OBS");
                        }
                        ServerPluginBridge.getInstance().sendStateUpdate();
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    public void startRecording() {
        if (!connected.get()) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", 6);
        JsonObject d = new JsonObject();
        d.addProperty("requestType", "StartRecord");
        d.addProperty("requestId", "req_start_" + System.currentTimeMillis());
        req.add("d", d);
        sendJson(req, false);
        recording.set(true);
        if (recordingStartMs == 0L) recordingStartMs = System.currentTimeMillis();
        ToastNotifier.showRecordingStarted("OBS");
        ServerPluginBridge.getInstance().sendStateUpdate();
        AiOperatorClient.LOGGER.info("[OBS Bridge] 🔴 Отправлен запрос StartRecord в OBS Studio!");
    }

    public void stopRecording() {
        if (!connected.get()) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", 6);
        JsonObject d = new JsonObject();
        d.addProperty("requestType", "StopRecord");
        d.addProperty("requestId", "req_stop_" + System.currentTimeMillis());
        req.add("d", d);
        sendJson(req, false);
        recording.set(false);
        ToastNotifier.showRecordingStopped();
        ServerPluginBridge.getInstance().sendStateUpdate();
        AiOperatorClient.LOGGER.info("[OBS Bridge] ⏹ Отправлен запрос StopRecord в OBS Studio!");
    }

    private void sendJson(JsonObject obj, boolean force) {
        if (webSocket != null && (connected.get() || force)) {
            webSocket.sendText(gson.toJson(obj), true);
        }
    }

    private void scheduleReconnect() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(5000);
                connect();
            } catch (InterruptedException ignored) {}
        }, "obs-bridge-reconnect");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        connected.set(false);
        ServerPluginBridge.getInstance().sendStateUpdate();
        scheduleReconnect();
        return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        connected.set(false);
        scheduleReconnect();
    }

    public boolean isConnected() {
        return connected.get();
    }

    public boolean isRecording() {
        return recording.get();
    }

    public long getRecordingElapsedSec() {
        if (!recording.get() || recordingStartMs == 0L) return 0L;
        return (System.currentTimeMillis() - recordingStartMs) / 1000L;
    }
}
