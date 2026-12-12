package dev.aioperator.obvilion;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * EmotecraftBridge — reflection-мост к моду Emotecraft (3.x / MC 26.1.2) без жёсткой зависимости.
 *
 * Зачем нужен:
 *  - Эмоции ДРУГИХ игроков приходят с сервера как S2C пакеты и уже попадают в .aiorec автоматически.
 *  - СВОИ эмоции клиент проигрывает локально и отправляет на сервер (C2S), сервер НЕ присылает их обратно.
 *  - Этот мост подписывается на ClientEmoteEvents.EMOTE_PLAY / EMOTE_STOP / LOCAL_EMOTE_STOP,
 *    сериализует анимацию (через нативный EmotePacket + fallback по UUID в EmoteHolder) в TYPE_EMOTE,
 *    а при воспроизведении повтора запускает/останавливает/ставит на паузу эту эмоцию прямо на двойнике игрока!
 */
public final class EmotecraftBridge {

    public static final byte ACTION_PLAY = 1;
    public static final byte ACTION_STOP = 2;

    private static volatile boolean registered = false;
    private static volatile boolean available = false;

    private static final ScheduledExecutorService RETRY_EXEC = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ai-operator-emote-retry");
        t.setDaemon(true);
        return t;
    });

    private EmotecraftBridge() {}

    public static boolean isAvailable() {
        return available;
    }

    /** Подписывается на события Emotecraft (вызывается один раз при инициализации клиента). */
    public static void register() {
        if (registered) return;
        registered = true;

        if (!FabricLoader.getInstance().isModLoaded("emotecraft")) {
            return;
        }

        try {
            Class<?> eventsCls = Class.forName("io.github.kosmx.emotes.api.events.client.ClientEmoteEvents");
            Class<?> playIface = Class.forName("io.github.kosmx.emotes.api.events.client.ClientEmoteEvents$EmotePlayEvent");
            Class<?> stopIface = Class.forName("io.github.kosmx.emotes.api.events.client.ClientEmoteEvents$EmoteStopEvent");
            Class<?> localStopIface = Class.forName("io.github.kosmx.emotes.api.events.client.ClientEmoteEvents$LocalEmoteStopEvent");

            // 1. EMOTE_PLAY(Animation emoteData, float tick, UUID userID)
            Object playEvent = eventsCls.getField("EMOTE_PLAY").get(null);
            Object playProxy = Proxy.newProxyInstance(
                    EmotecraftBridge.class.getClassLoader(),
                    new Class<?>[]{playIface},
                    (proxy, method, args) -> {
                        if ("onEmotePlay".equals(method.getName()) && args != null && args.length >= 3) {
                            Object anim = args[0];
                            float tick = args[1] instanceof Number n ? n.floatValue() : 0f;
                            UUID userId = args[2] instanceof UUID u ? u : null;
                            onLocalEmotePlay(anim, tick, userId);
                        }
                        return null;
                    }
            );
            playEvent.getClass().getMethod("register", Object.class).invoke(playEvent, playProxy);

            // 2. EMOTE_STOP(UUID emoteID, UUID userID)
            Object stopEvent = eventsCls.getField("EMOTE_STOP").get(null);
            Object stopProxy = Proxy.newProxyInstance(
                    EmotecraftBridge.class.getClassLoader(),
                    new Class<?>[]{stopIface},
                    (proxy, method, args) -> {
                        if ("onEmoteStop".equals(method.getName()) && args != null && args.length >= 2) {
                            UUID userId = args[1] instanceof UUID u ? u : null;
                            if (isLocalPlayerUuid(userId)) {
                                ReplayRecorder.recordLocalEmoteStop();
                            }
                        }
                        return null;
                    }
            );
            stopEvent.getClass().getMethod("register", Object.class).invoke(stopEvent, stopProxy);

            // 3. LOCAL_EMOTE_STOP()
            Object localStopEvent = eventsCls.getField("LOCAL_EMOTE_STOP").get(null);
            Object localStopProxy = Proxy.newProxyInstance(
                    EmotecraftBridge.class.getClassLoader(),
                    new Class<?>[]{localStopIface},
                    (proxy, method, args) -> {
                        if ("onEmoteStop".equals(method.getName())) {
                            ReplayRecorder.recordLocalEmoteStop();
                        }
                        return null;
                    }
            );
            localStopEvent.getClass().getMethod("register", Object.class).invoke(localStopEvent, localStopProxy);

            available = true;
            AiOperatorClient.LOGGER.info("[Emotecraft] Мост записи/воспроизведения эмоций подключён!");
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.warn("[Emotecraft] Не удалось подключить мост: {}", t.toString());
        }
    }

    private static boolean isLocalPlayerUuid(UUID userId) {
        if (userId == null) return false;
        try {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer p = mc != null ? mc.player : null;
            return p != null && userId.equals(p.getUUID());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void onLocalEmotePlay(Object anim, float tick, UUID userId) {
        if (anim == null || !isLocalPlayerUuid(userId)) return;
        if (!ReplayRecorder.isClipMarked() || ReplayPlayer.getInstance().isActive()) return;
        byte[] encoded = encodeEmotePlay(anim, tick, userId);
        if (encoded != null) {
            ReplayRecorder.recordLocalEmoteRaw(encoded);
        }
    }

    /**
     * Снимает текущую уже идущую эмоцию игрока в момент нажатия `.cam rec start`
     * (чтобы не потерять эмоцию, если её включили ДО старта записи!).
     */
    public static byte[] captureActiveLocalEmote() {
        if (!available) return null;
        try {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = mc != null ? mc.player : null;
            if (player == null) return null;

            Class<?> iPlayerCls = Class.forName("io.github.kosmx.emotes.main.mixinFunctions.IPlayerEntity");
            if (!iPlayerCls.isInstance(player)) return null;

            boolean playing = (boolean) iPlayerCls.getMethod("isPlayingEmote").invoke(player);
            if (!playing) return null;

            Object emotePlayer = iPlayerCls.getMethod("emotecraft$getEmote").invoke(player);
            if (emotePlayer == null) return null;

            Object anim = emotePlayer.getClass().getMethod("getCurrentAnimationInstance").invoke(emotePlayer);
            if (anim == null) return null;

            float tick = 0f;
            try {
                Object t = emotePlayer.getClass().getMethod("getAnimationTicks").invoke(emotePlayer);
                if (t instanceof Number n) tick = n.floatValue();
            } catch (Throwable ignored) {}

            return encodeEmotePlay(anim, tick, player.getUUID());
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.debug("[Emotecraft] captureActiveLocalEmote: {}", t.getMessage());
            return null;
        }
    }

    /** Кодирует событие запуска эмоции в байтовый буфер для TYPE_EMOTE. */
    public static byte[] encodeEmotePlay(Object animation, float tick, UUID playerUuid) {
        try {
            UUID emoteUuid = findEmoteUuid(animation);
            byte[] rawPacket = serializeEmotePacket(animation, tick, playerUuid);

            if (emoteUuid == null && (rawPacket == null || rawPacket.length == 0)) {
                return null;
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeByte(ACTION_PLAY);
            dos.writeFloat(tick);
            dos.writeLong(emoteUuid != null ? emoteUuid.getMostSignificantBits() : 0L);
            dos.writeLong(emoteUuid != null ? emoteUuid.getLeastSignificantBits() : 0L);
            dos.writeInt(rawPacket != null ? rawPacket.length : 0);
            if (rawPacket != null && rawPacket.length > 0) {
                dos.write(rawPacket);
            }
            dos.flush();
            return baos.toByteArray();
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.debug("[Emotecraft] Ошибка сериализации эмоции: {}", t.toString());
            return null;
        }
    }

    public static byte[] encodeEmoteStop() {
        return new byte[]{ACTION_STOP};
    }

    /** Применяет записанный TYPE_EMOTE на двойнике игрока (с мягким ретраем, если сущность только спавнится). */
    public static void handleReplayEmote(int entityId, byte[] data) {
        if (!available || data == null || data.length == 0) return;

        byte action = data[0];
        if (action == ACTION_STOP) {
            MinecraftBridge.execute(() -> stopOnEntityNow(entityId));
            return;
        }
        if (action != ACTION_PLAY || data.length < 25) return;

        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(data))) {
            dis.readByte(); // ACTION_PLAY
            float tick = dis.readFloat();
            long most = dis.readLong();
            long least = dis.readLong();
            UUID emoteUuid = (most != 0L || least != 0L) ? new UUID(most, least) : null;
            int rawLen = dis.readInt();
            byte[] rawPacket = null;
            if (rawLen > 0 && rawLen < 8 * 1024 * 1024) {
                rawPacket = new byte[rawLen];
                dis.readFully(rawPacket);
            }

            Object anim = deserializeEmote(rawPacket, emoteUuid);
            if (anim == null) {
                AiOperatorClient.LOGGER.debug("[Emotecraft] Не удалось восстановить анимацию (uuid={})", emoteUuid);
                return;
            }
            schedulePlayOnEntity(entityId, anim, tick, 0);
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.debug("[Emotecraft] Ошибка чтения TYPE_EMOTE: {}", t.toString());
        }
    }

    /** Ставит на паузу или снимает с паузы эмоцию на двойнике игрока (для .cam play pause). */
    public static void setEntityEmotePaused(int entityId, boolean paused) {
        if (!available) return;
        MinecraftBridge.execute(() -> {
            try {
                Entity ent = findEntity(entityId);
                if (ent == null) return;
                Class<?> iPlayerCls = Class.forName("io.github.kosmx.emotes.main.mixinFunctions.IPlayerEntity");
                if (!iPlayerCls.isInstance(ent)) return;
                Object emotePlayer = iPlayerCls.getMethod("emotecraft$getEmote").invoke(ent);
                if (emotePlayer == null) return;
                emotePlayer.getClass().getMethod(paused ? "pause" : "unpause").invoke(emotePlayer);
            } catch (Throwable ignored) {}
        });
    }

    private static void schedulePlayOnEntity(int entityId, Object anim, float tick, int attempt) {
        MinecraftBridge.execute(() -> {
            if (playOnEntityNow(entityId, anim, tick)) {
                return;
            }
            if (attempt < 10 && ReplayPlayer.getInstance().isActive()) {
                RETRY_EXEC.schedule(
                        () -> schedulePlayOnEntity(entityId, anim, tick, attempt + 1),
                        60,
                        TimeUnit.MILLISECONDS
                );
            }
        });
    }

    private static boolean playOnEntityNow(int entityId, Object anim, float tick) {
        try {
            Entity ent = findEntity(entityId);
            if (ent == null) return false;
            Class<?> iPlayerCls = Class.forName("io.github.kosmx.emotes.main.mixinFunctions.IPlayerEntity");
            Class<?> animCls = Class.forName("com.zigythebird.playeranimcore.animation.Animation");
            if (!iPlayerCls.isInstance(ent)) return false;

            // isForced = true, чтобы синхронизация позиции двойника не сбрасывала эмоцию раньше TYPE_EMOTE(STOP)!
            Method playMethod = iPlayerCls.getMethod("emotecraft$playEmote", animCls, float.class, boolean.class);
            playMethod.invoke(ent, anim, tick, true);
            AiOperatorClient.LOGGER.info("[Emotecraft] ▶ Запущена эмоция на двойнике (entityId={}, tick={})", entityId, tick);
            return true;
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.warn("[Emotecraft] Ошибка запуска эмоции на двойнике: {}", t.toString());
            return true; // не повторяем при ошибке API
        }
    }

    private static void stopOnEntityNow(int entityId) {
        try {
            Entity ent = findEntity(entityId);
            if (ent == null) return;
            Class<?> iPlayerCls = Class.forName("io.github.kosmx.emotes.main.mixinFunctions.IPlayerEntity");
            if (!iPlayerCls.isInstance(ent)) return;
            iPlayerCls.getMethod("stopEmote").invoke(ent);
        } catch (Throwable ignored) {}
    }

    private static Entity findEntity(int entityId) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) return null;
        return mc.level.getEntity(entityId);
    }

    private static UUID findEmoteUuid(Object animation) {
        try {
            Class<?> holderCls = Class.forName("io.github.kosmx.emotes.main.EmoteHolder");
            Class<?> animCls = Class.forName("com.zigythebird.playeranimcore.animation.Animation");
            Object holder = holderCls.getMethod("findIfPresent", animCls).invoke(null, animation);
            if (holder != null) {
                Object uuid = holderCls.getMethod("getUuid").invoke(holder);
                if (uuid instanceof UUID u) return u;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static byte[] serializeEmotePacket(Object animation, float tick, UUID playerUuid) {
        ByteBuf buf = Unpooled.buffer();
        try {
            Class<?> builderCls = Class.forName("io.github.kosmx.emotes.common.network.EmotePacket$Builder");
            Class<?> animCls = Class.forName("com.zigythebird.playeranimcore.animation.Animation");
            Class<?> boundCls = Class.forName("io.github.kosmx.emotes.common.network.PacketBound");
            Object clientBound = Enum.valueOf((Class<? extends Enum>) boundCls, "CLIENT");

            Object builder = builderCls.getConstructor().newInstance();
            builder = builderCls.getMethod("configureToStreamEmote", animCls, UUID.class)
                    .invoke(builder, animation, playerUuid != null ? playerUuid : UUID.randomUUID());
            builder = builderCls.getMethod("configureEmoteTick", float.class).invoke(builder, tick);
            Object packet = builderCls.getMethod("build").invoke(builder);
            packet.getClass().getMethod("write", ByteBuf.class, boundCls).invoke(packet, buf, clientBound);
            return ByteBufUtil.getBytes(buf);
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.debug("[Emotecraft] EmotePacket serialize fallback: {}", t.toString());
            return null;
        } finally {
            buf.release();
        }
    }

    private static Object deserializeEmote(byte[] rawPacket, UUID fallbackUuid) {
        // 1. Сначала пробуем восстановить полную анимацию (вместе с музыкой!) из записанного EmotePacket
        if (rawPacket != null && rawPacket.length > 0) {
            ByteBuf buf = Unpooled.wrappedBuffer(rawPacket);
            try {
                Class<?> packetCls = Class.forName("io.github.kosmx.emotes.common.network.EmotePacket");
                Class<?> boundCls = Class.forName("io.github.kosmx.emotes.common.network.PacketBound");
                Object clientBound = Enum.valueOf((Class<? extends Enum>) boundCls, "CLIENT");
                Constructor<?> ctor = packetCls.getConstructor(ByteBuf.class, boundCls);
                Object packet = ctor.newInstance(buf, clientBound);
                Field dataField = packetCls.getField("data");
                Object netData = dataField.get(packet);
                if (netData != null) {
                    Object anim = netData.getClass().getField("emoteData").get(netData);
                    if (anim != null) return anim;
                }
            } catch (Throwable t) {
                AiOperatorClient.LOGGER.debug("[Emotecraft] EmotePacket deserialize fallback: {}", t.toString());
            } finally {
                buf.release();
            }
        }

        // 2. Fallback: ищем локальную эмоцию по её UUID в EmoteHolder
        if (fallbackUuid != null) {
            try {
                Class<?> holderCls = Class.forName("io.github.kosmx.emotes.main.EmoteHolder");
                Object holder = holderCls.getMethod("getEmoteFromUuid", UUID.class).invoke(null, fallbackUuid);
                if (holder != null) {
                    return holderCls.getMethod("getEmote").invoke(holder);
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }
}
