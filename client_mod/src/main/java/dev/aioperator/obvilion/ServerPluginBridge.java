package dev.aioperator.obvilion;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.netty.buffer.ByteBuf;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ServerPluginBridge — универсальный мост между клиентским Fabric-модом
 * и серверным плагином Paper/Spigot/Purpur (AiOperatorOblivion) по каналу "oblivion:ai_operator".
 *
 * Работает без жёстких ссылок на классы Minecraft (1.21.1 – 26.2, Yarn / Intermediary / Mojang):
 * обнаруживает CustomPayload / CustomPacketPayload, PacketCodec / StreamCodec и Identifier
 * динамически из Fabric Networking API в рантайме.
 */
public class ServerPluginBridge {

    public static final String CHANNEL_NAMESPACE = "oblivion";
    public static final String CHANNEL_PATH = "ai_operator";
    public static final String CHANNEL_FULL = CHANNEL_NAMESPACE + ":" + CHANNEL_PATH;

    private static final int MAX_PAYLOAD_BYTES = 32_000;
    private static final ServerPluginBridge INSTANCE = new ServerPluginBridge();

    private final Gson gson = new Gson();
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private final AtomicBoolean serverAttached = new AtomicBoolean(false);
    private final AtomicBoolean helloSentForSession = new AtomicBoolean(false);

    private volatile String serverPluginVersion = "";
    private volatile String serverRole = "streamer";
    private volatile String serverCoreUrl = "";

