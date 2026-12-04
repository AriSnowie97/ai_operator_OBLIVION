package dev.aioperator.oblivion.plugin;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.nio.charset.StandardCharsets;

/**
 * PluginMessageBridge — автоматически обнаруживает игроков с установленным Fabric-модом
 * (через регистрацию канала "oblivion:ai_operator" или пакет HELLO) и обрабатывает обновления статуса.
 *
 * Игроки без мода не получают никаких пакетов и сообщений.
 */
public final class PluginMessageBridge implements PluginMessageListener, Listener {

    private final AiOperatorPlugin plugin;
    private final OperatorSessionManager sessions;
    private final Gson gson = new Gson();

    /** Per-player packet budget: at most MAX_PACKETS per WINDOW_MS; extras are dropped. */
    private static final int MAX_PACKETS = 20;
    private static final long WINDOW_MS = 1000L;
    private static final int MAX_PACKET_BYTES = 8192;
    private final java.util.Map<java.util.UUID, long[]> rate = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean allowPacket(java.util.UUID id) {
        long now = System.currentTimeMillis();
        long[] st = rate.computeIfAbsent(id, k -> new long[]{now, 0});
        synchronized (st) {
            if (now - st[0] >= WINDOW_MS) {
                st[0] = now;
                st[1] = 0;
            }
            return ++st[1] <= MAX_PACKETS;
        }
    }

    public PluginMessageBridge(AiOperatorPlugin plugin, OperatorSessionManager sessions) {
        this.plugin = plugin;
        this.sessions = sessions;
    }

    /**
     * Срабатывает автоматически при входе игрока, если его Fabric-мод зарегистрировал канал "oblivion:ai_operator".
     */
    @EventHandler
    public void onChannelRegister(PlayerRegisterChannelEvent event) {
        if (!AiOperatorPlugin.CHANNEL.equals(event.getChannel())) {
            return;
        }
        Player player = event.getPlayer();
        // Небольшая задержка (10 тиков = 0.5 сек), чтобы клиент гарантированно успел войти в мир и показать Toast
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline()) {
                sessions.attachPlayer(player);
            }
        }, 10L);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        rate.remove(event.getPlayer().getUniqueId());
        sessions.detachPlayer(event.getPlayer().getUniqueId());
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!AiOperatorPlugin.CHANNEL.equals(channel) || message == null || message.length == 0
                || message.length > MAX_PACKET_BYTES) {
            return;
        }
        if (!allowPacket(player.getUniqueId())) {
            return; // flood protection: silently drop
        }
        if (plugin.isRequireUsePermission() && !player.hasPermission("aioperator.use")) {
            return;
        }

        try {
            String rawJson = new String(message, StandardCharsets.UTF_8);
            JsonObject pkt = gson.fromJson(rawJson, JsonObject.class);
            if (pkt == null || !pkt.has("type")) return;

            String type = pkt.get("type").getAsString();
            switch (type) {
                case "HELLO"        -> handleHello(player, pkt);
                case "STATE_UPDATE" -> handleStateUpdate(player, pkt);
                default -> { /* игнорируем неизвестные типы */ }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[" + plugin.getBrandName() + "] Ошибка разбора пакета от "
                    + player.getName() + ": " + e.getMessage());
        }
    }

    /** Client-supplied strings are untrusted: strip formatting codes / control chars and cap length. */
    private static String sanitizeVersion(String v) {
        if (v == null) return "unknown";
        String c = v.replaceAll("[^0-9A-Za-z.+_-]", "");
        return c.isEmpty() ? "unknown" : (c.length() > 32 ? c.substring(0, 32) : c);
    }

    private void handleHello(Player player, JsonObject pkt) {
        OperatorSessionManager.ModdedPlayerSession session = sessions.attachPlayer(player);
        if (session == null) return;

        if (pkt.has("mod_version"))    session.setModVersion(sanitizeVersion(pkt.get("mod_version").getAsString()));
        if (pkt.has("mc_version"))     session.setMcVersion(sanitizeVersion(pkt.get("mc_version").getAsString()));
        if (pkt.has("obs_connected"))  session.setObsConnected(pkt.get("obs_connected").getAsBoolean());
        if (pkt.has("is_recording"))   session.setRecording(pkt.get("is_recording").getAsBoolean());
        if (pkt.has("freecam_active")) session.setFreecamActive(pkt.get("freecam_active").getAsBoolean());
        if (pkt.has("has_flashback"))  session.setHasFlashback(pkt.get("has_flashback").getAsBoolean());

        if (plugin.isLogToConsole()) {
            plugin.getLogger().info("[" + plugin.getBrandName() + "] Подтверждён мод у " + player.getName()
                    + " (v" + session.getModVersion() + ", MC " + session.getMcVersion()
                    + ", OBS=" + session.isObsConnected() + ")");
        }
    }

    private void handleStateUpdate(Player player, JsonObject pkt) {
        OperatorSessionManager.ModdedPlayerSession session = sessions.getSession(player.getUniqueId());
        if (session == null) {
            session = sessions.attachPlayer(player);
            if (session == null) return;
        }

        boolean wasRecording = session.isRecording();

        if (pkt.has("obs_connected"))   session.setObsConnected(pkt.get("obs_connected").getAsBoolean());
        if (pkt.has("is_recording"))    session.setRecording(pkt.get("is_recording").getAsBoolean());
        if (pkt.has("freecam_active"))  session.setFreecamActive(pkt.get("freecam_active").getAsBoolean());
        if (pkt.has("manual_override")) session.setManualOverride(pkt.get("manual_override").getAsBoolean());

        boolean nowRecording = session.isRecording();
        if (wasRecording != nowRecording) {
            if (plugin.isLogToConsole()) {
                plugin.getLogger().info("[" + plugin.getBrandName() + "] " + player.getName()
                        + (nowRecording ? " начал запись (REC)." : " остановил запись."));
            }
            if (plugin.isNotifyAdminsOnRecording()) {
                String msg = plugin.getChatPrefix() + "§f" + player.getName()
                        + (nowRecording ? " §c● начал запись" : " §7⏹ остановил запись");
                for (Player online : Bukkit.getOnlinePlayers()) {
                    if (online.hasPermission("aioperator.admin") && !online.equals(player)) {
                        online.sendMessage(msg);
                    }
                }
            }
        }
    }
}
