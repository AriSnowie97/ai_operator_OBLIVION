package dev.aioperator.obvilion;

import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;

/**
 * ReplayRecorder (v3) — фоновый рекордер собственных повторов (.aiorec) в стиле Flashback.
 *
 * С момента захода на сервер (фаза CONFIGURATION) копирует входящие пакеты сервера
 * во временный файл, отмечает переход в PLAY (TYPE_PHASE_PLAY) и сохраняет профиль/скин игрока
 * (TYPE_META), чтобы при воспроизведении отображать двойника игрока со стороны.
 *
 * По команде .cam rec start / stop ставятся метки TYPE_START / TYPE_STOP,
 * а готовый файл .aiorec сжимается через GZIP (в 4–6 раз компактнее) в папку aioperator-replays/.
 *
 * Формат записи внутри потока:
 *   Заголовок: "AIOREPLAY" (9 байт), int version (3), UTF mcVersion
 *   Записи:    [byte type][int timeMs][int length][byte[length] data]
 */
public final class ReplayRecorder {

    public static final String MAGIC = "AIOREPLAY";
    public static final int FORMAT_VERSION = 3;

    public static final byte TYPE_PACKET     = 1; // сырой пакет сервера (после decompress/splitter)
    public static final byte TYPE_PLAYER     = 2; // x,y,z (double), pitch,yaw,headYaw (float), flags (byte) [37 bytes]
    public static final byte TYPE_CAMERA     = 3; // x,y,z (double), pitch,yaw (float) [32 bytes]
    public static final byte TYPE_START      = 4; // .cam rec start
    public static final byte TYPE_STOP       = 5; // .cam rec stop
    public static final byte TYPE_PHASE_PLAY = 6; // переход из CONFIGURATION в PLAY
    public static final byte TYPE_META       = 7; // UTF-8 JSON с профилем и скином игрока
    public static final byte TYPE_EMOTE      = 8; // событие Emotecraft (запуск/стоп эмоции игрока)

    public static final byte FLAG_SNEAKING = 1;
    public static final byte FLAG_SPRINTING = 2;
    public static final byte FLAG_SWINGING = 4;

    private static final long MAX_BYTES = 2L * 1024 * 1024 * 1024;
    private static final String HANDLER = "aioperator_replay";

    private static volatile Session session;

    private ReplayRecorder() {}