    private OperatorWebSocketClient wsClient;
    private Class<?> customPayloadInterface;
    private Object payloadId;
    private Method cpnSendMethod;
    private Method cpnCanSendMethod;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ai-operator-plugin-bridge");
        t.setDaemon(true);
        return t;
    });

    /**
     * Внутренний интерфейс-обёртка, прикрепляемый к динамическому прокси CustomPayload,
     * чтобы кодек и обработчик могли доставать сырые байты без reflection-поиска полей.
     */
    public interface RawPayloadHolder {
        byte[] getRawBytes();
    }

    private ServerPluginBridge() {}

    public static ServerPluginBridge getInstance() {
        return INSTANCE;
    }

    public void register(OperatorWebSocketClient wsClient) {
        this.wsClient = wsClient;
        if (!initialized.compareAndSet(false, true)) {
            return;
        }

        try {
            setupCustomPayloadChannel();
            hookConnectionEvents();
            AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] ✅ Канал плагина '{}' зарегистрирован!", CHANNEL_FULL);
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.warn("[ИИ Оператор OBLIVION] Не удалось зарегистрировать канал плагина '{}': {}",
                    CHANNEL_FULL, t.getMessage());
        }
    }

    private void setupCustomPayloadChannel() throws Exception {
        Class<?> registryClass = Class.forName("net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry");
        // Fabric API 26.1+ переименовал playS2C()/playC2S() в clientboundPlay()/serverboundPlay()
        Object playS2C = invokeFirstStaticNoArg(registryClass, "clientboundPlay", "playS2C");
        Object playC2S = invokeFirstStaticNoArg(registryClass, "serverboundPlay", "playC2S");
        if (playS2C == null || playC2S == null) {
            throw new IllegalStateException("PayloadTypeRegistry play methods not found (clientboundPlay/playS2C)");
        }

        Method registerMethod = null;
        for (Method m : registryClass.getMethods()) {
            if (m.getName().equals("register") && m.getParameterCount() == 2) {
                registerMethod = m;
                break;
            }
        }
        if (registerMethod == null) {
            throw new IllegalStateException("PayloadTypeRegistry.register(id, codec) not found");
        }

        Class<?> payloadIdClass = registerMethod.getParameterTypes()[0];
        Class<?> codecInterface = registerMethod.getParameterTypes()[1];
        this.customPayloadInterface = payloadIdClass.getEnclosingClass();
        if (this.customPayloadInterface == null) {
            throw new IllegalStateException("Enclosing CustomPayload interface not found for " + payloadIdClass.getName());
        }

        Constructor<?> payloadIdCtor = null;
        for (Constructor<?> c : payloadIdClass.getConstructors()) {
            if (c.getParameterCount() == 1) {
                payloadIdCtor = c;
                break;
            }
        }
        if (payloadIdCtor == null) {
            throw new IllegalStateException("1-arg constructor not found on " + payloadIdClass.getName());
        }

        Class<?> identifierClass = payloadIdCtor.getParameterTypes()[0];
        Object channelId = createIdentifier(identifierClass, CHANNEL_NAMESPACE, CHANNEL_PATH);
        if (channelId == null) {
            throw new IllegalStateException("Could not create Identifier for " + CHANNEL_FULL);
        }

        this.payloadId = payloadIdCtor.newInstance(channelId);
        Object codecProxy = createCodecProxy(codecInterface);

        // Регистрируем оба направления (сервер -> клиент и клиент -> сервер)
        registerMethod.invoke(playS2C, payloadId, codecProxy);
        registerMethod.invoke(playC2S, payloadId, codecProxy);

        // Регистрируем глобальный обработчик входящих пакетов от серверного плагина
        Class<?> cpnClass = Class.forName("net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking");
        Class<?> handlerInterface = Class.forName("net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking$PlayPayloadHandler");

        Object handlerProxy = Proxy.newProxyInstance(
                handlerInterface.getClassLoader(),
                new Class<?>[]{handlerInterface},
                (proxy, method, args) -> {
                    String mName = method.getName();
                    if ("toString".equals(mName) && (args == null || args.length == 0)) return "OblivionPluginHandler";
                    if ("hashCode".equals(mName) && (args == null || args.length == 0)) return System.identityHashCode(proxy);
                    if ("equals".equals(mName) && args != null && args.length == 1) return proxy == args[0];
                    if (args != null && args.length >= 1 && args[0] instanceof RawPayloadHolder holder) {
                        handleIncomingBytes(holder.getRawBytes());
                        return null;
                    }
                    return null;
                }
        );

        cpnClass.getMethod("registerGlobalReceiver", payloadIdClass, handlerInterface)
                .invoke(null, payloadId, handlerProxy);

        // Кэшируем методы отправки C2S пакетов
        this.cpnSendMethod = cpnClass.getMethod("send", customPayloadInterface);
        this.cpnCanSendMethod = cpnClass.getMethod("canSend", payloadIdClass);
    }

    private static Object invokeFirstStaticNoArg(Class<?> cls, String... methodNames) {
        for (String name : methodNames) {
            try {
                Method m = cls.getMethod(name);
                if (Modifier.isStatic(m.getModifiers())) {
                    return m.invoke(null);
                }
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) {
                AiOperatorClient.LOGGER.debug("[PluginBridge] {}() error: {}", name, t.getMessage());
            }
        }
        return null;
    }

    private Object createIdentifier(Class<?> idClass, String namespace, String path) {
        String full = namespace + ":" + path;

        // 1. Статические методы (String, String) — Mojang, Yarn, Intermediary
        for (String methodName : new String[]{"fromNamespaceAndPath", "of", "tryBuild", "method_60655", "method_43902"}) {
            try {
                Method m = idClass.getMethod(methodName, String.class, String.class);
                if (Modifier.isStatic(m.getModifiers()) && idClass.isAssignableFrom(m.getReturnType())) {
                    Object res = m.invoke(null, namespace, path);
                    if (res != null && full.equals(res.toString())) return res;
                }
            } catch (Throwable ignored) {}
        }

        // 2. Статические методы (String) — parse / tryParse / of
        for (String methodName : new String[]{"parse", "tryParse", "of", "method_60654", "method_12829"}) {
            try {
                Method m = idClass.getMethod(methodName, String.class);
                if (Modifier.isStatic(m.getModifiers()) && idClass.isAssignableFrom(m.getReturnType())) {
                    Object res = m.invoke(null, full);
                    if (res != null && full.equals(res.toString())) return res;
                }
            } catch (Throwable ignored) {}
        }

        // 3. Универсальное сканирование любых static (String, String) -> Identifier
        for (Method m : idClass.getMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            if (!idClass.isAssignableFrom(m.getReturnType())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2 && p[0] == String.class && p[1] == String.class) {
                try {
                    Object res = m.invoke(null, namespace, path);
                    if (res != null && full.equals(res.toString())) return res;
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private Object createCodecProxy(Class<?> codecInterface) {
        return Proxy.newProxyInstance(
                codecInterface.getClassLoader(),
                new Class<?>[]{codecInterface},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("toString".equals(name) && (args == null || args.length == 0)) return "OblivionRawBytesCodec";
                    if ("hashCode".equals(name) && (args == null || args.length == 0)) return System.identityHashCode(proxy);
                    if ("equals".equals(name) && args != null && args.length == 1) return proxy == args[0];

                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }

                    // decode(ByteBuf) -> CustomPayload
                    if (args != null && args.length == 1 && args[0] instanceof ByteBuf buf) {
                        int readable = buf.readableBytes();
                        int toRead = Math.max(0, Math.min(readable, MAX_PAYLOAD_BYTES));
                        byte[] bytes = new byte[toRead];
                        if (toRead > 0) {
                            buf.readBytes(bytes);
                        }
                        if (buf.readableBytes() > 0) {
                            buf.skipBytes(buf.readableBytes());
                        }
                        return createPayloadProxy(bytes);
                    }

                    // encode(ByteBuf, CustomPayload) или (CustomPayload, ByteBuf)
                    if (args != null && args.length == 2) {
                        ByteBuf buf = null;
                        RawPayloadHolder holder = null;
                        if (args[0] instanceof ByteBuf b && args[1] instanceof RawPayloadHolder h) {
                            buf = b;
                            holder = h;
                        } else if (args[1] instanceof ByteBuf b && args[0] instanceof RawPayloadHolder h) {
                            buf = b;
                            holder = h;
                        }
                        if (buf != null && holder != null) {
                            byte[] bytes = holder.getRawBytes();
                            if (bytes != null && bytes.length > 0) {
                                buf.writeBytes(bytes);
                            }
                            return null;
                        }
                    }

                    throw new UnsupportedOperationException("Unexpected codec call: " + method);
                }
        );
    }

    private Object createPayloadProxy(byte[] data) {
        final byte[] payloadData = data != null ? data : new byte[0];
        return Proxy.newProxyInstance(
                customPayloadInterface.getClassLoader(),
                new Class<?>[]{customPayloadInterface, RawPayloadHolder.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getRawBytes".equals(name) && (args == null || args.length == 0)) {
                        return payloadData;
                    }
                    if ("toString".equals(name) && (args == null || args.length == 0)) {
                        return "OblivionPayload[" + payloadData.length + " bytes]";
                    }
                    if ("hashCode".equals(name) && (args == null || args.length == 0)) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(name) && args != null && args.length == 1) {
                        return proxy == args[0];
                    }
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    // CustomPayload.getId() / CustomPacketPayload.type() / method_56479()
                    if ((args == null || args.length == 0) && method.getReturnType().isInstance(payloadId)) {
                        return payloadId;
                    }
                    return payloadId;
                }
        );
    }

    private void hookConnectionEvents() {
        try {
            Class<?> eventsClass = Class.forName("net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents");

            // JOIN event
            Object joinEvent = eventsClass.getField("JOIN").get(null);
            Class<?> joinListenerCls = Class.forName("net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents$Join");
            Object joinProxy = Proxy.newProxyInstance(
                    joinListenerCls.getClassLoader(),
                    new Class<?>[]{joinListenerCls},
                    (proxy, method, args) -> {
                        if ("toString".equals(method.getName())) return "OblivionJoinListener";
                        if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                        if ("equals".equals(method.getName()) && args != null && args.length == 1) return proxy == args[0];
                        onServerJoin();
                        return null;
                    }
            );
            joinEvent.getClass().getMethod("register", Object.class).invoke(joinEvent, joinProxy);

            // DISCONNECT event
            Object disconnectEvent = eventsClass.getField("DISCONNECT").get(null);
            Class<?> disconnectListenerCls = Class.forName("net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents$Disconnect");
            Object disconnectProxy = Proxy.newProxyInstance(
                    disconnectListenerCls.getClassLoader(),
                    new Class<?>[]{disconnectListenerCls},
                    (proxy, method, args) -> {
                        if ("toString".equals(method.getName())) return "OblivionDisconnectListener";
                        if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                        if ("equals".equals(method.getName()) && args != null && args.length == 1) return proxy == args[0];
                        onServerDisconnect();
                        return null;
                    }
            );
            disconnectEvent.getClass().getMethod("register", Object.class).invoke(disconnectEvent, disconnectProxy);
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.debug("[PluginBridge] Connection events hook fallback: {}", t.getMessage());
        }
    }

    private void onServerJoin() {
        serverAttached.set(false);
        helloSentForSession.set(false);
        serverPluginVersion = "";

        // Через 1.5 сек (и повторно через 4 сек — на случай прокси Velocity/Bungee) отправляем HELLO
        for (long delayMs : new long[]{1500L, 4000L}) {
            scheduler.schedule(() -> {
                if (!serverAttached.get() && canSendToServer()) {
                    sendHello();
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void onServerDisconnect() {
        serverAttached.set(false);
        helloSentForSession.set(false);
        serverPluginVersion = "";
    }

    // ─── Обработка пакетов от серверного плагина (S2C) ─────────────────────────

    private void handleIncomingBytes(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) return;
        String rawJson = new String(rawBytes, StandardCharsets.UTF_8);

        MinecraftBridge.execute(() -> {
            try {
                JsonObject pkt = gson.fromJson(rawJson, JsonObject.class);
                if (pkt == null || !pkt.has("type")) return;
                String type = pkt.get("type").getAsString();

                switch (type) {
                    case "WELCOME"       -> handleWelcome(pkt);
                    case "TOAST"         -> handleToast(pkt);
                    case "SET_RECORDING" -> {
                        if (allowed(c -> c.isAllowServerRecording(), type)) handleSetRecording(pkt);
                    }
                    case "CAMERA_CMD"    -> {
                        if (allowed(c -> c.isAllowServerCameraCommands(), type)) handleCameraCommand(pkt);
                    }
                    case "AI_PROMPT"     -> {
                        if (allowed(c -> c.isAllowServerAiPrompt(), type)) handleAiPrompt(pkt);
                    }
                    case "PING"          -> sendStateUpdate();
                    default -> AiOperatorClient.LOGGER.debug("[PluginBridge] Неизвестный пакет от плагина: {}", type);
                }
            } catch (Throwable e) {
                AiOperatorClient.LOGGER.warn("[PluginBridge] Ошибка разбора пакета от плагина: {}", e.getMessage());
            }
        });
    }

    private void handleAiPrompt(JsonObject pkt) {
        String prompt = RemoteInput.text(getString(pkt, "prompt", ""), 500);
        if (!prompt.isBlank() && wsClient != null) {
            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§7🤖 Обрабатываю запрос: §f" + prompt);
            wsClient.sendAiPrompt(prompt);
        }
    }

    /** Privileged server packets require an explicit opt-in in aioperator.properties. */
    private boolean allowed(java.util.function.Predicate<OperatorConfig> flag, String packetType) {
        OperatorConfig cfg = wsClient != null ? wsClient.getConfig() : null;
        if (cfg != null && flag.test(cfg)) return true;
        AiOperatorClient.LOGGER.warn("[PluginBridge] Пакет {} от сервера проигнорирован (отключено в aioperator.properties, секция server.*)", packetType);
        return false;
    }

    private void handleWelcome(JsonObject pkt) {
        serverAttached.set(true);
        serverPluginVersion = RemoteInput.text(getString(pkt, "plugin_version", "1.0.0"), 32);
        serverRole = RemoteInput.text(getString(pkt, "role", "streamer"), 32);
        String toastTitle = RemoteInput.text(getString(pkt, "toast_title", ""), 48);
        if (toastTitle.isBlank()) toastTitle = MinecraftBridge.BRAND_TOAST_TITLE;
        String toastSubtitle = RemoteInput.text(getString(pkt, "toast_subtitle", ""), 80);
        if (toastSubtitle.isBlank()) toastSubtitle = "§a✓ Подключено к серверу!";
        String pushedUrl = getString(pkt, "core_url", "");
        boolean autoPushUrl = pkt.has("auto_push_core_url") && pkt.get("auto_push_core_url").getAsBoolean();

        AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] ✅ Подключено к серверному плагину v{} (роль: {})",
                serverPluginVersion, serverRole);

        // Показываем всплывающее уведомление «как ачивка»!
        ToastNotifier.showCustom(toastTitle, toastSubtitle);

        // Автоподключение к Core-серверу OBLIVION (Zero-Config), если плагин прислал URL
        if (autoPushUrl && !pushedUrl.isBlank() && wsClient != null) {
            serverCoreUrl = pushedUrl;
            wsClient.applyServerProvidedCoreUrl(pushedUrl);
        }

        // Отвечаем серверу пакетом HELLO с версией мода и состоянием OBS
        sendHello();
    }

    private void handleToast(JsonObject pkt) {
        String title = RemoteInput.text(getString(pkt, "title", ""), 48);
        if (title.isBlank()) title = MinecraftBridge.BRAND_TOAST_TITLE;
        String subtitle = RemoteInput.text(getString(pkt, "subtitle", ""), 80);
        ToastNotifier.showCustom(title, subtitle);
    }

    private void handleSetRecording(JsonObject pkt) {
        boolean start = pkt.has("recording") && pkt.get("recording").getAsBoolean();
        if (wsClient == null) return;
        CameraController cam = wsClient.getCameraController();

        if (start) {
            cam.startRecording();
            ObsLocalBridge.getInstance().startRecording();
        } else {
            cam.stopRecording();
            ObsLocalBridge.getInstance().stopRecording();
        }
        sendStateUpdate();
    }

    private void handleCameraCommand(JsonObject pkt) {
        if (wsClient == null) return;
        CameraController cam = wsClient.getCameraController();
        String action = getString(pkt, "action", "").toLowerCase();

        switch (action) {
            case "front" -> {
                cam.setManualOverride(false);
                cam.setPresetFront();
                ToastNotifier.showCameraMode("Ракурс: спереди");
            }
            case "back" -> {
                cam.setManualOverride(false);
                cam.setPresetBehind();
                ToastNotifier.showCameraMode("Ракурс: сзади");
            }
            case "side" -> {
                cam.setManualOverride(false);
                cam.setPresetSide(true);
                ToastNotifier.showCameraMode("Ракурс: сбоку");
            }
            case "top" -> {
                cam.setManualOverride(false);
                cam.setPresetTop();
                ToastNotifier.showCameraMode("Ракурс: сверху");
            }
            case "orbit" -> {
                cam.setManualOverride(false);
                double radius = pkt.has("value") ? RemoteInput.number(pkt, "value", 1.0, 200.0) : 10.0;
                if (Double.isNaN(radius)) break;
                double[] p = MinecraftBridge.getPlayerPos();
                JsonObject orbitPkt = new JsonObject();
                JsonArray arr = new JsonArray();
                arr.add(p[0]);
                arr.add(p[1]);
                arr.add(p[2]);
                orbitPkt.add("center", arr);
                orbitPkt.addProperty("radius", radius);
                orbitPkt.addProperty("speed", 15.0);
                orbitPkt.addProperty("height", 3.5);
                cam.handleOrbit(orbitPkt);
                ToastNotifier.showCameraMode("Орбита (" + Math.round(radius) + "м)");
            }
            case "off", "pause" -> cam.setManualOverride(true);
            case "on", "resume" -> cam.setManualOverride(false);
            case "stop" -> {
                cam.handleEmergencyStop(new JsonObject());
                wsClient.unlockEmergency();
            }
            case "peek" -> {
                double secD = RemoteInput.number(pkt, "value", 1.0, 30.0);
                cam.toggleOrStartPeek(Double.isNaN(secD) ? 4.0f : (float) secD);
            }
            case "hud" -> CameraPreviewHud.getInstance().toggle();
            case "set" -> {
                cam.pinCameraAtPlayer();
                ToastNotifier.showCameraMode("Точка камеры установлена");
            }
            case "fov" -> {
                if (pkt.has("value")) {
                    double fovD = RemoteInput.number(pkt, "value", 30, 110);
                    if (Double.isNaN(fovD)) return;
                    int fov = (int) fovD;
                    MinecraftBridge.setFov(fov);
                    ToastNotifier.showCameraMode("FOV: " + fov + "°");
                }
            }
            default -> AiOperatorClient.LOGGER.debug("[PluginBridge] Неизвестная camera action: {}", action);
        }
        sendStateUpdate();
    }

    // ─── Отправка пакетов на серверный плагин (C2S) ────────────────────────────

    public void sendHello() {
        helloSentForSession.set(true);
        JsonObject hello = new JsonObject();
        hello.addProperty("type", "HELLO");
        hello.addProperty("mod_id", AiOperatorClient.MOD_ID);
        hello.addProperty("mod_version", AiOperatorClient.MOD_VERSION);
        hello.addProperty("brand", MinecraftBridge.BRAND_NAME);
        hello.addProperty("mc_version", MinecraftBridge.getMinecraftVersion());
        hello.addProperty("has_flashback", MinecraftBridge.isFlashbackLoaded());
        hello.addProperty("obs_connected", ObsLocalBridge.getInstance().isConnected());
        boolean rec = ObsLocalBridge.getInstance().isRecording()
                || (wsClient != null && wsClient.getCameraController().isRecording());
        hello.addProperty("is_recording", rec);
        hello.addProperty("freecam_active", wsClient != null && wsClient.getCameraController().isFreecamActive());
        sendToServer(hello);
    }

    public void sendStateUpdate() {
        if (!serverAttached.get() && !canSendToServer()) return;
        JsonObject state = new JsonObject();
        state.addProperty("type", "STATE_UPDATE");
        state.addProperty("obs_connected", ObsLocalBridge.getInstance().isConnected());
        boolean rec = ObsLocalBridge.getInstance().isRecording()
                || (wsClient != null && wsClient.getCameraController().isRecording());
        state.addProperty("is_recording", rec);
        state.addProperty("freecam_active", wsClient != null && wsClient.getCameraController().isFreecamActive());
        state.addProperty("manual_override", wsClient != null && wsClient.getCameraController().isManualOverride());
        sendToServer(state);
    }

    public boolean canSendToServer() {
        if (cpnCanSendMethod == null || payloadId == null || !MinecraftBridge.isPlayerInWorld()) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(cpnCanSendMethod.invoke(null, payloadId));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void sendToServer(JsonObject json) {
        if (cpnSendMethod == null || payloadId == null || !MinecraftBridge.isPlayerInWorld()) return;

        MinecraftBridge.execute(() -> {
            try {
                if (!canSendToServer()) return;
                byte[] bytes = gson.toJson(json).getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MAX_PAYLOAD_BYTES) return;
                Object payload = createPayloadProxy(bytes);
                cpnSendMethod.invoke(null, payload);
            } catch (Throwable t) {
                AiOperatorClient.LOGGER.debug("[PluginBridge] Ошибка отправки C2S пакета: {}", t.getMessage());
            }
        });
    }

    private static String getString(JsonObject obj, String key, String def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsString();
        } catch (Exception e) {
            return def;
        }
    }

    // ─── Геттеры статуса ───────────────────────────────────────────────────────

    public boolean isServerAttached()     { return serverAttached.get(); }
    public String getServerPluginVersion(){ return serverPluginVersion; }
    public String getServerRole()         { return serverRole; }
    public String getServerCoreUrl()      { return serverCoreUrl; }
}
