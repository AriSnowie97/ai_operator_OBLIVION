package dev.aioperator.obvilion;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.fabricmc.loader.api.FabricLoader;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ReplayRecorder — этап 1 собственного повтора: пишет в файл всё, что сервер присылает клиенту,
 * плюс позицию игрока и камеры. Игре не мешает: пакеты только копируются.
 *
 * Формат: "AIOREPLAY", int версия, UTF версия игры, затем записи
 * [byte тип][int мс от старта][int длина][данные].
 */
public final class ReplayRecorder {

    private static final byte TYPE_PACKET = 1;  // сырой пакет сервера (после распаковки)
    private static final byte TYPE_PLAYER = 2;  // x,y,z (double), pitch,yaw (float)
    private static final byte TYPE_CAMERA = 3;  // то же для точки камеры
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
        Path file;
        DataOutputStream out;
        long bytes;       // только поток writer
        long packets;     // только поток writer
        boolean broken;   // только поток writer

        void write(byte type, byte[] data) {
            int time = (int) (System.currentTimeMillis() - startMs);
            writer.execute(() -> {
                if (broken || bytes > MAX_BYTES) return;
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

    public static synchronized void start(double[] camPos, float[] camRot) {
        if (session != null) return;
        try {
            Channel channel = findChannel();
            if (channel == null || channel.pipeline().get("decoder") == null) {
                chat("§eПовтор не пишется: нет сетевого подключения (в одиночной игре пока не работает).");
                return;
            }
            Session s = new Session();
            Path dir = FabricLoader.getInstance().getGameDir().resolve("aioperator-replays");
            Files.createDirectories(dir);
            s.file = dir.resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".aiorec");
            s.out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(s.file)));
            s.out.writeBytes("AIOREPLAY");
            s.out.writeInt(1);
            s.out.writeUTF(String.valueOf(MinecraftBridge.getGameVersion()));
            s.channel = channel;
            s.write(TYPE_CAMERA, pose(camPos, camRot));
            session = s;

            channel.eventLoop().execute(() -> {
                if (session != s || channel.pipeline().get("decoder") == null) return;
                channel.pipeline().addBefore("decoder", HANDLER, new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                        if (session == s && msg instanceof ByteBuf buf) {
                            s.write(TYPE_PACKET, ByteBufUtil.getBytes(buf)); // копия, буфер не трогаем
                        }
                        super.channelRead(ctx, msg);
                    }
                });
            });
            AiOperatorClient.LOGGER.info("[Replay] Запись повтора: {}", s.file);
        } catch (Exception e) {
            AiOperatorClient.LOGGER.error("[Replay] Не удалось начать запись: {}", e.toString());
            chat("§cНе удалось начать запись повтора, подробности в логе.");
        }
    }

    public static synchronized void stop() {
        Session s = session;
        if (s == null) return;
        session = null;
        s.channel.eventLoop().execute(() -> {
            if (s.channel.pipeline().get(HANDLER) != null) s.channel.pipeline().remove(HANDLER);
        });
        s.writer.execute(() -> {
            try {
                s.out.close();
            } catch (IOException e) {
                AiOperatorClient.LOGGER.error("[Replay] Ошибка закрытия файла: {}", e.getMessage());
            }
            String summary = String.format("пакетов: %d, %.1f МБ", s.packets, s.bytes / 1048576.0);
            AiOperatorClient.LOGGER.info("[Replay] Сохранено {} ({})", s.file, summary);
            chat("§a💾 Повтор сохранён: " + s.file.getFileName() + " §7(" + summary + ")");
        });
        s.writer.shutdown();
    }

    /** Вызывается каждый тик: свои движения сервер не присылает, поэтому пишем их сами. */
    public static void tick() {
        Session s = session;
        if (s == null) return;
        if (!s.channel.isActive()) { // вышли с сервера
            stop();
            return;
        }
        s.write(TYPE_PLAYER, pose(MinecraftBridge.getPlayerPos(), MinecraftBridge.getPlayerRot()));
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

    /** Minecraft.getConnection().getConnection().channel — через reflection, без привязки к версии. */
    private static Channel findChannel() throws Exception {
        Object mc = MinecraftBridge.getMinecraft();
        if (mc == null) return null;
        Object listener = mc.getClass().getMethod("getConnection").invoke(mc);
        if (listener == null) return null;
        Object connection = listener.getClass().getMethod("getConnection").invoke(listener);
        for (Field field : connection.getClass().getDeclaredFields()) {
            if (Channel.class.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                return (Channel) field.get(connection);
            }
        }
        return null;
    }
}
