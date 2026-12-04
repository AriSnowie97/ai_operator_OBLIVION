package dev.aioperator.oblivion.plugin;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OperatorSessionManager — управляет подключёнными игроками, у которых установлен
 * клиентский Fabric-мод «ИИ Оператор OBLIVION».
 */
public final class OperatorSessionManager {

    private final AiOperatorPlugin plugin;
    private final Gson gson = new Gson();
    private final Map<UUID, ModdedPlayerSession> sessions = new ConcurrentHashMap<>();

    public OperatorSessionManager(AiOperatorPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Подключает игрока, у которого обнаружен клиентский мод, и отправляет ему WELCOME + Toast.
     */
    public ModdedPlayerSession attachPlayer(Player player) {
        if (player == null || !player.isOnline()) return null;

        if (plugin.isRequireUsePermission() && !player.hasPermission("aioperator.use")) {
            return null;
        }

        UUID uuid = player.getUniqueId();
        boolean isNew = !sessions.containsKey(uuid);
        ModdedPlayerSession session = sessions.computeIfAbsent(uuid,
                id -> new ModdedPlayerSession(id, player.getName()));

        if (isNew || !session.isWelcomeSent()) {
            session.setWelcomeSent(true);
            sendWelcomePacket(player);

            if (plugin.isChatOnConnect()) {
                player.sendMessage(plugin.getChatPrefix()
                        + "§aВы подключены к системе §d" + plugin.getBrandName()
                        + "§a! §7(/aiop help)");
            }
            if (plugin.isLogToConsole()) {
                plugin.getLogger().info("[" + plugin.getBrandName() + "] Игрок " + player.getName()
                        + " подключился с клиентским модом!");
            }
        }
        return session;
    }

    public void detachPlayer(UUID uuid) {
        ModdedPlayerSession removed = sessions.remove(uuid);
        if (removed != null && plugin.isLogToConsole()) {
            plugin.getLogger().info("[" + plugin.getBrandName() + "] Игрок " + removed.getPlayerName() + " отключился.");
        }
    }

    public boolean isAttached(Player player) {
        return player != null && sessions.containsKey(player.getUniqueId());
    }

    public ModdedPlayerSession getSession(UUID uuid) {
        return sessions.get(uuid);
    }

    public Collection<ModdedPlayerSession> getAllSessions() {
        return Collections.unmodifiableCollection(sessions.values());
    }

    public void clearAll() {
        sessions.clear();
    }

    // ─── Отправка пакетов на клиентский мод (S2C) ──────────────────────────────

    public void sendWelcomePacket(Player player) {
        JsonObject pkt = new JsonObject();
        pkt.addProperty("type", "WELCOME");
        pkt.addProperty("brand", plugin.getBrandName());
        pkt.addProperty("plugin_version", plugin.getPluginVersion());
        pkt.addProperty("toast_title", plugin.getToastTitle());
        pkt.addProperty("toast_subtitle", plugin.getWelcomeSubtitle());
        pkt.addProperty("core_url", plugin.getCoreWebsocketUrl());
        pkt.addProperty("auto_push_core_url", plugin.isAutoPushCoreUrl());
        pkt.addProperty("role", resolveRole(player));
        sendPacket(player, pkt);
    }

    public void sendToast(Player player, String title, String subtitle) {
        JsonObject pkt = new JsonObject();
        pkt.addProperty("type", "TOAST");
        pkt.addProperty("title", (title != null && !title.isBlank()) ? title : plugin.getToastTitle());
        pkt.addProperty("subtitle", subtitle != null ? subtitle : "");
        sendPacket(player, pkt);
    }

    public void sendRecordingCommand(Player player, boolean start) {
        JsonObject pkt = new JsonObject();
        pkt.addProperty("type", "SET_RECORDING");
        pkt.addProperty("recording", start);
        sendPacket(player, pkt);
    }

    public void sendCameraCommand(Player player, String action, Double optionalValue) {
        JsonObject pkt = new JsonObject();
        pkt.addProperty("type", "CAMERA_CMD");
        pkt.addProperty("action", action);
        if (optionalValue != null) {
            pkt.addProperty("value", optionalValue);
        }
        sendPacket(player, pkt);
    }

    public void pushConfigToAll() {
        for (ModdedPlayerSession session : sessions.values()) {
            Player p = Bukkit.getPlayer(session.getUuid());
            if (p != null && p.isOnline()) {
                sendWelcomePacket(p);
            }
        }
    }

    public void sendPacket(Player player, JsonObject packet) {
        if (player == null || !player.isOnline()) return;
        byte[] bytes = gson.toJson(packet).getBytes(StandardCharsets.UTF_8);
        player.sendPluginMessage(plugin, AiOperatorPlugin.CHANNEL, bytes);
    }

    private String resolveRole(Player player) {
        if (player.hasPermission("aioperator.admin") || player.isOp()) {
            return "admin";
        }
        return "streamer";
    }

    // ─── Модель сессии игрока с модом ──────────────────────────────────────────

    public static final class ModdedPlayerSession {
        private final UUID uuid;
        private final String playerName;
        private final long connectedAtMs;

        private volatile boolean welcomeSent = false;
        private volatile String modVersion = "1.2.0";
        private volatile String mcVersion = "unknown";
        private volatile boolean obsConnected = false;
        private volatile boolean recording = false;
        private volatile boolean freecamActive = false;
        private volatile boolean manualOverride = false;
        private volatile boolean hasFlashback = false;

        public ModdedPlayerSession(UUID uuid, String playerName) {
            this.uuid = uuid;
            this.playerName = playerName;
            this.connectedAtMs = System.currentTimeMillis();
        }

        public UUID getUuid()               { return uuid; }
        public String getPlayerName()       { return playerName; }
        public long getConnectedAtMs()      { return connectedAtMs; }
        public boolean isWelcomeSent()      { return welcomeSent; }
        public String getModVersion()       { return modVersion; }
        public String getMcVersion()        { return mcVersion; }
        public boolean isObsConnected()     { return obsConnected; }
        public boolean isRecording()        { return recording; }
        public boolean isFreecamActive()    { return freecamActive; }
        public boolean isManualOverride()   { return manualOverride; }
        public boolean isHasFlashback()     { return hasFlashback; }

        public void setWelcomeSent(boolean welcomeSent)       { this.welcomeSent = welcomeSent; }
        public void setModVersion(String modVersion)          { this.modVersion = modVersion; }
        public void setMcVersion(String mcVersion)            { this.mcVersion = mcVersion; }
        public void setObsConnected(boolean obsConnected)     { this.obsConnected = obsConnected; }
        public void setRecording(boolean recording)           { this.recording = recording; }
        public void setFreecamActive(boolean freecamActive)   { this.freecamActive = freecamActive; }
        public void setManualOverride(boolean manualOverride) { this.manualOverride = manualOverride; }
        public void setHasFlashback(boolean hasFlashback)     { this.hasFlashback = hasFlashback; }
    }
}
