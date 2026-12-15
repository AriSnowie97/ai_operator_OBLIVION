package dev.aioperator.obvilion;

import com.google.common.collect.ImmutableMultimap;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.Varint21FrameDecoder;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.CommonPacketTypes;
import net.minecraft.network.protocol.configuration.ClientboundFinishConfigurationPacket;
import net.minecraft.network.protocol.configuration.ConfigurationPacketTypes;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.login.ClientboundLoginFinishedPacket;
import net.minecraft.network.protocol.login.LoginPacketTypes;
import net.minecraft.network.protocol.login.LoginProtocols;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.Team;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * ReplayPlayer — локальный Loopback Netty-сервер воспроизведения повторов (.aiorec) для Minecraft 26.1.2.
 *
 * Архитектура:
 *  - Поднимает локальный сервер на 127.0.0.1:<случайный порт> (недоступен извне).
 *  - Клиент Minecraft подключается стандартным ConnectScreen -> работают все шейдеры Iris + Sodium + Freecam!
 *  - Проходит Handshake -> Login -> Configuration (воспроизводя записанные реестры сервера OBLIVION).
 *  - В Play быстро прокручивает мир до TYPE_START, переводит зрителя в Spectator на точку камеры,
 *    спавнит двойника игрока с его настоящим скином и проигрывает клип с поддержкой паузы, скорости
 *    и автоматической съёмки в OBS Studio (.cam render).
 */
public final class ReplayPlayer {

    private static final ReplayPlayer INSTANCE = new ReplayPlayer();
    private static final Gson GSON = new Gson();
    private static final UUID VIEWER_UUID = UUID.nameUUIDFromBytes("OblivionReplayViewer".getBytes(StandardCharsets.UTF_8));
    private static final int DOUBLE_ENTITY_ID = 0x3FFF0001;
    private static final String HIDE_NAMES_TEAM = "__aiop_hide";

    // ─── Кэш ID пакетов (динамически из протокола 26.1.2, ноль магических чисел!) ──
    private static final class ProtocolIds {
        final int loginFinished;
        final int loginHelloC2S;
        final int loginAckC2S;
        final int cfgFinishS2C;
        final int cfgFinishC2S;
        final Set<Integer> cfgBlockedS2C = new HashSet<>();

        final int playAddEntity;
        final int playPlayerInfo;
        final int playEntityPosSync;
        final int playRotateHead;
        final int playAnimate;
        final int playGameEvent;
        final int playPlayerPos;
        final int playKeepAlive;
        final Set<Integer> playBlockedS2C = new HashSet<>();

        ProtocolIds() {
            Map<PacketType<?>, Integer> lS2C = collectIds(LoginProtocols.CLIENTBOUND_TEMPLATE);
            Map<PacketType<?>, Integer> lC2S = collectIds(LoginProtocols.SERVERBOUND_TEMPLATE);
            Map<PacketType<?>, Integer> cS2C = collectIds(ConfigurationProtocols.CLIENTBOUND_TEMPLATE);
            Map<PacketType<?>, Integer> cC2S = collectIds(ConfigurationProtocols.SERVERBOUND_TEMPLATE);
            Map<PacketType<?>, Integer> gS2C = collectIds(GameProtocols.CLIENTBOUND_TEMPLATE);

            this.loginFinished = requireId(lS2C, LoginPacketTypes.CLIENTBOUND_LOGIN_FINISHED);
            this.loginHelloC2S = requireId(lC2S, LoginPacketTypes.SERVERBOUND_HELLO);
            this.loginAckC2S   = requireId(lC2S, LoginPacketTypes.SERVERBOUND_LOGIN_ACKNOWLEDGED);

            this.cfgFinishS2C  = requireId(cS2C, ConfigurationPacketTypes.CLIENTBOUND_FINISH_CONFIGURATION);
            this.cfgFinishC2S  = requireId(cC2S, ConfigurationPacketTypes.SERVERBOUND_FINISH_CONFIGURATION);

            addIfPresent(cfgBlockedS2C, cS2C, CommonPacketTypes.CLIENTBOUND_DISCONNECT);
            addIfPresent(cfgBlockedS2C, cS2C, CommonPacketTypes.CLIENTBOUND_TRANSFER);
            addIfPresent(cfgBlockedS2C, cS2C, CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE);
            addIfPresent(cfgBlockedS2C, cS2C, CommonPacketTypes.CLIENTBOUND_RESOURCE_PACK_PUSH);
            addIfPresent(cfgBlockedS2C, cS2C, CommonPacketTypes.CLIENTBOUND_RESOURCE_PACK_POP);
            addIfPresent(cfgBlockedS2C, cS2C, ConfigurationPacketTypes.CLIENTBOUND_CODE_OF_CONDUCT);

            this.playAddEntity     = requireId(gS2C, GamePacketTypes.CLIENTBOUND_ADD_ENTITY);
            this.playPlayerInfo    = requireId(gS2C, GamePacketTypes.CLIENTBOUND_PLAYER_INFO_UPDATE);
            this.playEntityPosSync = requireId(gS2C, GamePacketTypes.CLIENTBOUND_ENTITY_POSITION_SYNC);
            this.playRotateHead    = requireId(gS2C, GamePacketTypes.CLIENTBOUND_ROTATE_HEAD);
            this.playAnimate       = requireId(gS2C, GamePacketTypes.CLIENTBOUND_ANIMATE);
            this.playGameEvent     = requireId(gS2C, GamePacketTypes.CLIENTBOUND_GAME_EVENT);
            this.playPlayerPos     = requireId(gS2C, GamePacketTypes.CLIENTBOUND_PLAYER_POSITION);
            this.playKeepAlive     = requireId(gS2C, CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE);

            addIfPresent(playBlockedS2C, gS2C, CommonPacketTypes.CLIENTBOUND_DISCONNECT);
            addIfPresent(playBlockedS2C, gS2C, CommonPacketTypes.CLIENTBOUND_TRANSFER);
            addIfPresent(playBlockedS2C, gS2C, CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE);
            addIfPresent(playBlockedS2C, gS2C, CommonPacketTypes.CLIENTBOUND_RESOURCE_PACK_PUSH);
            addIfPresent(playBlockedS2C, gS2C, CommonPacketTypes.CLIENTBOUND_RESOURCE_PACK_POP);
            addIfPresent(playBlockedS2C, gS2C, GamePacketTypes.CLIENTBOUND_START_CONFIGURATION);
        }

        private static Map<PacketType<?>, Integer> collectIds(ProtocolInfo.DetailsProvider provider) {
            Map<PacketType<?>, Integer> map = new HashMap<>();
            provider.details().listPackets(map::put);
            return map;
        }

        private static int requireId(Map<PacketType<?>, Integer> map, PacketType<?> type) {
            Integer id = map.get(type);
            if (id == null) {
                throw new IllegalStateException("Packet ID not found for " + type);
            }
            return id;
        }

        private static void addIfPresent(Set<Integer> target, Map<PacketType<?>, Integer> map, PacketType<?> type) {
            Integer id = map.get(type);
            if (id != null) target.add(id);
        }
    }

    private static volatile ProtocolIds cachedIds;

    private static ProtocolIds ids() {
        ProtocolIds res = cachedIds;
        if (res == null) {
            res = new ProtocolIds();
            cachedIds = res;
        }
        return res;
    }

    // ─── Метаданные просканированного .aiorec ──────────────────────────────────
    public static final class ReplayMetadata {
        public final Path file;
        public final int formatVersion;
        public final String mcVersion;
        public final int clipStartMs;
        public final int clipStopMs;
        public final int lastTimeMs;
        public final boolean hasPhasePlay;
        public final GameProfile actorProfile;
        public final double[] initialCameraPos;
        public final float[] initialCameraRot;
        public final float initialCameraFov;
        public final double[] initialPlayerPos;
        public final float[] initialPlayerRot;
        public final long packetCount;

