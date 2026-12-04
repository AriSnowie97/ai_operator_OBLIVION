package dev.aioperator.obvilion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Конфиг мода — читается из config/aioperator.properties.
 *
 * Пример файла:
 *   core.url=ws://localhost:8000/ws/client
 *   core.token=
 *   core.auto_from_server=false
 *   ui.show_toasts=true
 *   telemetry.interval_ms=50
 */
public class OperatorConfig {

    private static final String DEFAULT_URL = "wss://aioperatoroblivion-production.up.railway.app/ws/client";
    private static final String CONFIG_FILENAME = "aioperator.properties";

    private final String coreUrl;
    private final String token;
    private final int telemetryIntervalMs;
    private final boolean autoCoreFromServer;
    private final boolean showToasts;
    private final boolean showPreviewHud;
    private final boolean allowServerRecording;
    private final boolean allowServerAiPrompt;
    private final boolean allowServerCameraCommands;
    private final String obsPassword;

    private OperatorConfig(String coreUrl, String token, int telemetryIntervalMs,
                           boolean autoCoreFromServer, boolean showToasts, boolean showPreviewHud,
                           boolean allowServerRecording, boolean allowServerAiPrompt,
                           boolean allowServerCameraCommands, String obsPassword) {
        this.allowServerRecording = allowServerRecording;
        this.allowServerAiPrompt = allowServerAiPrompt;
        this.allowServerCameraCommands = allowServerCameraCommands;
        this.obsPassword = obsPassword;
        this.coreUrl = coreUrl;
        this.token = token;
        this.telemetryIntervalMs = telemetryIntervalMs;
        this.autoCoreFromServer = autoCoreFromServer;
        this.showToasts = showToasts;
        this.showPreviewHud = showPreviewHud;
    }

    public static OperatorConfig load() {
        Path configDir = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir();
        Path configFile = configDir.resolve(CONFIG_FILENAME);

        Properties props = new Properties();

        if (Files.exists(configFile)) {
            try (var reader = Files.newBufferedReader(configFile)) {
                props.load(reader);
                AiOperatorClient.LOGGER.info("[Config] Загружен конфиг: {}", configFile);
            } catch (IOException e) {
                AiOperatorClient.LOGGER.warn("[Config] Ошибка чтения конфига: {}", e.getMessage());
            }
        } else {
            createDefault(configFile);
            AiOperatorClient.LOGGER.info("[Config] Создан конфиг по умолчанию: {}", configFile);
        }

        String url = props.getProperty("core.url", DEFAULT_URL);
        String token = props.getProperty("core.token", "");
        int interval = 50;
        try {
            interval = Integer.parseInt(props.getProperty("telemetry.interval_ms", "50"));
        } catch (NumberFormatException ignored) {}
        boolean autoFromServer = Boolean.parseBoolean(props.getProperty("core.auto_from_server", "false"));
        boolean showToasts = Boolean.parseBoolean(props.getProperty("ui.show_toasts", "true"));
        boolean showPreviewHud = Boolean.parseBoolean(props.getProperty("ui.show_preview_hud", "true"));

        // Privileged packets from the *server plugin* are OFF unless the player explicitly opts in.
        boolean allowRec = Boolean.parseBoolean(props.getProperty("server.allow_recording_control", "false"));
        boolean allowAi = Boolean.parseBoolean(props.getProperty("server.allow_ai_prompt", "false"));
        boolean allowCam = Boolean.parseBoolean(props.getProperty("server.allow_camera_commands", "false"));
        String obsPass = props.getProperty("obs.password", "");

        return new OperatorConfig(url, token, interval, autoFromServer, showToasts, showPreviewHud,
                allowRec, allowAi, allowCam, obsPass);
    }

    private static void createDefault(Path configFile) {
        String defaultContent = """
                # ИИ Оператор OBLIVION — конфигурация клиентского мода
                # Адрес Core-сервера (ws:// или wss://)
                core.url=wss://aioperatoroblivion-production.up.railway.app/ws/client

                # Токен аутентификации (опционально)
                core.token=

                # Автоматически получать адрес Core-сервера от серверного плагина OBLIVION
                core.auto_from_server=false

                # Показывать всплывающие уведомления «как ачивка» (Toast)
                ui.show_toasts=true

                # Показывать компактное мини-окошко превью-радара камеры в углу экрана
                ui.show_preview_hud=true

                # Интервал отправки телеметрии в миллисекундах
                telemetry.interval_ms=50

                # Привилегированные команды от серверного плагина (по умолчанию ВЫКЛЮЧЕНЫ, включайте только для доверенных серверов)
                server.allow_recording_control=false
                server.allow_ai_prompt=false
                server.allow_camera_commands=false

                # Пароль локального OBS WebSocket v5 (если включена аутентификация в OBS)
                obs.password=
                """;
        try {
            Files.createDirectories(configFile.getParent());
            Files.writeString(configFile, defaultContent);
        } catch (IOException e) {
            AiOperatorClient.LOGGER.warn("[Config] Не удалось создать конфиг по умолчанию: {}", e.getMessage());
        }
    }

    public String getCoreUrl()             { return coreUrl; }
    public String getToken()               { return token; }
    public int getTelemetryIntervalMs()    { return telemetryIntervalMs; }
    public boolean isAutoCoreFromServer()  { return autoCoreFromServer; }
    public boolean isShowToasts()          { return showToasts; }
    public boolean isShowPreviewHud()      { return showPreviewHud; }
    public boolean isAllowServerRecording()      { return allowServerRecording; }
    public boolean isAllowServerAiPrompt()       { return allowServerAiPrompt; }
    public boolean isAllowServerCameraCommands() { return allowServerCameraCommands; }
    public String getObsPassword()               { return obsPassword; }
}