    private static final class Session {
        final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ai-operator-replay");
            t.setDaemon(true);
            return t;
        });
        final long startMs = System.currentTimeMillis();
        Channel channel;
        Path temp;
        DataOutputStream out;
        volatile boolean marked;     // идёт .cam rec
        volatile boolean inPlay;     // перешли из CONFIGURATION в PLAY
        volatile boolean metaWritten;
        long bytes;                  // только поток writer
        long packets;                // только поток writer
        boolean broken;              // только поток writer

        void write(byte type, byte[] data) {
            int time = (int) Math.max(0L, System.currentTimeMillis() - startMs);
            writer.execute(() -> {
                if (broken) return;
                if (bytes > MAX_BYTES) {
                    broken = true;
                    AiOperatorClient.LOGGER.warn("[Replay] Достигнут лимит 2 ГБ, запись остановлена.");
                    return;
                }
                try {
                    out.writeByte(type);
                    out.writeInt(time);
                    out.writeInt(data.length);
                    out.write(data);
                    bytes += 9L + data.length;
                    if (type == TYPE_PACKET) packets++;
                } catch (IOException e) {
                    broken = true;
                    AiOperatorClient.LOGGER.error("[Replay] Ошибка записи: {}", e.getMessage());
                }
            });
        }
    }

    /** Подписка на заход на сервер (CONFIGURATION) и переход в мир (PLAY). */
    public static void register() {
        ClientConfigurationConnectionEvents.INIT.register((handler, client) -> {
            if (ReplayPlayer.getInstance().isActive()) {
                return; // не записываем повтор внутри самого плеера!
            }
            attach(handler);
        });

        ClientPlayConnectionEvents.INIT.register((handler, client) -> {
            if (ReplayPlayer.getInstance().isActive()) {
                return;
            }
            Session s = session;
            if (s != null && !s.inPlay) {
                s.inPlay = true;
                s.write(TYPE_PHASE_PLAY, new byte[0]);
                writePlayerMetadata(s);
            }
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (ReplayPlayer.getInstance().isActive()) {
                return;
            }
            Session s = session;
            if (s != null && !s.metaWritten) {
                writePlayerMetadata(s);
            }
        });
    }

    private static void writePlayerMetadata(Session s) {
        if (s.metaWritten) return;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) return;
            GameProfile profile = mc.getGameProfile();
            if (profile == null) return;

            JsonObject meta = new JsonObject();
            meta.addProperty("uuid", profile.id().toString());
            meta.addProperty("name", profile.name());
            meta.addProperty("mc_version", MinecraftBridge.getGameVersion());
            meta.addProperty("camera_fov", AiOperatorClient.cameraFov());

            Collection<Property> textures = profile.properties().get("textures");
            if (textures != null && !textures.isEmpty()) {
                Property tex = textures.iterator().next();
                if (tex.value() != null) meta.addProperty("skin_value", tex.value());
                if (tex.signature() != null) meta.addProperty("skin_signature", tex.signature());
            }

            s.metaWritten = true;
            s.write(TYPE_META, meta.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.debug("[Replay] Метаданные игрока пропущены: {}", t.getMessage());
        }
    }

    private static synchronized void attach(Object listener) {
        close(); // при переходе между серверами за прокси начинаем новую сессию
        try {
            Channel channel = findChannel(listener);
            if (channel == null) return;

            // Встаём строго перед decoder / inbound_config (после splitter и decompress)
            String before = channel.pipeline().get("decoder") != null ? "decoder" : "inbound_config";
            if (channel.pipeline().get(before) == null) {
                AiOperatorClient.LOGGER.info("[Replay] Локальный мир: повтор не пишется.");
                return;
            }

            Session s = new Session();
            Path dir = replayDir();
            Files.createDirectories(dir);
            s.temp = Files.createTempFile(dir, "session-", ".tmp");
            s.out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(s.temp), 65536));
            s.out.writeBytes(MAGIC);
            s.out.writeInt(FORMAT_VERSION);
            s.out.writeUTF(String.valueOf(MinecraftBridge.getGameVersion()));
            s.channel = channel;

            if (channel.pipeline().get(HANDLER) != null) {
                channel.pipeline().remove(HANDLER);
            }
            channel.pipeline().addBefore(before, HANDLER, new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                    if (session == s && msg instanceof ByteBuf buf) {
                        s.write(TYPE_PACKET, ByteBufUtil.getBytes(buf));
                    }
                    super.channelRead(ctx, msg);
                }
            });

            session = s;
            AiOperatorClient.LOGGER.info("[Replay] Пишем сессию v{} во временный файл {}", FORMAT_VERSION, s.temp.getFileName());
        } catch (Exception e) {
            AiOperatorClient.LOGGER.error("[Replay] Не удалось подключиться к сети: {}", e.toString());
        }
    }

    public static synchronized void start(double[] camPos, float[] camRot) {
        if (ReplayPlayer.getInstance().isActive()) {
            return; // в режиме просмотра повтора не пишем рекурсивный клип
        }
        Session s = session;
        if (s == null) {
            chat("§eПовтор не пишется: перезайдите на сервер (в одиночной игре пока не работает).");
            return;
        }
        if (s.marked) return;
        if (!s.metaWritten) writePlayerMetadata(s);
        s.marked = true;
        s.write(TYPE_START, new byte[0]);
        s.write(TYPE_CAMERA, cameraPose(camPos, camRot));
        byte[] pPose = capturePlayerPose();
        if (pPose != null) {
            s.write(TYPE_PLAYER, pPose);
        }
        // Если игрок уже делает эмоцию Emotecraft в момент старта записи — сразу фиксируем её
        byte[] activeEmote = EmotecraftBridge.captureActiveLocalEmote();
        if (activeEmote != null) {
            s.write(TYPE_EMOTE, activeEmote);
        }
    }

    /** Сохраняет запуск своей эмоции Emotecraft во время записи клипа. */
    public static void recordLocalEmoteRaw(byte[] emoteData) {
        Session s = session;
        if (s != null && s.marked && emoteData != null && emoteData.length > 0) {
            s.write(TYPE_EMOTE, emoteData);
        }
    }

    /** Сохраняет остановку своей эмоции Emotecraft во время записи клипа. */
    public static void recordLocalEmoteStop() {
        Session s = session;
        if (s != null && s.marked) {
            s.write(TYPE_EMOTE, EmotecraftBridge.encodeEmoteStop());
        }
    }

    /** Сохраняет обновлённую позицию камеры во время записи (если ИИ или игрок переставили камеру). */
    public static void recordCameraMove(double[] camPos, float[] camRot) {
        Session s = session;
        if (s != null && s.marked) {
            s.write(TYPE_CAMERA, cameraPose(camPos, camRot));
        }
    }

    public static synchronized void stop() {
        Session s = session;
        if (s == null || !s.marked) return;
        s.marked = false;
        s.write(TYPE_STOP, new byte[0]);
        s.writer.execute(() -> {
            try {
                s.out.flush();
                Path file = replayDir().resolve(
                        LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".aiorec");
                compressFile(s.temp, file);
                long compressedBytes = Files.size(file);
                String summary = String.format("пакетов: %d, %.1f МБ (сжато из %.1f МБ)",
                        s.packets, compressedBytes / 1048576.0, s.bytes / 1048576.0)
                        + (s.broken ? ", неполная" : "");
                AiOperatorClient.LOGGER.info("[Replay] Сохранено {} ({})", file, summary);
                chat("§a💾 Повтор сохранён: §f" + file.getFileName() + " §7(" + summary + ")");
                chat("§7Воспроизвести: §f.cam play " + file.getFileName());
            } catch (IOException e) {
                AiOperatorClient.LOGGER.error("[Replay] Не удалось сохранить повтор: {}", e.getMessage());
                chat("§cНе удалось сохранить повтор, подробности в логе.");
            }
        });
    }

    private static void compressFile(Path src, Path dst) throws IOException {
        try (InputStream in = Files.newInputStream(src);
             OutputStream out = new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(dst), 65536))) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }

    /** Конец соединения: досохраняем начатую запись и удаляем временный файл. */
    private static synchronized void close() {
        Session s = session;
        if (s == null) return;
        stop();
        session = null;
        s.writer.execute(() -> {
            try {
                s.out.close();
                Files.deleteIfExists(s.temp);
            } catch (IOException e) {
                AiOperatorClient.LOGGER.warn("[Replay] Не удалось убрать временный файл: {}", e.getMessage());
            }
        });
        s.writer.shutdown();
    }

    /** Вызывается каждый тик (20 Гц): свои движения сервер не присылает, поэтому пишем их сами. */
    public static void tick() {
        Session s = session;
        if (s == null) return;
        if (!s.channel.isActive()) {
            close();
            return;
        }
        if (s.marked && MinecraftBridge.isPlayerInWorld()) {
            byte[] pPose = capturePlayerPose();
            if (pPose != null) {
                s.write(TYPE_PLAYER, pPose);
            }
        }
    }

    public static Path replayDir() {
        return FabricLoader.getInstance().getGameDir().resolve("aioperator-replays");
    }

    public static boolean isSessionRecording() {
        return session != null;
    }

    public static boolean isClipMarked() {
        Session s = session;
        return s != null && s.marked;
    }

    private static byte[] capturePlayerPose() {
        try {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = mc != null ? mc.player : null;
            if (player == null) return null;

            byte flags = 0;
            if (player.isShiftKeyDown()) flags |= FLAG_SNEAKING;
            if (player.isSprinting())    flags |= FLAG_SPRINTING;
            if (player.swinging)         flags |= FLAG_SWINGING;

            return ByteBuffer.allocate(37)
                    .putDouble(player.getX())
                    .putDouble(player.getY())
                    .putDouble(player.getZ())
                    .putFloat(player.getXRot())
                    .putFloat(player.getYRot())
                    .putFloat(player.getYHeadRot())
                    .put(flags)
                    .array();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] cameraPose(double[] p, float[] r) {
        float fov = (float) AiOperatorClient.cameraFov();
        return ByteBuffer.allocate(36)
                .putDouble(p[0]).putDouble(p[1]).putDouble(p[2])
                .putFloat(r[0]).putFloat(r[1]).putFloat(fov)
                .array();
    }

    private static void chat(String text) {
        MinecraftBridge.execute(() -> MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + text));
    }

    /** listener.connection.channel — поиск по типу полей. */
    private static Channel findChannel(Object listener) throws Exception {
        for (Class<?> c = listener.getClass(); c != null; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (!field.getType().getName().equals("net.minecraft.network.Connection")) continue;
                field.setAccessible(true);
                Object connection = field.get(listener);
                if (connection == null) continue;
                for (Field inner : connection.getClass().getDeclaredFields()) {
                    if (Channel.class.isAssignableFrom(inner.getType())) {
                        inner.setAccessible(true);
                        return (Channel) inner.get(connection);
                    }
                }
            }
        }
        return null;
    }
}