        ReplayMetadata(Path file, int formatVersion, String mcVersion,
                       int clipStartMs, int clipStopMs, int lastTimeMs, boolean hasPhasePlay,
                       GameProfile actorProfile,
                       double[] initialCameraPos, float[] initialCameraRot, float initialCameraFov,
                       double[] initialPlayerPos, float[] initialPlayerRot,
                       long packetCount) {
            this.file = file;
            this.formatVersion = formatVersion;
            this.mcVersion = mcVersion;
            this.clipStartMs = clipStartMs;
            this.clipStopMs = clipStopMs;
            this.lastTimeMs = lastTimeMs;
            this.hasPhasePlay = hasPhasePlay;
            this.actorProfile = actorProfile;
            this.initialCameraPos = initialCameraPos;
            this.initialCameraRot = initialCameraRot;
            this.initialCameraFov = initialCameraFov;
            this.initialPlayerPos = initialPlayerPos;
            this.initialPlayerRot = initialPlayerRot;
            this.packetCount = packetCount;
        }

        public int clipDurationMs() {
            int end = clipStopMs > clipStartMs ? clipStopMs : lastTimeMs;
            return Math.max(0, end - clipStartMs);
        }
    }

    // ─── Активная сессия воспроизведения ───────────────────────────────────────
    private static final class PlaybackSession {
        final ReplayMetadata meta;
        final boolean autoRenderObs;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicBoolean paused = new AtomicBoolean(false);
        final AtomicBoolean finished = new AtomicBoolean(false);
        volatile double speed = 1.0;
        volatile int currentTimeMs = 0;

        EventLoopGroup bossGroup;
        EventLoopGroup workerGroup;
        Channel serverChannel;
        volatile Channel clientChannel;
        ScheduledExecutorService keepAliveExec;
        Thread feederThread;
        int port;

        final CountDownLatch configAckLatch = new CountDownLatch(1);
        volatile boolean obsRecordingStartedByRender = false;
        volatile boolean prevHudHidden = false;
        volatile CameraType prevCameraType = null;
        volatile Integer prevFov = null;

        PlaybackSession(ReplayMetadata meta, boolean autoRenderObs) {
            this.meta = meta;
            this.autoRenderObs = autoRenderObs;
        }
    }

