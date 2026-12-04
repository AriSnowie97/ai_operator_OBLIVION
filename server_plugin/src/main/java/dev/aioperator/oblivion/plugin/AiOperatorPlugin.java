package dev.aioperator.oblivion.plugin;

import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * AiOperatorPlugin — серверный плагин Paper / Purpur / Spigot (1.21.1 – 26.2)
 * для системы «ИИ Оператор OBLIVION».
 *
 * Автоматически обнаруживает игроков с установленным клиентским Fabric-модом
 * через Plugin Messaging канал "oblivion:ai_operator", передаёт им настройки
 * и показывает фирменное Toast-уведомление «как ачивка» — совершенно не мешая
 * обычным игрокам без мода.
 */
public final class AiOperatorPlugin extends JavaPlugin {

    public static final String CHANNEL = "oblivion:ai_operator";

    private OperatorSessionManager sessionManager;
    private PluginMessageBridge messageBridge;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        this.sessionManager = new OperatorSessionManager(this);
        this.messageBridge = new PluginMessageBridge(this, sessionManager);

        // Регистрируем входящий и исходящий каналы Plugin Messaging
        getServer().getMessenger().registerOutgoingPluginChannel(this, CHANNEL);
        getServer().getMessenger().registerIncomingPluginChannel(this, CHANNEL, messageBridge);

        // Регистрируем слушатель событий входа / регистрации канала / выхода
        getServer().getPluginManager().registerEvents(messageBridge, this);

        // Регистрируем команду /aiop (алиасы: /aioperator, /oblivioncam)
        AiOperatorCommand commandHandler = new AiOperatorCommand(this, sessionManager);
        PluginCommand cmd = getCommand("aiop");
        if (cmd != null) {
            cmd.setExecutor(commandHandler);
            cmd.setTabCompleter(commandHandler);
        }

        getLogger().info("==============================================");
        getLogger().info("  " + getBrandName() + " v" + getPluginVersion() + " запущен!");
        getLogger().info("  Канал связи с модом: " + CHANNEL);
        getLogger().info("  Core WebSocket: " + getCoreWebsocketUrl());
        getLogger().info("  Поддержка: Paper / Purpur / Spigot 1.21.1 – 26.2");
        getLogger().info("==============================================");
    }

    @Override
    public void onDisable() {
        if (sessionManager != null) {
            sessionManager.clearAll();
        }
        getServer().getMessenger().unregisterOutgoingPluginChannel(this, CHANNEL);
        getServer().getMessenger().unregisterIncomingPluginChannel(this, CHANNEL);
        getLogger().info("[" + getBrandName() + "] Плагин остановлен.");
    }

    @SuppressWarnings("deprecation")
    public String getPluginVersion() {
        return getDescription().getVersion();
    }

    public OperatorSessionManager getSessionManager() {
        return sessionManager;
    }

    public String getBrandName() {
        return getConfig().getString("brand.name", "ИИ Оператор OBLIVION");
    }

    public String getToastTitle() {
        return getConfig().getString("brand.toast-title", "§d§lИИ Оператор OBLIVION");
    }

    public String getWelcomeSubtitle() {
        return getConfig().getString("brand.welcome-subtitle", "§a✓ Подключено к серверу!");
    }

    public String getChatPrefix() {
        return getConfig().getString("brand.chat-prefix", "§5[§dИИ Оператор OBLIVION§5] §r");
    }

    public String getCoreWebsocketUrl() {
        return getConfig().getString("core.websocket-url", "wss://aioperatoroblivion-production.up.railway.app/ws/client");
    }

    public boolean isAutoPushCoreUrl() {
        return getConfig().getBoolean("core.auto-push-url", true);
    }

    public boolean isRequireUsePermission() {
        return getConfig().getBoolean("permissions.require-use-permission", false);
    }

    public boolean isChatOnConnect() {
        return getConfig().getBoolean("notifications.chat-on-connect", true);
    }

    public boolean isLogToConsole() {
        return getConfig().getBoolean("notifications.log-to-console", true);
    }

    public boolean isNotifyAdminsOnRecording() {
        return getConfig().getBoolean("notifications.notify-admins-on-recording", false);
    }
}
