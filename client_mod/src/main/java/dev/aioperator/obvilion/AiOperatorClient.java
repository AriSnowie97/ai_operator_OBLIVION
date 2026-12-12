package dev.aioperator.obvilion;

import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * ИИ Оператор OBLIVION — главная точка входа Fabric мода (1.21.1 – 26.2).
 * Запускает:
 *  - WebSocket-соединение с Core-сервером (MCP / Web Dashboard),
 *  - Локальный мост к OBS Studio (порт 4455) с Toast-уведомлениями «как ачивка»,
 *  - Plugin Messaging мост (oblivion:ai_operator) для автоподключения к серверному плагину OBLIVION,
 *  - Внутриигровые команды чата (.cam / /cam).
 */
public class AiOperatorClient implements ClientModInitializer {

    public static final String MOD_ID = "ai-operator-client";
    public static final String MOD_VERSION = "1.2.0";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static OperatorWebSocketClient wsClient;
    private static ScheduledExecutorService ticker;

    @Override
    public void onInitializeClient() {
        LOGGER.info("[ИИ Оператор OBLIVION] Мод v{} загружен (MC {})! Инициализация...",
                MOD_VERSION, MinecraftBridge.getMinecraftVersion());

        // 1. Читаем конфиг и запускаем WebSocket клиент к Core-серверу
        OperatorConfig config = OperatorConfig.load();
        ToastNotifier.setEnabled(config.isShowToasts());
        ObsLocalBridge.getInstance().setPassword(config.getObsPassword());
        wsClient = new OperatorWebSocketClient(config);
        wsClient.connect();

        // 2. Регистрируем мост с серверным плагином OBLIVION (канал oblivion:ai_operator)
        ServerPluginBridge.getInstance().register(wsClient);

        // 3. Запускаем локальный мост к OBS Studio (порт 4455)
        ObsLocalBridge.getInstance().start();

        // 4. Запускаем таймер тиков (20 раз в секунду, каждые 50мс)
        ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ai-operator-ticker");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleAtFixedRate(() -> {
            try {
                if (wsClient != null) {
                    wsClient.onTick();
                }
            } catch (Throwable t) {
                LOGGER.debug("[ИИ Оператор OBLIVION] Ошибка в цикле тика: {}", t.getMessage());
            }
        }, 100, 50, TimeUnit.MILLISECONDS);

        // 5. Регистрируем мини-окошко превью-радара, кино-титры и 3D-модель поставленной камеры в мире
        CameraPreviewHud.getInstance().register(wsClient, config.isShowPreviewHud());
        CinemaOverlayHud.getInstance().register();
        CameraWorldRenderer.getInstance().register(wsClient);

        // 6. Регистрируем внутриигровые команды чата (.cam / /cam), рекордер, плеер, Emotecraft и локальный мост Cinema Studio
        InGameCommandHandler.register(wsClient);
        ReplayRecorder.register(); // повтор пишется с самого захода на сервер
        ReplayPlayer.getInstance().register(); // чистый возврат на сервер при ручном выходе (ESC -> Отключиться)
        EmotecraftBridge.register(); // запись и воспроизведение своих эмоций Emotecraft
        StudioBridgeServer.getInstance().start(); // HTTP-мост (127.0.0.1:28420) для приложения OBLIVION Cinema Studio

        LOGGER.info("[ИИ Оператор OBLIVION] Инициализация завершена. Core: {}", config.getCoreUrl());
    }

    public static int cameraFov() {
        return wsClient != null ? wsClient.getCameraController().getCameraFov() : MinecraftBridge.getFov();
    }

    public static OperatorWebSocketClient getWsClient() {
        return wsClient;
    }
}