    private static final ScheduledExecutorService TRANSITION_EXEC = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ai-operator-replay-transition");
        t.setDaemon(true);
        return t;
    });

    private volatile PlaybackSession activeSession;
    private volatile Path lastPlayedFile;
    private volatile ServerData returnServerData;
    private volatile Integer savedPlayerFov = null; // запоминаем реальный FOV игрока ОДИН раз до входа в повтор!
    private volatile CameraType savedPlayerCameraType = null;
    private volatile boolean registered = false;
    private volatile boolean hideNametags = true; // в повторах по умолчанию убираем ники над головами (чистое кино!)

    private ReplayPlayer() {}

    public static ReplayPlayer getInstance() {
        return INSTANCE;
    }

    /** Подписка на ручной выход из повтора (ESC -> Отключиться): чисто восстанавливает FOV/HUD и возвращает на сервер. */
    public void register() {
        if (registered) return;
        registered = true;
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            PlaybackSession s = activeSession;
            if (s != null && s.running.get()) {
                // Пользователь сам нажал ESC -> Отключиться внутри повтора:
                // аккуратно закрываем локальный сервер, возвращаем FOV/HUD/F5 и переподключаем на прежний сервер!
                stopPlayback(false, true);
                scheduleReconnectToPreviousServer();
            }
        });
    }

    private void scheduleReconnectToPreviousServer() {
        ServerData back = this.returnServerData;
        this.returnServerData = null;
        if (back == null || back.ip == null || back.ip.isBlank()) return;
        TRANSITION_EXEC.schedule(() -> MinecraftBridge.execute(() -> {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.level != null || activeSession != null) return;
                AiOperatorClient.LOGGER.info("[ReplayPlayer] Возвращаемся на сервер {}...", back.ip);
                ConnectScreen.startConnecting(
                        new JoinMultiplayerScreen(new TitleScreen()),
                        mc,
                        ServerAddress.parseString(back.ip),
                        back,
                        false,
                        null
                );
            } catch (Throwable t) {
                AiOperatorClient.LOGGER.warn("[ReplayPlayer] Не удалось переподключиться к {}: {}", back.ip, t.toString());
            }
        }), 1100, TimeUnit.MILLISECONDS);
    }

    // ─── Публичное API управления ──────────────────────────────────────────────

    /** Список доступных .aiorec файлов (новые сверху). */
    public List<Path> listReplays() {
        Path dir = ReplayRecorder.replayDir();
        if (!Files.isDirectory(dir)) return Collections.emptyList();
        List<Path> files = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".aiorec"))
                  .sorted(Comparator.comparingLong((Path p) -> {
                      try { return Files.getLastModifiedTime(p).toMillis(); }
                      catch (IOException e) { return 0L; }
                  }).reversed())
                  .forEach(files::add);
        } catch (IOException e) {
            AiOperatorClient.LOGGER.warn("[ReplayPlayer] Ошибка чтения папки повторов: {}", e.getMessage());
        }
        return files;
    }

    /** Находит файл по имени (или "last" / номеру из списка). */
    public Path resolveReplayFile(String query) {
        List<Path> all = listReplays();
        if (all.isEmpty()) return null;
        if (query == null || query.isBlank() || "last".equalsIgnoreCase(query) || "latest".equalsIgnoreCase(query)) {
            return all.get(0);
        }
        // По номеру (1 = самый свежий)
        try {
            int idx = Integer.parseInt(query.trim());
            if (idx >= 1 && idx <= all.size()) {
                return all.get(idx - 1);
            }
        } catch (NumberFormatException ignored) {}

        String q = query.trim().toLowerCase();
        for (Path p : all) {
            String name = p.getFileName().toString().toLowerCase();
            if (name.equals(q) || name.equals(q + ".aiorec") || name.contains(q)) {
                return p;
            }
        }
        return null;
    }

    public boolean isActive() {
        PlaybackSession s = activeSession;
        return s != null && s.running.get();
    }

    public boolean isPaused() {
        PlaybackSession s = activeSession;
        return s != null && s.paused.get();
    }

    public double getSpeed() {
        PlaybackSession s = activeSession;
        return s != null ? s.speed : 1.0;
    }

    public double getCurrentClipSec() {
        PlaybackSession s = activeSession;
        if (s == null || !s.running.get()) return 0.0;
        return Math.max(0.0, (s.currentTimeMs - s.meta.clipStartMs) / 1000.0);
    }

    public double getClipDurationSec() {
        PlaybackSession s = activeSession;
        if (s == null) return 0.0;
        return Math.max(0.1, s.meta.clipDurationMs() / 1000.0);
    }

    public String getCurrentFileName() {
        PlaybackSession s = activeSession;
        if (s != null && s.meta != null && s.meta.file != null) {
            return s.meta.file.getFileName().toString();
        }
        return lastPlayedFile != null ? lastPlayedFile.getFileName().toString() : "";
    }

    /** Список игроков, видимых сейчас в сцене повтора (для авто-облёта вокруг любого игрока!). */
    public List<String> listPlayersInScene() {
        List<String> names = new ArrayList<>();
        names.add("me");
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.level != null) {
                for (var p : mc.level.players()) {
                    String n = p.getScoreboardName();
                    if (n != null && !n.isBlank() && !"OblivionCam".equalsIgnoreCase(n) && !names.contains(n)) {
                        names.add(n);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return names;
    }

    /** Захватывает текущую позицию камеры зрителя (глаза + углы + FOV) как Keyframe для Catmull-Rom пролёта. */
    public CinemaTimeline.Keyframe captureCurrentViewerKeyframe(Double explicitTimeSec) {
        if (!MinecraftBridge.isPlayerInWorld()) return null;
        double[] pos = MinecraftBridge.getPlayerPos();
        float[] rot = MinecraftBridge.getPlayerRot();
        int fov = MinecraftBridge.getFov();
        double t = explicitTimeSec != null ? explicitTimeSec : getCurrentClipSec();
        return CinemaTimeline.getInstance().addKeyframe(t, pos[0], pos[1] + 1.62, pos[2], rot[0], rot[1], fov);
    }

    /** Находит живые координаты выбранного игрока ("me" = наш двойник, либо любой другой игрок в кадре!). */
    private double[] resolveTargetPlayerPos(String targetName) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.level == null) return null;

            String q = targetName != null ? targetName.trim() : "me";
            if (q.isEmpty() || "me".equalsIgnoreCase(q) || "self".equalsIgnoreCase(q)) {
                var ent = mc.level.getEntity(DOUBLE_ENTITY_ID);
                if (ent != null) {
                    return new double[]{ent.getX(), ent.getY(), ent.getZ()};
                }
                PlaybackSession s = activeSession;
                if (s != null && s.meta != null && s.meta.initialPlayerPos != null) {
                    return s.meta.initialPlayerPos;
                }
                return null;
            }

            // Поиск по точному имени, затем по части имени (без учёта регистра)
            for (var p : mc.level.players()) {
                String n = p.getScoreboardName();
                if (n != null && n.equalsIgnoreCase(q)) {
                    return new double[]{p.getX(), p.getY(), p.getZ()};
                }
            }
            String lower = q.toLowerCase();
            for (var p : mc.level.players()) {
                String n = p.getScoreboardName();
                if (n != null && !"OblivionCam".equalsIgnoreCase(n) && n.toLowerCase().contains(lower)) {
                    return new double[]{p.getX(), p.getY(), p.getZ()};
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public String getStatusLine() {
        PlaybackSession s = activeSession;
        if (s == null || !s.running.get()) return "";
        int relSec = Math.max(0, (s.currentTimeMs - s.meta.clipStartMs) / 1000);
        int totSec = Math.max(1, s.meta.clipDurationMs() / 1000);
        String icon = s.paused.get() ? "⏸" : (s.autoRenderObs ? "🎬" : "▶");
        return String.format("%s %02d:%02d/%02d:%02d (%.2gx)", icon, relSec / 60, relSec % 60, totSec / 60, totSec % 60, s.speed);
    }

    public boolean togglePause() {
        PlaybackSession s = activeSession;
        if (s == null) return false;
        boolean nowPaused = !s.paused.get();
        s.paused.set(nowPaused);
        EmotecraftBridge.setEntityEmotePaused(DOUBLE_ENTITY_ID, nowPaused);
        ToastNotifier.showCameraMode(nowPaused ? "Повтор на паузе" : "Повтор продолжен");
        return nowPaused;
    }

    public void setSpeed(double newSpeed) {
        PlaybackSession s = activeSession;
        if (s == null) return;
        double clamped = Math.max(0.1, Math.min(4.0, newSpeed));
        s.speed = clamped;
        ToastNotifier.showCameraMode(String.format("Скорость повтора: %.2gx", clamped));
    }

    public boolean isHideNametags() {
        return hideNametags;
    }

    public boolean setHideNametags(boolean hide) {
        this.hideNametags = hide;
        PlaybackSession s = activeSession;
        if (s != null && s.running.get()) {
            applyNametagVisibility(s);
        }
        return this.hideNametags;
    }

    public boolean toggleHideNametags() {
        return setHideNametags(!this.hideNametags);
    }

    private void applyNametagVisibility(PlaybackSession s) {
        final boolean hide = this.hideNametags;
        final String actorName = (s != null && s.meta != null && s.meta.actorProfile != null)
                ? s.meta.actorProfile.name()
                : null;
        MinecraftBridge.execute(() -> {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.level == null) return;
                Scoreboard sb = mc.level.getScoreboard();
                PlayerTeam team = sb.getPlayerTeam(HIDE_NAMES_TEAM);
                if (!hide) {
                    if (team != null) {
                        sb.removePlayerTeam(team);
                    }
                    return;
                }
                if (team == null) {
                    team = sb.addPlayerTeam(HIDE_NAMES_TEAM);
                }
                team.setNameTagVisibility(Team.Visibility.NEVER);
                if (actorName != null && !actorName.isBlank()) {
                    sb.addPlayerToTeam(actorName, team);
                }
                for (var p : mc.level.players()) {
                    String name = p.getScoreboardName();
                    if (name != null && !name.isBlank()) {
                        sb.addPlayerToTeam(name, team);
                    }
                }
            } catch (Throwable ignored) {}
        });
    }

    public void restart() {
        Path file = lastPlayedFile;
        if (file != null && Files.exists(file)) {
            startPlayback(file, false);
        }
    }

    /** Запускает воспроизведение .aiorec (autoRenderObs=true для .cam render с автозаписью в OBS). */
    public void startPlayback(Path file, boolean autoRenderObs) {
        stopPlayback(false, false);

        if (file == null || !Files.exists(file)) {
            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cФайл повтора не найден!");
            return;
        }

        // 1. Сканируем метаданные в фоновом потоке, поднимаем локальный сервер и подключаем клиент
        Thread launcher = new Thread(() -> {
            try {
                ReplayMetadata meta = scanMetadata(file);
                if (meta.packetCount == 0) {
                    MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cВ файле повтора нет сетевых пакетов.");
                    return;
                }

                PlaybackSession session = startLoopbackServer(meta, autoRenderObs);
                this.activeSession = session;
                this.lastPlayedFile = file;

                AiOperatorClient.LOGGER.info("[ReplayPlayer] Локальный сервер запущен на 127.0.0.1:{} для {} ({} пакетов, {} сек)",
                        session.port, file.getFileName(), meta.packetCount, meta.clipDurationMs() / 1000);

                // Подключаем клиент Minecraft через стандартный ConnectScreen!
                MinecraftBridge.execute(() -> {
                    try {
                        Minecraft mc = Minecraft.getInstance();
                        // Запоминаем реальный сервер (OBLIVION) и реальный FOV / F5 игрока ОДИН раз до входа в повтор!
                        ServerData currentSrv = mc.getCurrentServer();
                        if (currentSrv != null && currentSrv.ip != null && !currentSrv.ip.startsWith("127.0.0.1:")) {
                            this.returnServerData = currentSrv;
                        }
                        if (this.savedPlayerFov == null && mc.options != null) {
                            this.savedPlayerFov = mc.options.fov().get();
                        }
                        if (this.savedPlayerCameraType == null && mc.options != null) {
                            this.savedPlayerCameraType = mc.options.getCameraType();
                        }
                        boolean hadLevel = mc.level != null;
                        if (hadLevel) {
                            // keepResourcePacks = true -> СОХРАНЯЕМ серверный ресурс-пак OBLIVION (никаких розово-чёрных текстур и битых префиксов!)
                            mc.disconnect(new TitleScreen(), true);
                        }
                        Runnable doConnect = () -> MinecraftBridge.execute(() -> {
                            try {
                                Minecraft m = Minecraft.getInstance();
                                if (m == null || activeSession != session) return;
                                ServerAddress addr = new ServerAddress("127.0.0.1", session.port);
                                ServerData data = new ServerData(
                                        "ИИ Оператор OBLIVION (Replay)",
                                        "127.0.0.1:" + session.port,
                                        ServerData.Type.OTHER
                                );
                                ConnectScreen.startConnecting(new TitleScreen(), m, addr, data, false, null);
                            } catch (Throwable t) {
                                AiOperatorClient.LOGGER.error("[ReplayPlayer] Ошибка подключения к локальному реплею: {}", t.toString());
                                stopPlayback(false, false);
                            }
                        });
                        if (hadLevel) {
                            // Даём 350 мс на чистое завершение disconnect / Xaero / voicechat / ресурс-паков
                            TRANSITION_EXEC.schedule(doConnect, 350, TimeUnit.MILLISECONDS);
                        } else {
                            doConnect.run();
                        }
                    } catch (Throwable t) {
                        AiOperatorClient.LOGGER.error("[ReplayPlayer] Ошибка подключения к локальному реплею: {}", t.toString());
                        stopPlayback(false, false);
                    }
                });
            } catch (Throwable t) {
                AiOperatorClient.LOGGER.error("[ReplayPlayer] Не удалось открыть повтор {}: {}", file.getFileName(), t.toString());
                MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cОшибка открытия повтора: " + t.getMessage());
            }
        }, "ai-operator-replay-launcher");
        launcher.setDaemon(true);
        launcher.start();
    }

    public void stopPlayback(boolean disconnectClient) {
        stopPlayback(disconnectClient, true);
    }

    public void stopPlayback(boolean disconnectClient, boolean reconnectPrevious) {
        PlaybackSession s = activeSession;
        activeSession = null;
        if (s == null) return;

        s.running.set(false);
        s.configAckLatch.countDown();

        final boolean wasRenderObs = s.obsRecordingStartedByRender;
        final boolean restoreHudFlag = s.prevHudHidden;
        if (s.obsRecordingStartedByRender) {
            s.obsRecordingStartedByRender = false;
            ObsLocalBridge.getInstance().stopRecording();
        }
        CinemaOverlayHud.closeRenderOverlayIfOpen();

        // Берём реальный сохранённый FOV и F5 игрока (при выходе из повтора очищаем; при restart сохраняем!)
        final CameraType restoreCam = disconnectClient
                ? (this.savedPlayerCameraType != null ? this.savedPlayerCameraType : s.prevCameraType)
                : null;
        final Integer restoreFov = disconnectClient
                ? (this.savedPlayerFov != null ? this.savedPlayerFov : s.prevFov)
                : null;
        if (disconnectClient) {
            this.savedPlayerCameraType = null;
            this.savedPlayerFov = null;
        }
        s.prevCameraType = null;
        s.prevFov = null;

        if (s.keepAliveExec != null) {
            s.keepAliveExec.shutdownNow();
        }
        if (s.feederThread != null) {
            s.feederThread.interrupt();
        }
        try {
            if (s.clientChannel != null) s.clientChannel.close();
        } catch (Throwable ignored) {}
        try {
            if (s.serverChannel != null) s.serverChannel.close();
        } catch (Throwable ignored) {}
        if (s.workerGroup != null) s.workerGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        if (s.bossGroup != null) s.bossGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);

        if (disconnectClient) {
            MinecraftBridge.execute(() -> {
                try {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc == null) return;
                    // Восстанавливаем FOV, F5 и HUD СИНХРОННО ДО mc.disconnect(), иначе mc.dropAllTasks() отменит отложенную задачу!
                    if (mc.options != null) {
                        if (wasRenderObs) {
                            mc.options.hideGui = restoreHudFlag;
                        }
                        if (restoreCam != null) {
                            mc.options.setCameraType(restoreCam);
                        }
                        if (restoreFov != null) {
                            mc.options.fov().set(Math.max(30, Math.min(110, restoreFov)));
                            AiOperatorClient.LOGGER.info("[ReplayPlayer] Восстановлен FOV игрока → {}°", restoreFov);
                        }
                    }
                    if (mc.level != null) {
                        // При возврате на OBLIVION держим ресурс-пак загруженным (reconnectPrevious = true), чтобы не перезагружать лишний раз!
                        mc.disconnect(new TitleScreen(), reconnectPrevious);
                    } else {
                        mc.setScreen(new TitleScreen());
                    }
                    if (reconnectPrevious) {
                        scheduleReconnectToPreviousServer();
                    }
                } catch (Throwable t) {
                    AiOperatorClient.LOGGER.warn("[ReplayPlayer] Ошибка при выходе из повтора: {}", t.toString());
                }
            });
        } else if (reconnectPrevious && (wasRenderObs || this.savedPlayerFov != null || this.savedPlayerCameraType != null)) {
            // Ручной выход (ESC -> Отключиться): тоже гарантированно возвращаем настройки игрока
            final Integer fallbackFov = this.savedPlayerFov;
            final CameraType fallbackCam = this.savedPlayerCameraType;
            this.savedPlayerFov = null;
            this.savedPlayerCameraType = null;
            MinecraftBridge.execute(() -> {
                try {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc != null && mc.options != null) {
                        if (wasRenderObs) mc.options.hideGui = restoreHudFlag;
                        if (fallbackCam != null) mc.options.setCameraType(fallbackCam);
                        if (fallbackFov != null) {
                            mc.options.fov().set(Math.max(30, Math.min(110, fallbackFov)));
                            AiOperatorClient.LOGGER.info("[ReplayPlayer] Восстановлен FOV игрока → {}°", fallbackFov);
                        }
                    }
                } catch (Throwable ignored) {}
            });
        }
        AiOperatorClient.LOGGER.info("[ReplayPlayer] Воспроизведение повтора остановлено.");
    }

    // ─── Чтение и сканирование .aiorec (поддержка v2 plain и v3 GZIP) ──────────

    public static DataInputStream openReplayStream(Path file) throws IOException {
        BufferedInputStream bis = new BufferedInputStream(Files.newInputStream(file), 65536);
        bis.mark(4);
        int b1 = bis.read();
        int b2 = bis.read();
        bis.reset();

        InputStream stream = (b1 == 0x1F && b2 == 0x8B)
                ? new BufferedInputStream(new GZIPInputStream(bis, 65536), 65536)
                : bis;
        return new DataInputStream(stream);
    }

    public static ReplayMetadata scanMetadata(Path file) throws IOException {
        try (DataInputStream in = openReplayStream(file)) {
            byte[] magicBytes = new byte[ReplayRecorder.MAGIC.length()];
            in.readFully(magicBytes);
            String magic = new String(magicBytes, StandardCharsets.US_ASCII);
            if (!ReplayRecorder.MAGIC.equals(magic)) {
                throw new IOException("Неверный формат файла повтора (ожидался AIOREPLAY)");
            }

            int version = in.readInt();
            String mcVer = in.readUTF();

            int clipStartMs = -1;
            int clipStopMs = -1;
            int lastTimeMs = 0;
            boolean hasPhasePlay = false;
            long packets = 0;

            GameProfile actorProfile = null;
            double[] camPos = null;
            float[] camRot = null;
            float camFov = -1f;
            double[] firstPlayerPos = null;
            float[] firstPlayerRot = null;

            while (true) {
                int rawType = in.read();
                if (rawType < 0) break;
                byte type = (byte) rawType;
                int timeMs;
                int len;
                try {
                    timeMs = in.readInt();
                    len = in.readInt();
                } catch (EOFException eof) {
                    break;
                }
                if (len < 0 || len > 32 * 1024 * 1024) break;
                lastTimeMs = timeMs;

                if (type == ReplayRecorder.TYPE_PACKET) {
                    skipExact(in, len);
                    packets++;
                } else {
                    byte[] data = new byte[len];
                    try {
                        in.readFully(data);
                    } catch (EOFException eof) {
                        break;
                    }
                    switch (type) {
                        case ReplayRecorder.TYPE_START -> {
                            if (clipStartMs < 0) clipStartMs = timeMs;
                        }
                        case ReplayRecorder.TYPE_STOP -> clipStopMs = timeMs;
                        case ReplayRecorder.TYPE_PHASE_PLAY -> hasPhasePlay = true;
                        case ReplayRecorder.TYPE_META -> {
                            actorProfile = parseProfileFromMeta(data);
                            float metaFov = parseFovFromMeta(data);
                            if (camFov <= 0f && metaFov > 0f) camFov = metaFov;
                        }
                        case ReplayRecorder.TYPE_CAMERA -> {
                            if (camPos == null && data.length >= 32) {
                                ByteBuffer bb = ByteBuffer.wrap(data);
                                camPos = new double[]{bb.getDouble(), bb.getDouble(), bb.getDouble()};
                                camRot = new float[]{bb.getFloat(), bb.getFloat()};
                                if (data.length >= 36) {
                                    float f = bb.getFloat();
                                    if (Float.isFinite(f) && f >= 30f && f <= 110f) camFov = f;
                                }
                            }
                        }
                        case ReplayRecorder.TYPE_PLAYER -> {
                            if (firstPlayerPos == null && data.length >= 32) {
                                ByteBuffer bb = ByteBuffer.wrap(data);
                                firstPlayerPos = new double[]{bb.getDouble(), bb.getDouble(), bb.getDouble()};
                                firstPlayerRot = new float[]{bb.getFloat(), bb.getFloat()};
                            }
                        }
                        default -> {}
                    }
                }
            }

            if (clipStartMs < 0) clipStartMs = 0;
            if (clipStopMs < 0) clipStopMs = lastTimeMs;
            if (actorProfile == null) {
                actorProfile = fallbackCurrentProfile();
            }

            return new ReplayMetadata(
                    file, version, mcVer,
                    clipStartMs, clipStopMs, lastTimeMs, hasPhasePlay,
                    actorProfile, camPos, camRot, camFov, firstPlayerPos, firstPlayerRot,
                    packets
            );
        }
    }

    private static void skipExact(DataInputStream in, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) throw new EOFException();
                remaining--;
            } else {
                remaining -= skipped;
            }
        }
    }

    private static float parseFovFromMeta(byte[] utf8) {
        try {
            JsonObject obj = GSON.fromJson(new String(utf8, StandardCharsets.UTF_8), JsonObject.class);
            if (obj != null && obj.has("camera_fov")) {
                float f = obj.get("camera_fov").getAsFloat();
                if (Float.isFinite(f) && f >= 30f && f <= 110f) return f;
            }
        } catch (Throwable ignored) {}
        return -1f;
    }

    private static GameProfile parseProfileFromMeta(byte[] utf8) {
        try {
            JsonObject obj = GSON.fromJson(new String(utf8, StandardCharsets.UTF_8), JsonObject.class);
            UUID uuid = obj.has("uuid") ? UUID.fromString(obj.get("uuid").getAsString()) : UUID.randomUUID();
            String name = obj.has("name") ? obj.get("name").getAsString() : "Player";
            if (name.length() > 16) name = name.substring(0, 16);

            PropertyMap props = PropertyMap.EMPTY;
            if (obj.has("skin_value")) {
                String val = obj.get("skin_value").getAsString();
                if (isValidSkinTexture(val)) {
                    String sig = obj.has("skin_signature") ? obj.get("skin_signature").getAsString() : null;
                    Property prop = (sig != null && !sig.isEmpty())
                            ? new Property("textures", val, sig)
                            : new Property("textures", val);
                    props = new PropertyMap(ImmutableMultimap.of("textures", prop));
                }
            }
            return new GameProfile(uuid, name, props);
        } catch (Throwable t) {
            return fallbackCurrentProfile();
        }
    }

    private static GameProfile fallbackCurrentProfile() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getGameProfile() != null) {
                GameProfile cur = mc.getGameProfile();
                if (!VIEWER_UUID.equals(cur.id())) {
                    return cur;
                }
            }
        } catch (Throwable ignored) {}
        return new GameProfile(UUID.randomUUID(), "Player", PropertyMap.EMPTY);
    }

    // ─── Локальный Netty Loopback-сервер (127.0.0.1:0) ─────────────────────────

    PlaybackSession startLoopbackServer(ReplayMetadata meta, boolean autoRenderObs) throws InterruptedException {
        PlaybackSession session = new PlaybackSession(meta, autoRenderObs);
        session.bossGroup = new NioEventLoopGroup(1);
        session.workerGroup = new NioEventLoopGroup(1);

        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(session.bossGroup, session.workerGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast("splitter", new Varint21FrameDecoder(null))
                                .addLast("prepender", new Varint21LengthFieldPrepender())
                                .addLast("replay_server", new ReplayChannelHandler(session));
                    }
                });

        ChannelFuture bindFuture = bootstrap.bind(InetAddress.getLoopbackAddress(), 0).sync();
        session.serverChannel = bindFuture.channel();
        session.port = ((InetSocketAddress) session.serverChannel.localAddress()).getPort();
        return session;
    }

    private enum ConnState {
        HANDSHAKE, LOGIN, CONFIGURATION, PLAY
    }

    private final class ReplayChannelHandler extends ChannelInboundHandlerAdapter {
        private final PlaybackSession session;
        private volatile ConnState state = ConnState.HANDSHAKE;

        ReplayChannelHandler(PlaybackSession session) {
            this.session = session;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            session.clientChannel = ctx.channel();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (activeSession == session) {
                stopPlayback(false);
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf buf)) return;
            try {
                int packetId = VarInt.read(buf);
                ProtocolIds pIds = ids();

                switch (state) {
                    case HANDSHAKE -> {
                        if (packetId == 0) {
                            VarInt.read(buf); // protocolVersion
                            new FriendlyByteBuf(buf).readUtf(255); // host
                            buf.readUnsignedShort(); // port
                            int intent = VarInt.read(buf);
                            if (intent == 2 || intent == 3) {
                                state = ConnState.LOGIN;
                            } else {
                                ctx.close();
                            }
                        }
                    }
                    case LOGIN -> {
                        if (packetId == pIds.loginHelloC2S) {
                            // Отправляем LoginFinished с отдельным UUID зрителя (чтобы не конфликтовать с двойником!)
                            GameProfile viewer = new GameProfile(VIEWER_UUID, "OblivionCam", PropertyMap.EMPTY);
                            ByteBuf out = ctx.alloc().buffer();
                            VarInt.write(out, pIds.loginFinished);
                            ClientboundLoginFinishedPacket.STREAM_CODEC.encode(out, new ClientboundLoginFinishedPacket(viewer));
                            ctx.writeAndFlush(out);
                        } else if (packetId == pIds.loginAckC2S) {
                            state = ConnState.CONFIGURATION;
                            startFeederThread(ctx.channel(), this);
                        }
                    }
                    case CONFIGURATION -> {
                        if (packetId == pIds.cfgFinishC2S) {
                            state = ConnState.PLAY;
                            session.configAckLatch.countDown();
                        }
                    }
                    case PLAY -> {
                        // В PLAY клиент шлёт движения наблюдателя / KeepAlive / чаты — просто принимаем и игнорируем
                    }
                }
            } catch (Throwable t) {
                AiOperatorClient.LOGGER.warn("[ReplayPlayer] Ошибка входящего пакета ({}): {}", state, t.getMessage());
            } finally {
                buf.release();
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            AiOperatorClient.LOGGER.debug("[ReplayPlayer] Соединение закрыто: {}", cause.getMessage());
            ctx.close();
        }
    }

    // ─── Поток проигрывания пакетов из .aiorec ─────────────────────────────────

    private void startFeederThread(Channel ch, ReplayChannelHandler handler) {
        PlaybackSession s = handler.session;

        // Планировщик KeepAlive (раз в 8 сек в PLAY, чтобы клиент никогда не отвалился по таймауту во время паузы!)
        s.keepAliveExec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ai-operator-replay-keepalive");
            t.setDaemon(true);
            return t;
        });
        s.keepAliveExec.scheduleAtFixedRate(() -> {
            if (s.running.get() && ch.isActive() && handler.state == ConnState.PLAY) {
                sendKeepAlive(ch);
            }
        }, 5, 8, TimeUnit.SECONDS);

        s.feederThread = new Thread(() -> runFeederLoop(s, ch, handler), "ai-operator-replay-feeder");
        s.feederThread.setDaemon(true);
        s.feederThread.start();
    }

    private void runFeederLoop(PlaybackSession s, Channel ch, ReplayChannelHandler handler) {
        ProtocolIds pIds = ids();
        boolean inPlay = false;
        boolean finishConfigSent = false;
        boolean reachedClipStart = false;
        boolean doubleSpawned = false;
        boolean prevSwinging = false;

        double[] lastPlayerPos = s.meta.initialPlayerPos;
        float[] lastPlayerRot = s.meta.initialPlayerRot;
        float lastPlayerHeadYaw = lastPlayerRot != null ? lastPlayerRot[1] : 0f;

        long prevPacketReplayMs = -1L;
        int fastForwardBatch = 0;

        try (DataInputStream in = openReplayStream(s.meta.file)) {
            // Пропускаем заголовок (уже проверен в scanMetadata)
            skipExact(in, ReplayRecorder.MAGIC.length());
            in.readInt(); // version
            in.readUTF(); // mcVersion

            while (s.running.get() && ch.isActive()) {
                int rawType = in.read();
                if (rawType < 0) break;

                byte type = (byte) rawType;
                int timeMs;
                int len;
                try {
                    timeMs = in.readInt();
                    len = in.readInt();
                } catch (EOFException eof) {
                    break;
                }
                if (len < 0 || len > 32 * 1024 * 1024) break;

                byte[] data = new byte[len];
                try {
                    in.readFully(data);
                } catch (EOFException eof) {
                    break;
                }
                s.currentTimeMs = timeMs;

                // ── Фаза CONFIGURATION ─────────────────────────────────────────
                if (!inPlay) {
                    if (type == ReplayRecorder.TYPE_PHASE_PLAY) {
                        if (!finishConfigSent) {
                            sendFinishConfiguration(ch, pIds);
                            finishConfigSent = true;
                        }
                        if (!awaitConfigAck(s, ch)) return;
                        inPlay = true;
                        continue;
                    }
                    if (type != ReplayRecorder.TYPE_PACKET || data.length == 0) {
                        continue;
                    }

                    int packetId = peekPacketId(data);
                    if (pIds.cfgBlockedS2C.contains(packetId)) {
                        continue;
                    }

                    sendRawPacket(ch, data);
                    if (packetId == pIds.cfgFinishS2C) {
                        finishConfigSent = true;
                        if (!awaitConfigAck(s, ch)) return;
                        inPlay = true;
                    }
                    continue;
                }

                // ── Фаза PLAY ──────────────────────────────────────────────────
                if (type == ReplayRecorder.TYPE_START) {
                    reachedClipStart = true;
                    prevPacketReplayMs = timeMs;
                    onClipStartReached(s, ch, pIds, lastPlayerPos, lastPlayerRot, lastPlayerHeadYaw);
                    doubleSpawned = true;
                    continue;
                }

                if (type == ReplayRecorder.TYPE_STOP) {
                    onClipEndReached(s);
                    break;
                }

                // Если в v2-файле не было TYPE_START, начинаем сразу после первых пакетов мира
                if (!reachedClipStart && s.meta.clipStartMs == 0 && timeMs >= 500) {
                    reachedClipStart = true;
                    prevPacketReplayMs = timeMs;
                    onClipStartReached(s, ch, pIds, lastPlayerPos, lastPlayerRot, lastPlayerHeadYaw);
                    doubleSpawned = true;
                }

                // Задержка по времени (только после достижения TYPE_START!)
                if (reachedClipStart) {
                    waitForReplayTime(s, ch, prevPacketReplayMs, timeMs);
                    prevPacketReplayMs = timeMs;
                } else {
                    // Быстрая прокрутка мира до TYPE_START с защитой от переполнения Netty-буфера
                    if (++fastForwardBatch >= 64) {
                        fastForwardBatch = 0;
                        Thread.sleep(2);
                    }
                }

                if (!s.running.get() || !ch.isActive()) break;

                if (type == ReplayRecorder.TYPE_PACKET && data.length > 0) {
                    int packetId = peekPacketId(data);
                    if (pIds.playBlockedS2C.contains(packetId)) {
                        continue;
                    }
                    // После старта клипа блокируем серверные телепорты зрителя, чтобы свободная камера не прыгала!
                    if (reachedClipStart && packetId == pIds.playPlayerPos) {
                        continue;
                    }
                    sendRawPacket(ch, data);
                } else if (type == ReplayRecorder.TYPE_PLAYER && data.length >= 32) {
                    ByteBuffer bb = ByteBuffer.wrap(data);
                    double px = bb.getDouble();
                    double py = bb.getDouble();
                    double pz = bb.getDouble();
                    float pitch = bb.getFloat();
                    float yaw = bb.getFloat();
                    float headYaw = data.length >= 36 ? bb.getFloat() : yaw;
                    byte flags = data.length >= 37 ? bb.get() : 0;

                    lastPlayerPos = new double[]{px, py, pz};
                    lastPlayerRot = new float[]{pitch, yaw};
                    lastPlayerHeadYaw = headYaw;

                    if (reachedClipStart) {
                        if (!doubleSpawned) {
                            spawnActorDouble(ch, pIds, s.meta.actorProfile, px, py, pz, pitch, yaw, headYaw);
                            doubleSpawned = true;
                        } else {
                            moveActorDouble(ch, pIds, px, py, pz, pitch, yaw, headYaw);
                        }
                        boolean swinging = (flags & ReplayRecorder.FLAG_SWINGING) != 0;
                        if (swinging && !prevSwinging) {
                            sendActorSwing(ch, pIds);
                        }
                        prevSwinging = swinging;
                    }
                } else if (type == ReplayRecorder.TYPE_CAMERA && data.length >= 32 && reachedClipStart) {
                    ByteBuffer bb = ByteBuffer.wrap(data);
                    double cx = bb.getDouble();
                    double cy = bb.getDouble();
                    double cz = bb.getDouble();
                    float cp = bb.getFloat();
                    float cyaw = bb.getFloat();
                    if (data.length >= 36) {
                        float cfov = bb.getFloat();
                        if (Float.isFinite(cfov) && cfov >= 30f && cfov <= 110f) {
                            int targetFov = Math.round(cfov);
                            MinecraftBridge.execute(() -> {
                                try {
                                    Minecraft mc = Minecraft.getInstance();
                                    if (mc != null && mc.options != null) {
                                        mc.options.fov().set(targetFov);
                                    }
                                } catch (Throwable ignored) {}
                            });
                        }
                    }
                    // Если активен наш CameraController, обновляем точку камеры
                    OperatorWebSocketClient ws = AiOperatorClient.getWsClient();
                    if (ws != null) {
                        ws.getCameraController().setPinnedCamera(cx, cy, cz, cp, cyaw);
                    }
                    // В режиме RECORDED при рендере двигаем камеру по записанным ключам из файла
                    if (s.autoRenderObs && CinemaTimeline.getInstance().getCameraMode() == CinemaTimeline.CameraMode.RECORDED) {
                        sendViewerTeleport(ch, pIds, cx, cy, cz, cp, cyaw);
                    }
                } else if (type == ReplayRecorder.TYPE_EMOTE && reachedClipStart) {
                    EmotecraftBridge.handleReplayEmote(DOUBLE_ENTITY_ID, data);
                }
            }

            if (s.running.get() && !s.finished.get()) {
                onClipEndReached(s);
            }

            // Держим соединение открытым после конца клипа (чтобы игрок мог осмотреться / сделать скрины / .cam play restart)
            while (s.running.get() && ch.isActive()) {
                Thread.sleep(250);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.error("[ReplayPlayer] Ошибка воспроизведения: {}", t.toString());
            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§cОшибка воспроизведения повтора: " + t.getMessage());
        }
    }

    private boolean awaitConfigAck(PlaybackSession s, Channel ch) throws InterruptedException {
        // Ждём подтверждения переключения клиента в PLAY (до 15 сек)
        return s.configAckLatch.await(15, TimeUnit.SECONDS) && s.running.get() && ch.isActive();
    }

    private void onClipStartReached(PlaybackSession s, Channel ch, ProtocolIds pIds,
                                    double[] playerPos, float[] playerRot, float headYaw) {
        // 1. Включаем Spectator (режим наблюдателя — полёт сквозь блоки, невидимость)
        sendSpectatorMode(ch, pIds);

        // 1б. Переключаем на 1-е лицо и фиксируем записанный FOV камеры (сохраняя оригинальный FOV игрока!)
        final int targetReplayFov = Math.max(30, Math.min(110,
                s.meta.initialCameraFov > 0f ? Math.round(s.meta.initialCameraFov) : AiOperatorClient.cameraFov()));
        MinecraftBridge.execute(() -> {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.options != null) {
                    if (this.savedPlayerCameraType == null) {
                        this.savedPlayerCameraType = mc.options.getCameraType();
                    }
                    s.prevCameraType = this.savedPlayerCameraType;
                    mc.options.setCameraType(CameraType.FIRST_PERSON);

                    if (this.savedPlayerFov == null) {
                        this.savedPlayerFov = mc.options.fov().get();
                    }
                    s.prevFov = this.savedPlayerFov;
                    mc.options.fov().set(targetReplayFov);
                }
            } catch (Throwable ignored) {}
        });

        // 1в. Скрываем ники над всеми игроками в кадре (чтобы не было голых ников без префиксов) + поддерживаем для новых игроков
        applyNametagVisibility(s);
        if (s.keepAliveExec != null && !s.keepAliveExec.isShutdown()) {
            s.keepAliveExec.scheduleAtFixedRate(() -> {
                if (s.running.get() && hideNametags) {
                    applyNametagVisibility(s);
                }
            }, 500, 1000, TimeUnit.MILLISECONDS);
        }

        // 2. Спавним двойника игрока с его скином
        if (playerPos != null) {
            float pitch = playerRot != null ? playerRot[0] : 0f;
            float yaw = playerRot != null ? playerRot[1] : 0f;
            spawnActorDouble(ch, pIds, s.meta.actorProfile, playerPos[0], playerPos[1], playerPos[2], pitch, yaw, headYaw);
        }

        // 3. Ставим камеру-зрителя в записанную точку TYPE_CAMERA (или чуть сзади игрока)
        double[] camPos = s.meta.initialCameraPos;
        float[] camRot = s.meta.initialCameraRot;
        if (camPos == null && playerPos != null) {
            float yaw = playerRot != null ? playerRot[1] : 0f;
            double rad = Math.toRadians(yaw);
            camPos = new double[]{
                    playerPos[0] + Math.sin(rad) * 4.0,
                    playerPos[1] + 2.2,
                    playerPos[2] - Math.cos(rad) * 4.0
            };
            camRot = new float[]{12f, yaw};
        }
        if (camPos != null) {
            final double cx = camPos[0], cy = camPos[1], cz = camPos[2];
            final float cp = camRot != null ? camRot[0] : 0f;
            final float cyaw = camRot != null ? camRot[1] : 0f;
            sendViewerTeleport(ch, pIds, cx, cy, cz, cp, cyaw);
            // Повторное подтверждение позиции через 250 мс (чтобы загрузка чанков не сбила кадр)
            if (s.keepAliveExec != null && !s.keepAliveExec.isShutdown()) {
                s.keepAliveExec.schedule(() -> {
                    if (s.running.get() && ch.isActive()) {
                        sendViewerTeleport(ch, pIds, cx, cy, cz, cp, cyaw);
                    }
                }, 250, TimeUnit.MILLISECONDS);
            }
        }

        // Защита от пустоты: если точки пути (.cam key) были поставлены в другом месте (>200 блоков от этого повтора),
        // не улетаем в пустые чанки — предупреждаем в чат и используем камеру записи!
        CinemaTimeline tlCheck = CinemaTimeline.getInstance();
        if (tlCheck.getCameraMode() == CinemaTimeline.CameraMode.PATH && !tlCheck.getKeyframes().isEmpty()) {
            double[] refPos = s.meta.initialCameraPos != null ? s.meta.initialCameraPos : playerPos;
            if (refPos != null) {
                CinemaTimeline.Keyframe firstKf = tlCheck.getKeyframes().get(0);
                double distSq = Math.pow(firstKf.x - refPos[0], 2) + Math.pow(firstKf.z - refPos[2], 2);
                if (distSq > 200.0 * 200.0) {
                    int distM = (int) Math.round(Math.sqrt(distSq));
                    tlCheck.setCameraMode(CinemaTimeline.CameraMode.RECORDED);
                    MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX
                            + "§e⚠ Точки .cam key далеко (" + distM + "м от этого повтора) — сначала запишите сцену тут (.cam rec start → stop), либо ставьте точки внутри повтора!");
                }
            }
        }

        // 3б. Запускаем 50 Гц кино-драйвер камеры (Вариант 1: Облёт любого игрока | Вариант 2: Catmull-Rom Keyframes)
        if (s.keepAliveExec != null && !s.keepAliveExec.isShutdown()) {
            final int baseFov = targetReplayFov;
            s.keepAliveExec.scheduleAtFixedRate(() -> {
                if (!s.running.get() || s.paused.get() || !ch.isActive()) return;
                CinemaTimeline tl = CinemaTimeline.getInstance();
                CinemaTimeline.CameraMode mode = tl.getCameraMode();
                if (mode != CinemaTimeline.CameraMode.ORBIT && mode != CinemaTimeline.CameraMode.PATH) {
                    return;
                }
                double clipSec = getCurrentClipSec();
                CinemaTimeline.CameraSample sample = null;
                if (mode == CinemaTimeline.CameraMode.ORBIT) {
                    double[] targetPos = resolveTargetPlayerPos(tl.getOrbitTarget());
                    if (targetPos != null) {
                        sample = tl.sampleOrbit(clipSec, targetPos, baseFov);
                    }
                } else if (mode == CinemaTimeline.CameraMode.PATH) {
                    sample = tl.samplePath(clipSec, getClipDurationSec());
                }
                if (sample != null) {
                    sendViewerTeleport(ch, pIds, sample.x, sample.y, sample.z, sample.pitch, sample.yaw);
                    if (mode == CinemaTimeline.CameraMode.PATH) {
                        final int sampleFov = sample.fov;
                        MinecraftBridge.execute(() -> {
                            try {
                                Minecraft mc = Minecraft.getInstance();
                                if (mc != null && mc.options != null) {
                                    mc.options.fov().set(sampleFov);
                                }
                            } catch (Throwable ignored) {}
                        });
                    }
                }
            }, 40, 20, TimeUnit.MILLISECONDS);
        }

        // 4. Авто-рендер в OBS (если запущено через .cam render)
        if (s.autoRenderObs) {
            MinecraftBridge.execute(() -> {
                try {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc != null && mc.options != null) {
                        s.prevHudHidden = mc.options.hideGui;
                        mc.options.hideGui = true;
                    }
                } catch (Throwable ignored) {}
            });
            CinemaOverlayHud.openRenderOverlayIfNeeded();
            ObsLocalBridge.getInstance().startRecording();
            s.obsRecordingStartedByRender = true;
            AiOperatorClient.LOGGER.info("[ReplayPlayer] 🎬 Авто-рендер клипа в OBS начат (режим: {})!",
                    CinemaTimeline.getInstance().getCameraMode());
        } else {
            ToastNotifier.showCameraMode("Повтор: " + s.meta.file.getFileName());
            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX
                    + "§a▶ Повтор запущен! §7(.cam play pause | orbit <ник> | path | key add | stop)");
        }
    }

    private void onClipEndReached(PlaybackSession s) {
        if (!s.finished.compareAndSet(false, true)) return;
        s.paused.set(true);
        EmotecraftBridge.setEntityEmotePaused(DOUBLE_ENTITY_ID, true);

        if (s.obsRecordingStartedByRender) {
            s.obsRecordingStartedByRender = false;
            ObsLocalBridge.getInstance().stopRecording();
            AiOperatorClient.LOGGER.info("[ReplayPlayer] 🎬 Рендер завершён! Остановлена запись OBS, возвращаемся на сервер...");
            // Ждём 450 мс (пока OBS допишет последний чистый кадр без HUD), возвращаем HUD/FOV и переходим обратно на сервер!
            TRANSITION_EXEC.schedule(() -> {
                CinemaOverlayHud.closeRenderOverlayIfOpen();
                restoreHud(s.prevHudHidden);
                ToastNotifier.showCustom(MinecraftBridge.BRAND_TOAST_TITLE, "§a✓ Рендер готов! Возврат на сервер...");
                stopPlayback(true, true);
            }, 450, TimeUnit.MILLISECONDS);
        } else {
            ToastNotifier.showCameraMode("Повтор завершён");
            MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX
                    + "§e⏹ Конец повтора! §7Запустить снова: §f.cam play restart §7| Выйти: §f.cam play stop");
        }
    }

    private void restoreHud(boolean prevHidden) {
        MinecraftBridge.execute(() -> {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.options != null) {
                    mc.options.hideGui = prevHidden;
                }
            } catch (Throwable ignored) {}
        });
    }

    private void waitForReplayTime(PlaybackSession s, Channel ch, long prevMs, long targetMs) throws InterruptedException {
        while (s.paused.get() && s.running.get() && ch.isActive()) {
            Thread.sleep(50);
        }
        if (prevMs < 0 || targetMs <= prevMs) return;

        long remainingReplayMs = targetMs - prevMs;
        // Ограничиваем огромные лаг-паузы в файле до 2 секунд
        if (remainingReplayMs > 2000L) remainingReplayMs = 2000L;

        while (remainingReplayMs > 0 && s.running.get() && ch.isActive()) {
            if (s.paused.get()) {
                Thread.sleep(50);
                continue;
            }
            long stepReplay = Math.min(remainingReplayMs, 40L);
            long sleepMs = Math.max(1L, Math.round(stepReplay / Math.max(0.1, s.speed)));
            Thread.sleep(sleepMs);
            remainingReplayMs -= stepReplay;
        }
    }

    // ─── Кодирование и отправка синтетических пакетов 26.1.2 ───────────────────

    private static int peekPacketId(byte[] raw) {
        ByteBuf tmp = Unpooled.wrappedBuffer(raw);
        try {
            return VarInt.read(tmp);
        } finally {
            tmp.release();
        }
    }

    private static void sendRawPacket(Channel ch, byte[] raw) {
        ByteBuf out = ch.alloc().buffer(raw.length);
        out.writeBytes(raw);
        ch.writeAndFlush(out);
    }

    private static void sendFinishConfiguration(Channel ch, ProtocolIds pIds) {
        ByteBuf out = ch.alloc().buffer();
        VarInt.write(out, pIds.cfgFinishS2C);
        ClientboundFinishConfigurationPacket.STREAM_CODEC.encode(out, ClientboundFinishConfigurationPacket.INSTANCE);
        ch.writeAndFlush(out);
    }

    private static void sendKeepAlive(Channel ch) {
        ProtocolIds pIds = ids();
        ByteBuf out = ch.alloc().buffer();
        VarInt.write(out, pIds.playKeepAlive);
        ClientboundKeepAlivePacket.STREAM_CODEC.encode(new FriendlyByteBuf(out), new ClientboundKeepAlivePacket(System.currentTimeMillis()));
        ch.writeAndFlush(out);
    }

    private static void sendSpectatorMode(Channel ch, ProtocolIds pIds) {
        ByteBuf out = ch.alloc().buffer();
        VarInt.write(out, pIds.playGameEvent);
        ClientboundGameEventPacket pkt = new ClientboundGameEventPacket(ClientboundGameEventPacket.CHANGE_GAME_MODE, (float) GameType.SPECTATOR.getId());
        ClientboundGameEventPacket.STREAM_CODEC.encode(new FriendlyByteBuf(out), pkt);
        ch.writeAndFlush(out);
    }

    private static void sendViewerTeleport(Channel ch, ProtocolIds pIds, double x, double y, double z, float pitch, float yaw) {
        // В .aiorec координата Y камеры — это уровень ГЛАЗ, а ClientboundPlayerPositionPacket задаёт уровень НОГ (+1.62 = глаза)
        double feetY = y - 1.62;
        ByteBuf out = ch.alloc().buffer();
        VarInt.write(out, pIds.playPlayerPos);
        PositionMoveRotation pmr = new PositionMoveRotation(new Vec3(x, feetY, z), Vec3.ZERO, yaw, pitch);
        ClientboundPlayerPositionPacket pkt = ClientboundPlayerPositionPacket.of(1, pmr, Collections.emptySet());
        ClientboundPlayerPositionPacket.STREAM_CODEC.encode(new FriendlyByteBuf(out), pkt);
        ch.writeAndFlush(out);
    }

    /** Отсеивает битые пустые прокси-скины (например, http://localhost:25555/yggdrasil/textures?href=). */
    private static boolean isValidSkinTexture(String base64) {
        if (base64 == null || base64.isBlank()) return false;
        try {
            String decoded = new String(java.util.Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
            if (decoded.contains("?href=\"") || decoded.contains("\"url\":\"\"")) {
                return false;
            }
            return decoded.contains("\"url\":\"http");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void spawnActorDouble(Channel ch, ProtocolIds pIds, GameProfile profile,
                                         double x, double y, double z, float pitch, float yaw, float headYaw) {
        RegistryAccess registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);

        // 1. PlayerInfoUpdate: если сервер уже прислал настоящий скин (SkinsRestorer), не перезатираем его пустым профилем!
        boolean alreadyHasServerInfo = false;
        try {
            Minecraft mc = Minecraft.getInstance();
            ClientPacketListener conn = mc != null ? mc.getConnection() : null;
            if (conn != null && conn.getPlayerInfo(profile.id()) != null) {
                alreadyHasServerInfo = true;
            }
        } catch (Throwable ignored) {}

        if (!alreadyHasServerInfo || !profile.properties().isEmpty()) {
            ByteBuf infoBuf = ch.alloc().buffer();
            VarInt.write(infoBuf, pIds.playPlayerInfo);
            RegistryFriendlyByteBuf rInfo = new RegistryFriendlyByteBuf(infoBuf, registries);
            EnumSet<ClientboundPlayerInfoUpdatePacket.Action> actions = EnumSet.of(
                    ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER,
                    ClientboundPlayerInfoUpdatePacket.Action.UPDATE_GAME_MODE,
                    ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LISTED,
                    ClientboundPlayerInfoUpdatePacket.Action.UPDATE_HAT
            );
            rInfo.writeEnumSet(actions, ClientboundPlayerInfoUpdatePacket.Action.class);
            rInfo.writeVarInt(1);
            rInfo.writeUUID(profile.id());
            rInfo.writeUtf(profile.name(), 16);
            ByteBufCodecs.GAME_PROFILE_PROPERTIES.encode(rInfo, profile.properties());
            rInfo.writeVarInt(GameType.SURVIVAL.getId());
            rInfo.writeBoolean(true);
            rInfo.writeBoolean(true);
            ch.writeAndFlush(infoBuf);
        }

        // 2. AddEntity (EntityType.PLAYER)
        ByteBuf addBuf = ch.alloc().buffer();
        VarInt.write(addBuf, pIds.playAddEntity);
        RegistryFriendlyByteBuf rAdd = new RegistryFriendlyByteBuf(addBuf, registries);
        ClientboundAddEntityPacket addPkt = new ClientboundAddEntityPacket(
                DOUBLE_ENTITY_ID, profile.id(),
                x, y, z, pitch, yaw,
                EntityType.PLAYER, 0, Vec3.ZERO, headYaw
        );
        ClientboundAddEntityPacket.STREAM_CODEC.encode(rAdd, addPkt);
        ch.writeAndFlush(addBuf);
    }

    private static void moveActorDouble(Channel ch, ProtocolIds pIds,
                                        double x, double y, double z, float pitch, float yaw, float headYaw) {
        // 1. EntityPositionSync (точное положение + поворот тела)
        ByteBuf posBuf = ch.alloc().buffer();
        VarInt.write(posBuf, pIds.playEntityPosSync);
        PositionMoveRotation pmr = new PositionMoveRotation(new Vec3(x, y, z), Vec3.ZERO, yaw, pitch);
        ClientboundEntityPositionSyncPacket posPkt = new ClientboundEntityPositionSyncPacket(DOUBLE_ENTITY_ID, pmr, true);
        ClientboundEntityPositionSyncPacket.STREAM_CODEC.encode(new FriendlyByteBuf(posBuf), posPkt);
        ch.writeAndFlush(posBuf);

        // 2. RotateHead (поворот головы: VarInt entityId + byte yHeadRot)
        ByteBuf headBuf = ch.alloc().buffer();
        VarInt.write(headBuf, pIds.playRotateHead);
        VarInt.write(headBuf, DOUBLE_ENTITY_ID);
        headBuf.writeByte((byte) Math.floor(headYaw * 256.0f / 360.0f));
        ch.writeAndFlush(headBuf);
    }

    private static void sendActorSwing(Channel ch, ProtocolIds pIds) {
        ByteBuf animBuf = ch.alloc().buffer();
        VarInt.write(animBuf, pIds.playAnimate);
        VarInt.write(animBuf, DOUBLE_ENTITY_ID);
        animBuf.writeByte(0); // SWING_MAIN_HAND
        ch.writeAndFlush(animBuf);
    }
}
