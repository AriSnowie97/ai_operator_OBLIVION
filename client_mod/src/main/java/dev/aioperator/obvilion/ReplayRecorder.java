package dev.aioperator.obvilion;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ReplayRecorder — этап 1 собственного повтора. С самого захода на сервер пишет во временный файл всё,
 * что сервер присылает клиенту (иначе в повторе не будет мира). .cam rec ставит метки начала и конца,
 * при остановке файл целиком сохраняется как .aiorec. Игре не мешает: пакеты только копируются.
 *
 * Формат: "AIOREPLAY", int версия, UTF версия игры, затем записи
 * [byte тип][int мс от захода][int длина][данные].
 */
public final class ReplayRecorder {

    private static final byte TYPE_PACKET = 1;  // сырой пакет сервера (после распаковки)
    private static final byte TYPE_PLAYER = 2;  // x,y,z (double), pitch,yaw (float)
    private static final byte TYPE_CAMERA = 3;  // то же для точки камеры
    private static final byte TYPE_START  = 4;  // .cam rec start
    private static final byte TYPE_STOP   = 5;  // .cam rec stop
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
        volatile boolean marked;  // идёт .cam rec
        long bytes;       // только поток writer
        long packets;     // только поток writer
        boolean broken;   // только поток writer

        void write(byte type, byte[] data) {
            int time = (int) (System.currentTimeMillis() - startMs);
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
                    bytes += 9 + data.length;
                    if (type == TYPE_PACKET) packets++;
                } catch (IOException e) {
                    broken = true;
                    AiOperatorClient.LOGGER.error("[Replay] Ошибка записи: {}", e.getMessage());
                }
            });
        }
    }

    /** Подписка на заход на сервер: фаза настройки начинается раньше, чем приходят данные мира. */
    public static void register() {
        ClientConfigurationConnectionEvents.INIT.register((handler, client) -> attach(handler));
    }

    private static synchronized void attach(Object listener) {
        close(); // переход между серверами за прокси: начинаем заново
        try {
            Channel channel = findChannel(listener);
            if (channel == null) return;
            // во время смены протокола вместо "decoder" временно стоит "inbound_config"
            String before = channel.pipeline().get("decoder") != null ? "decoder" : "inbound_config";
            if (channel.pipeline().get(before) == null) {
                AiOperatorClient.LOGGER.info("[Replay] Локальный мир: повтор не пишется.");
                return;
            }
            Session s = new Session();
            Path dir = replayDir();
            Files.createDirectories(dir);
            s.temp = Files.createTempFile(dir, "session-", ".tmp");
            s.out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(s.temp)));
            s.out.writeBytes("AIOREPLAY");
            s.out.writeInt(2);
            s.out.writeUTF(String.valueOf(MinecraftBridge.getGameVersion()));
            s.channel = channel;
            if (channel.pipeline().get(HANDLER) != null) channel.pipeline().remove(HANDLER);
            channel.pipeline().addBefore(before, HANDLER, new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                    if (session == s && msg instanceof ByteBuf buf) {
                        s.write(TYPE_PACKET, ByteBufUtil.getBytes(buf)); // копия, буфер не трогаем
                    }
                    super.channelRead(ctx, msg);
                }
            });
            session = s;
            AiOperatorClient.LOGGER.info("[Replay] Пишем сессию во временный файл {}", s.temp.getFileName());
        } catch (Exception e) {
            AiOperatorClient.LOGGER.error("[Replay] Не удалось подключиться к сети: {}", e.toString());
        }
    }

    public static synchronized void start(double[] camPos, float[] camRot) {
        Session s = session;
        if (s == null) {
            chat("§eПовтор не пишется: перезайдите на сервер (в одиночной игре пока не работает).");
            return;
        }
        if (s.marked) return;
        s.marked = true;
        s.write(TYPE_START, new byte[0]);
        s.write(TYPE_CAMERA, pose(camPos, camRot));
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
                Files.copy(s.temp, file, StandardCopyOption.REPLACE_EXISTING);
                String summary = String.format("пакетов с захода: %d, %.1f МБ", s.packets, s.bytes / 1048576.0)
                        + (s.broken ? ", запись неполная" : "");
                AiOperatorClient.LOGGER.info("[Replay] Сохранено {} ({})", file, summary);
                chat("§a💾 Повтор сохранён: " + file.getFileName() + " §7(" + summary + ")");
            } catch (IOException e) {
                AiOperatorClient.LOGGER.error("[Replay] Не удалось сохранить повтор: {}", e.getMessage());
                chat("§cНе удалось сохранить повтор, подробности в логе.");
            }
        });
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

    /** Вызывается каждый тик: свои движения сервер не присылает, поэтому пишем их сами. */
    public static void tick() {
        Session s = session;
        if (s == null) return;
        if (!s.channel.isActive()) { // вышли с сервера
            close();
            return;
        }
        if (s.marked && MinecraftBridge.isPlayerInWorld()) {
            s.write(TYPE_PLAYER, pose(MinecraftBridge.getPlayerPos(), MinecraftBridge.getPlayerRot()));
        }
    }

    private static Path replayDir() {
        return FabricLoader.getInstance().getGameDir().resolve("aioperator-replays");
    }

    private static byte[] pose(double[] p, float[] r) {
        return java.nio.ByteBuffer.allocate(32)
                .putDouble(p[0]).putDouble(p[1]).putDouble(p[2])
                .putFloat(r[0]).putFloat(r[1])
                .array();
    }

    private static void chat(String text) {
        MinecraftBridge.execute(() -> MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + text));
    }

    /** listener.connection.channel — поиск по типу полей, без привязки к именам. */
    private static Channel findChannel(Object listener) throws Exception {
        for (Class<?> c = listener.getClass(); c != null; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (!field.getType().getName().equals("net.minecraft.network.Connection")) continue;
                field.setAccessible(true);
                Object connection = field.get(listener);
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
