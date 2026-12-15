package dev.aioperator.obvilion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.List;

/**
 * CameraController — обрабатывает все команды движения камеры.
 * Полностью независим от версий Minecraft (нет прямых импортов Minecraft).
 *
 * Использует Freecam API (если мод установлен) для плавного перемещения.
 *
 * Поддерживаемые команды:
 *  - MOVE: плавное перемещение в точку за duration секунд
 *  - ORBIT: вращение вокруг центральной точки
 *  - SET_FOV: изменение угла обзора
 *  - SET_SHADER: смена шейдерпака через Iris API
 *  - EMERGENCY_STOP: мгновенная остановка
 */
public class CameraController {

    // ─── Состояние ─────────────────────────────────────────────────────────────
    private boolean freecamActive = false;
    private boolean isRecording = false;
    private long recordingStartMs = 0L;
    private boolean manualOverride = false;
    private String currentShader = "none";

    // Зафиксированная точка камеры (для мини-радара и .cam peek во время обычной игры)
    private boolean hasPinnedCamera = false;
    private double pinnedX, pinnedY, pinnedZ;
    private float pinnedPitch, pinnedYaw;

    // Режим быстрого предпросмотра кадра (.cam peek)
    private volatile boolean isPeeking = false;
    private long peekEndMs = 0L;

    private volatile int cameraGeneration = 0;  // растёт при каждом выходе из режима камеры

    // FOV камеры отдельно от FOV игрока: подменяем только пока смотрим через камеру
    private volatile Integer cameraFov = null;       // null = как у игрока
    private volatile Integer savedPlayerFov = null;  // не null = сейчас стоит FOV камеры

    public void setCameraFov(int fov) {
        cameraFov = fov;
        if (ReplayRecorder.isClipMarked() && !ReplayPlayer.getInstance().isActive()) {
            ReplayRecorder.recordCameraMove(getPreviewPosition(), getPreviewRotation());
        }
        MinecraftBridge.execute(() -> {
            if (freecamActive) applyCameraFov();
        });
    }

    public int getCameraFov() {
        Integer fov = cameraFov;
        if (fov != null) return fov;
        Integer player = savedPlayerFov;
        return player != null ? player : MinecraftBridge.getFov();
    }

    // Оба метода вызываются только в игровом потоке
    private void applyCameraFov() {
        if (cameraFov == null) return;
        if (savedPlayerFov == null) savedPlayerFov = MinecraftBridge.getFov();
        MinecraftBridge.setFov(cameraFov);
    }

    private void restorePlayerFov() {
        if (savedPlayerFov == null) return;
        MinecraftBridge.setFov(savedPlayerFov);
        savedPlayerFov = null;
    }

    // MOVE интерполяция
    private boolean isMoving = false;
    private boolean moveLookAtPlayer = false;
    private boolean announcePlacement = false;  // MOVE пришёл от ИИ: по прилёте сообщить игроку
    private double startX, startY, startZ;
    private double targetX, targetY, targetZ;
    private float startPitch, startYaw;
    private float targetPitch, targetYaw;
    private float moveDurationTicks;
    private float moveElapsedTicks;
    private String smoothing = "cinematic";

    // FLY_PATH (многоточечный плавный кино-пролёт от ИИ-режиссёра)
    private boolean isPathFlying = false;
    private final List<double[]> pathPoints = new ArrayList<>(); // [x, y, z]
    private float pathDurationTicks = 80f;
    private float pathElapsedTicks = 0f;
    private String pathLookAt = "player"; // "player" | "target" | "fixed"
    private String pathLookTarget = "";
    private boolean pathLoop = false;

    // ORBIT состояние
    private boolean isOrbiting = false;
    private boolean orbitFollowPlayer = false;
    private String orbitTargetPlayer = "";
    private double orbitCenterX, orbitCenterY, orbitCenterZ;
    private double orbitRadius;
    private double orbitSpeed;    // градусы в секунду
    private double orbitHeight;
    private double orbitAngle = 0.0;

    // Текущая позиция и ориентация
    private double currentX, currentY, currentZ;
    private float currentPitch, currentYaw;

    // ─── Ручной режим игрока ───────────────────────────────────────────────────

    public void setManualOverride(boolean override) {
        this.manualOverride = override;
        if (override) {
            exitCameraMode();
            ToastNotifier.showPaused();
        } else {
            ToastNotifier.showResumed();
        }
        ServerPluginBridge.getInstance().sendStateUpdate();
    }

    public boolean isManualOverride() {
        return manualOverride;
    }

    // ─── Команды ───────────────────────────────────────────────────────────────

    public void handleMove(JsonObject packet) {
        if (manualOverride) {
            AiOperatorClient.LOGGER.info("[Camera] MOVE отклонен: включен ручной режим игрока (.cam off)");
            return;
        }
        // All numbers come from the network: require finite values within sane ranges
        double nx = RemoteInput.number(packet, "x", -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD);
        double ny = RemoteInput.number(packet, "y", -4096, 4096);
        double nz = RemoteInput.number(packet, "z", -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD);
        if (Double.isNaN(nx) || Double.isNaN(ny) || Double.isNaN(nz)) {
            AiOperatorClient.LOGGER.warn("[Camera] MOVE отклонён: некорректные координаты");
            return;
        }
        double np = RemoteInput.number(packet, "pitch", -90, 90);
        double nyaw = RemoteInput.number(packet, "yaw", -36000, 36000);
        double nd = RemoteInput.number(packet, "duration", 0.0, 60.0);
        targetX = nx;
        targetY = ny;
        targetZ = nz;
        targetPitch = Double.isNaN(np) ? currentPitch : (float) np;
        targetYaw   = Double.isNaN(nyaw) ? currentYaw : (float) nyaw;
        float duration = Double.isNaN(nd) ? 2.0f : (float) nd;
        smoothing = packet.has("smoothing") && packet.get("smoothing").isJsonPrimitive()
                ? RemoteInput.text(packet.get("smoothing").getAsString(), 32) : "cinematic";
        moveLookAtPlayer = packet.has("look_at_player") && packet.get("look_at_player").isJsonPrimitive()
                && packet.get("look_at_player").getAsBoolean();

        if (!freecamActive && !isMoving && !isOrbiting && !isPathFlying) {
            if (hasPinnedCamera) {
                currentX = pinnedX;
                currentY = pinnedY;
                currentZ = pinnedZ;
                currentPitch = pinnedPitch;
                currentYaw = pinnedYaw;
            } else {
                double[] playerPos = MinecraftBridge.getPlayerPos();
                float[] playerRot = MinecraftBridge.getPlayerRot();
                currentX = playerPos[0];
                currentY = playerPos[1] + 1.62;
                currentZ = playerPos[2];
                currentPitch = playerRot[0];
                currentYaw = playerRot[1];
            }
        }

        startX = currentX; startY = currentY; startZ = currentZ;
        startPitch = currentPitch; startYaw = currentYaw;

        moveDurationTicks = Math.max(1f, duration * 20f);   // секунды → тики
        moveElapsedTicks  = 0f;
        isMoving = true;
        isOrbiting = false;   // Прерываем орбиту если была
        isPathFlying = false;
        announcePlacement = true;

        AiOperatorClient.LOGGER.info("[Camera] MOVE → ({}, {}, {}) за {} сек (lookAtPlayer={})", targetX, targetY, targetZ, duration, moveLookAtPlayer);
    }

    /** Многоточечная плавная кино-анимация от ИИ-агента (Catmull-Rom сплайн + автослежение за игроком!). */
    public void handleFlyPath(JsonObject packet) {
        if (manualOverride) {
            AiOperatorClient.LOGGER.info("[Camera] FLY_PATH отклонен: включен ручной режим игрока (.cam off)");
            return;
        }
        if (!packet.has("points") || !packet.get("points").isJsonArray()) return;
        JsonArray arr = packet.getAsJsonArray("points");
        List<double[]> parsed = new ArrayList<>();
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            double px = RemoteInput.number(o, "x", -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD);
            double py = RemoteInput.number(o, "y", -4096, 4096);
            double pz = RemoteInput.number(o, "z", -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD);
            if (!Double.isNaN(px) && !Double.isNaN(py) && !Double.isNaN(pz)) {
                parsed.add(new double[]{px, py, pz});
            }
        }
        if (parsed.size() < 2) {
            AiOperatorClient.LOGGER.warn("[Camera] FLY_PATH отклонён: нужно минимум 2 точки");
            return;
        }
        double nd = RemoteInput.number(packet, "duration", 0.5, 60.0);
        float durationSec = Double.isNaN(nd) ? 4.5f : (float) nd;

        synchronized (pathPoints) {
            pathPoints.clear();
            pathPoints.addAll(parsed);
        }
        pathDurationTicks = Math.max(10f, durationSec * 20f);
        pathElapsedTicks = 0f;
        pathLookAt = packet.has("look_at") && packet.get("look_at").isJsonPrimitive()
                ? RemoteInput.text(packet.get("look_at").getAsString(), 24).toLowerCase() : "player";
        pathLookTarget = packet.has("look_target") && packet.get("look_target").isJsonPrimitive()
                ? RemoteInput.text(packet.get("look_target").getAsString(), 32) : "";
        pathLoop = packet.has("loop") && packet.get("loop").isJsonPrimitive() && packet.get("loop").getAsBoolean();

        // Ставим начальную точку мгновенно на точку #1, чтобы полёт шёл строго ОТ первой точки!
        double[] first = parsed.get(0);
        currentX = first[0];
        currentY = first[1];
        currentZ = first[2];
        aimCameraAtPathTarget(first, parsed.get(1));

        // Также сохраняем точки в CinemaTimeline, чтобы этот же пролёт можно было отрендерить в повторе (.cam render last path)!
        CinemaTimeline tl = CinemaTimeline.getInstance();
        List<CinemaTimeline.Keyframe> kfs = new ArrayList<>();
        int fovNow = getCameraFov();
        for (int i = 0; i < parsed.size(); i++) {
            double[] p = parsed.get(i);
            double tSec = (durationSec * i) / (parsed.size() - 1);
            float[] aim = computeLookAngles(p[0], p[1], p[2], resolveLookTargetPos(i + 1 < parsed.size() ? parsed.get(i + 1) : p));
            kfs.add(new CinemaTimeline.Keyframe(tSec, p[0], p[1], p[2], aim[0], aim[1], fovNow));
        }
        tl.setKeyframes(kfs);
        tl.setCameraMode(CinemaTimeline.CameraMode.PATH);

        isMoving = false;
        isOrbiting = false;
        isPathFlying = true;
        announcePlacement = true;
        applyPosition();
        AiOperatorClient.LOGGER.info("[Camera] 🎬 FLY_PATH: {} точек за {} сек (lookAt={}, target={}, loop={})",
                parsed.size(), durationSec, pathLookAt, pathLookTarget, pathLoop);
    }

    public void handleOrbit(JsonObject packet) {
        if (manualOverride) {
            AiOperatorClient.LOGGER.info("[Camera] ORBIT отклонен: включен ручной режим игрока (.cam off)");
            return;
        }
        double cx = orbitCenterX, cy = orbitCenterY, cz = orbitCenterZ;
        if (packet.has("center")) {
            var centerElem = packet.get("center");
            if (centerElem.isJsonArray() && centerElem.getAsJsonArray().size() >= 3) {
                var arr = centerElem.getAsJsonArray();
                cx = RemoteInput.number(arr.get(0), -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD);
                cy = RemoteInput.number(arr.get(1), -4096, 4096);
                cz = RemoteInput.number(arr.get(2), -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD);
            } else if (centerElem.isJsonObject()) {
                var obj = centerElem.getAsJsonObject();
                cx = RemoteInput.number(obj, "x", -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD);
                cy = RemoteInput.number(obj, "y", -4096, 4096);
                cz = RemoteInput.number(obj, "z", -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD);
            } else {
                cx = Double.NaN;
            }
        }
        double r = packet.has("radius") ? RemoteInput.number(packet, "radius", 0.5, 500) : 20.0;
        double sp = packet.has("speed") ? RemoteInput.number(packet, "speed", -360, 360) : 15.0;
        double h = packet.has("height") ? RemoteInput.number(packet, "height", -500, 500) : 5.0;
        if (Double.isNaN(cx) || Double.isNaN(cy) || Double.isNaN(cz)
                || Double.isNaN(r) || Double.isNaN(sp) || Double.isNaN(h)) {
            AiOperatorClient.LOGGER.warn("[Camera] ORBIT отклонён: некорректные параметры");
            return;
        }
        orbitCenterX = cx; orbitCenterY = cy; orbitCenterZ = cz;
        orbitRadius = r;
        orbitSpeed  = sp;
        orbitHeight = h;
        orbitFollowPlayer = packet.has("follow_player") && packet.get("follow_player").isJsonPrimitive()
                && packet.get("follow_player").getAsBoolean();
        orbitTargetPlayer = packet.has("target_player") && packet.get("target_player").isJsonPrimitive()
                ? RemoteInput.text(packet.get("target_player").getAsString(), 32) : "";

        orbitAngle = Math.toDegrees(Math.atan2(currentZ - orbitCenterZ, currentX - orbitCenterX));
        isOrbiting = true;
        isMoving = false;
        isPathFlying = false;

        AiOperatorClient.LOGGER.info("[Camera] ORBIT вокруг ({}, {}, {}) R={} speed={}°/s follow={} target='{}'",
                orbitCenterX, orbitCenterY, orbitCenterZ, orbitRadius, orbitSpeed, orbitFollowPlayer, orbitTargetPlayer);
    }

    public void handleReturnToPlayer() {
        setPresetBehind();
    }

    public void setPresetBehind() {
        double[] p = MinecraftBridge.getPlayerPos();
        float[] r = MinecraftBridge.getPlayerRot();
        double yawRad = Math.toRadians(r[1]);
        double lookX = -Math.sin(yawRad);
        double lookZ = Math.cos(yawRad);

        targetX = p[0] - lookX * 3.5;
        targetY = p[1] + 2.0;
        targetZ = p[2] - lookZ * 3.5;
        targetPitch = 12f;
        targetYaw = r[1];
        startMoveTransition(15f);
        AiOperatorClient.LOGGER.info("[Camera] Пресет 'сзади': ({}, {}, {})", targetX, targetY, targetZ);
    }

    public void setPresetFront() {
        double[] p = MinecraftBridge.getPlayerPos();
        float[] r = MinecraftBridge.getPlayerRot();
        double yawRad = Math.toRadians(r[1]);
        double lookX = -Math.sin(yawRad);
        double lookZ = Math.cos(yawRad);

        targetX = p[0] + lookX * 3.5;
        targetY = p[1] + 1.6;
        targetZ = p[2] + lookZ * 3.5;
        targetPitch = 5f;
        targetYaw = (r[1] + 180f) % 360f;
        startMoveTransition(15f);
        AiOperatorClient.LOGGER.info("[Camera] Пресет 'спереди': ({}, {}, {})", targetX, targetY, targetZ);
    }

    public void setPresetSide(boolean rightSide) {
        double[] p = MinecraftBridge.getPlayerPos();
        float[] r = MinecraftBridge.getPlayerRot();
        double yawRad = Math.toRadians(r[1]);
        double perpX = rightSide ? Math.cos(yawRad) : -Math.cos(yawRad);
        double perpZ = rightSide ? Math.sin(yawRad) : -Math.sin(yawRad);

        targetX = p[0] + perpX * 3.5;
        targetY = p[1] + 1.8;
        targetZ = p[2] + perpZ * 3.5;
        targetPitch = 8f;
        targetYaw = rightSide ? (r[1] - 90f) : (r[1] + 90f);
        startMoveTransition(15f);
        AiOperatorClient.LOGGER.info("[Camera] Пресет 'сбоку': ({}, {}, {})", targetX, targetY, targetZ);
    }

    public void setPresetTop() {
        double[] p = MinecraftBridge.getPlayerPos();
        float[] r = MinecraftBridge.getPlayerRot();
        double yawRad = Math.toRadians(r[1]);
        double lookX = -Math.sin(yawRad);
        double lookZ = Math.cos(yawRad);

        targetX = p[0] - lookX * 4.0;
        targetY = p[1] + 8.0;
        targetZ = p[2] - lookZ * 4.0;
        targetPitch = 45f;
        targetYaw = r[1];
        startMoveTransition(20f);
        AiOperatorClient.LOGGER.info("[Camera] Пресет 'сверху': ({}, {}, {})", targetX, targetY, targetZ);
    }

    public void moveToPosition(double x, double y, double z, float pitch, float yaw, float durationSec) {
        if (!RemoteInput.inRange(x, -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD)
                || !RemoteInput.inRange(y, -4096, 4096)
                || !RemoteInput.inRange(z, -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD)
                || !Float.isFinite(pitch) || !Float.isFinite(yaw)) {
            AiOperatorClient.LOGGER.warn("[Camera] moveToPosition отклонён: некорректные координаты");
            return;
        }
        pitch = Math.max(-90f, Math.min(90f, pitch));
        durationSec = Float.isFinite(durationSec) ? Math.max(0.05f, Math.min(60f, durationSec)) : 2.0f;
        targetX = x;
        targetY = y;
        targetZ = z;
        targetPitch = pitch;
        targetYaw = yaw;
        smoothing = "cinematic";
        startMoveTransition(durationSec * 20f);
        AiOperatorClient.LOGGER.info("[Camera] Перемещение к ({}, {}, {}) за {} сек", x, y, z, durationSec);
    }

    public void setPositionImmediate(double x, double y, double z, float pitch, float yaw) {
        currentX = x;
        currentY = y;
        currentZ = z;
        currentPitch = pitch;
        currentYaw = yaw;
        isMoving = false;
        isOrbiting = false;
        applyPosition();
        AiOperatorClient.LOGGER.info("[Camera] Мгновенная позиция ({}, {}, {})", x, y, z);
    }

    private void startMoveTransition(float ticks) {
        announcePlacement = false;
        if (startX == 0 && startY == 0 && startZ == 0) {
            double[] p = MinecraftBridge.getPlayerPos();
            float[] r = MinecraftBridge.getPlayerRot();
            currentX = p[0]; currentY = p[1]; currentZ = p[2];
            currentPitch = r[0]; currentYaw = r[1];
        }
        startX = currentX; startY = currentY; startZ = currentZ;
        startPitch = currentPitch; startYaw = currentYaw;
        moveDurationTicks = Math.max(ticks, 1f);
        moveElapsedTicks = 0f;
        isMoving = true;
        isOrbiting = false;
    }

    public boolean togglePlayerControl() {
        try {
            if (!FabricLoader.getInstance().isModLoaded("freecam")) return false;
            Class<?> freecamClass = Class.forName("net.xolt.freecam.Freecam");
            if (!(boolean) freecamClass.getMethod("isEnabled").invoke(null)) {
                freecamClass.getMethod("toggle").invoke(null);
            }
            freecamClass.getMethod("switchControls").invoke(null);
            return (boolean) freecamClass.getMethod("isPlayerControlEnabled").invoke(null);
        } catch (Exception e) {
            return false;
        }
    }

    public void handleSetFov(JsonObject packet) {
        double fovD = RemoteInput.number(packet, "fov", 1, 360);
        if (Double.isNaN(fovD)) return;
        float fov = (float) fovD;
        fov = Math.max(30f, Math.min(110f, fov));
        setCameraFov((int) fov);
        AiOperatorClient.LOGGER.info("[Camera] SET_FOV → {}°", fov);
    }

    public void handleSetShader(JsonObject packet) {
        String shaderpack = packet.has("shaderpack") && packet.get("shaderpack").isJsonPrimitive()
                ? packet.get("shaderpack").getAsString() : "none";
        String profile    = packet.has("profile") && packet.get("profile").isJsonPrimitive()
                ? RemoteInput.text(packet.get("profile").getAsString(), 32) : "Medium";
        if (!RemoteInput.validShaderpack(shaderpack)) {
            AiOperatorClient.LOGGER.warn("[Camera] SET_SHADER отклонён: недопустимое имя шейдерпака");
            return;
        }

        String applied = IrisShaderBridge.applyShaderPack(shaderpack);
        if (applied != null) {
            currentShader = applied;
            AiOperatorClient.LOGGER.info("[Camera] SET_SHADER → {} ({})", applied, profile);
        } else {
            AiOperatorClient.LOGGER.warn("[Camera] Iris не установлен! Смена шейдеров недоступна.");
        }
    }

    public void exitCameraMode() {
        // Сбрасываем превью, иначе tick() снова включит Freecam (.cam off / стоп-кран во время peek)
        isPeeking = false;
        peekEndMs = 0L;
        isMoving = false;
        isOrbiting = false;
        isPathFlying = false;
        // Отменяем уже поставленные в очередь applyPosition(), иначе они снова включат Freecam
        cameraGeneration++;
        // tick() идёт в своём потоке, а Freecam переключать нужно в игровом
        MinecraftBridge.execute(() -> {
            try {
                if (FabricLoader.getInstance().isModLoaded("freecam")) {
                    Class<?> freecamClass = Class.forName("net.xolt.freecam.Freecam");
                    boolean isEnabled = (boolean) freecamClass.getMethod("isEnabled").invoke(null);
                    if (isEnabled) {
                        freecamClass.getMethod("toggle").invoke(null);
                    }
                }
            } catch (Exception ignored) {}
            freecamActive = false;
            restorePlayerFov();
            AiOperatorClient.LOGGER.info("[Camera] Выход из режима свободной камеры.");
        });
    }

    public void handleEmergencyStop(JsonObject packet) {
        isMoving = false;
        isOrbiting = false;
        hasPinnedCamera = false;
        exitCameraMode();
        ToastNotifier.showEmergencyStop();
        MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§c🛑 СТОП-КРАН активирован! Свободная камера отключена, вы вернулись к персонажу.");
        ServerPluginBridge.getInstance().sendStateUpdate();
        AiOperatorClient.LOGGER.warn("[Camera] 🚨 EMERGENCY STOP! Свободная камера отключена, возврат игроку.");
    }

    public void startRecording() {
        ReplayRecorder.start(getPreviewPosition(), getPreviewRotation());
        isRecording = true;
        if (recordingStartMs == 0L) {
            recordingStartMs = System.currentTimeMillis();
        }
        ToastNotifier.showRecordingStarted(ObsLocalBridge.getInstance().isConnected() ? "OBS" : null);
        ServerPluginBridge.getInstance().sendStateUpdate();
        AiOperatorClient.LOGGER.info("[Camera] 🔴 Запись начата.");
    }

    public void stopRecording() {
        ReplayRecorder.stop();
        isRecording = false;
        recordingStartMs = 0L;
        ToastNotifier.showRecordingStopped();
        ServerPluginBridge.getInstance().sendStateUpdate();
        AiOperatorClient.LOGGER.info("[Camera] ⬛ Запись остановлена.");
    }

    // ─── Точка камеры (.cam set) и быстрый предпросмотр кадра (.cam peek) ──────

    /** Ставит маркер камеры на текущих координатах игрока (игрок продолжает играть от 1-го лица). */
    public void pinCameraAtPlayer() {
        exitCameraMode();
        double[] p = MinecraftBridge.getPlayerPos();
        float[] r = MinecraftBridge.getPlayerRot();
        pinnedX = p[0];
        pinnedY = p[1] + 1.62;
        pinnedZ = p[2];
        pinnedPitch = r[0];
        pinnedYaw = r[1];
        hasPinnedCamera = true;
        currentX = pinnedX;
        currentY = pinnedY;
        currentZ = pinnedZ;
        currentPitch = pinnedPitch;
        currentYaw = pinnedYaw;
        ReplayRecorder.recordCameraMove(new double[]{pinnedX, pinnedY, pinnedZ}, new float[]{pinnedPitch, pinnedYaw});
        AiOperatorClient.LOGGER.info("[Camera] Точка камеры установлена на ({}, {}, {})", pinnedX, pinnedY, pinnedZ);
    }

    /** Ставит маркер камеры в заданных координатах, не переключая вид игрока (.cam tp). */
    public void pinCameraAt(double x, double y, double z, float pitch, float yaw) {
        exitCameraMode();
        setPinnedCamera(x, y, z, pitch, yaw);
        ReplayRecorder.recordCameraMove(new double[]{x, y, z}, new float[]{pitch, yaw});
        AiOperatorClient.LOGGER.info("[Camera] Точка камеры установлена на ({}, {}, {})", x, y, z);
    }

    /** Обновляет сохранённую точку камеры без выхода из текущего режима (используется ReplayPlayer). */
    public void setPinnedCamera(double x, double y, double z, float pitch, float yaw) {
        currentX = pinnedX = x;
        currentY = pinnedY = y;
        currentZ = pinnedZ = z;
        currentPitch = pinnedPitch = pitch;
        currentYaw = pinnedYaw = yaw;
        hasPinnedCamera = true;
    }

    /** Убирает поставленную камеру (3D-модель камеры в мире сразу исчезает). */
    public void clearPinnedCamera() {
        hasPinnedCamera = false;
        exitCameraMode();
        AiOperatorClient.LOGGER.info("[Camera] Поставленная камера убрана.");
    }

    /** Временно переключает взгляд на координаты камеры на durationSec секунд, затем возвращает к игре. */
    public boolean toggleOrStartPeek(float durationSec) {
        if (isPeeking) {
            stopPeek();
            return false;
        }
        double[] pos = getPreviewPosition();
        float[] rot = getPreviewRotation();
        float clampedSec = Float.isFinite(durationSec) ? Math.max(1.0f, Math.min(30.0f, durationSec)) : 4.0f;

        isPeeking = true;
        peekEndMs = System.currentTimeMillis() + (long) (clampedSec * 1000f);

        currentX = pos[0];
        currentY = pos[1];
        currentZ = pos[2];
        currentPitch = rot[0];
        currentYaw = rot[1];
        applyPosition();
        ToastNotifier.showCameraMode("Превью кадра (" + Math.round(clampedSec) + "с)");
        return true;
    }

    public void stopPeek() {
        if (!isPeeking) return;
        // Всегда возвращаем к персонажу, даже если Freecam был включён до превью (.cam tp / пресеты)
        exitCameraMode();
        AiOperatorClient.LOGGER.info("[Camera] Выход из превью кадра → возврат к игроку.");
    }

    public boolean isPeeking() {
        return isPeeking;
    }

    public float getPeekRemainingSec() {
        if (!isPeeking) return 0f;
        return Math.max(0f, (peekEndMs - System.currentTimeMillis()) / 1000f);
    }

    // ─── Tick ──────────────────────────────────────────────────────────────────

    public void tick() {
        ReplayRecorder.tick(); // до проверки мира, чтобы закрыть файл после выхода с сервера
        if (!MinecraftBridge.isPlayerInWorld()) return;

        // Freecam могли выключить его же клавишей — тогда тоже возвращаем FOV игрока
        if (savedPlayerFov != null) {
            MinecraftBridge.execute(() -> {
                try {
                    Class<?> freecamClass = Class.forName("net.xolt.freecam.Freecam");
                    if (!(boolean) freecamClass.getMethod("isEnabled").invoke(null)) restorePlayerFov();
                } catch (Exception ignored) {}
            });
        }

        if (isPeeking) {
            if (System.currentTimeMillis() >= peekEndMs) {
                stopPeek();
            } else {
                applyPosition();
            }
            return;
        }

        if (isPathFlying) {
            tickPath();
        } else if (isMoving) {
            tickMove();
        } else if (isOrbiting) {
            tickOrbit();
        }
    }

    private void tickPath() {
        List<double[]> pts;
        synchronized (pathPoints) {
            if (pathPoints.size() < 2) {
                isPathFlying = false;
                return;
            }
            pts = new ArrayList<>(pathPoints);
        }

        pathElapsedTicks++;
        float rawT = Math.min(pathElapsedTicks / pathDurationTicks, 1.0f);
        float smoothT = easeInOutCubic(rawT);

        int lastIdx = pts.size() - 1;
        double scaled = smoothT * lastIdx;
        int seg = Math.min(lastIdx - 1, (int) Math.floor(scaled));
        double localT = scaled - seg;

        double[] p0 = pts.get(Math.max(0, seg - 1));
        double[] p1 = pts.get(seg);
        double[] p2 = pts.get(Math.min(lastIdx, seg + 1));
        double[] p3 = pts.get(Math.min(lastIdx, seg + 2));

        currentX = catmullRom(p0[0], p1[0], p2[0], p3[0], localT);
        currentY = catmullRom(p0[1], p1[1], p2[1], p3[1], localT);
        currentZ = catmullRom(p0[2], p1[2], p2[2], p3[2], localT);

        aimCameraAtPathTarget(new double[]{currentX, currentY, currentZ}, p2);
        applyPosition();

        if (rawT >= 1.0f) {
            if (pathLoop) {
                pathElapsedTicks = 0f;
            } else {
                isPathFlying = false;
                AiOperatorClient.LOGGER.info("[Camera] 🎬 FLY_PATH завершён.");
                if (announcePlacement) {
                    announcePlacement = false;
                    onAiCameraPlaced();
                }
            }
        }
    }

    private void aimCameraAtPathTarget(double[] camPos, double[] nextWaypoint) {
        double[] lookPos = resolveLookTargetPos(nextWaypoint);
        float[] aim = computeLookAngles(camPos[0], camPos[1], camPos[2], lookPos);
        currentPitch = aim[0];
        currentYaw = aim[1];
    }

    private double[] resolveLookTargetPos(double[] fallbackPoint) {
        if ("fixed".equals(pathLookAt)) {
            return fallbackPoint;
        }
        if ("target".equals(pathLookAt) && !pathLookTarget.isBlank()) {
            double[] other = findNearbyPlayerPos(pathLookTarget);
            if (other != null) {
                return new double[]{other[0], other[1] + 1.35, other[2]};
            }
        }
        double[] p = MinecraftBridge.getPlayerPos();
        return new double[]{p[0], p[1] + 1.35, p[2]};
    }

    private static float[] computeLookAngles(double cx, double cy, double cz, double[] target) {
        double dx = target[0] - cx;
        double dy = target[1] - cy;
        double dz = target[2] - cz;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        if (horiz < 0.001 && Math.abs(dy) < 0.001) {
            return new float[]{0f, 0f};
        }
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.max(-89f, Math.min(89f, -Math.toDegrees(Math.atan2(dy, Math.max(0.001, horiz)))));
        return new float[]{pitch, yaw};
    }

    private static double[] findNearbyPlayerPos(String query) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.level == null || query == null || query.isBlank()) return null;
            String q = query.trim().toLowerCase();
            for (var p : mc.level.players()) {
                String n = p.getScoreboardName();
                if (n != null && n.equalsIgnoreCase(q)) {
                    return new double[]{p.getX(), p.getY(), p.getZ()};
                }
            }
            for (var p : mc.level.players()) {
                String n = p.getScoreboardName();
                if (n != null && n.toLowerCase().contains(q)) {
                    return new double[]{p.getX(), p.getY(), p.getZ()};
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static double catmullRom(double p0, double p1, double p2, double p3, double t) {
        double t2 = t * t;
        double t3 = t2 * t;
        return 0.5 * (
                (2.0 * p1)
                + (-p0 + p2) * t
                + (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t2
                + (-p0 + 3.0 * p1 - 3.0 * p2 + p3) * t3
        );
    }

    private void tickMove() {
        moveElapsedTicks++;
        float t = Math.min(moveElapsedTicks / moveDurationTicks, 1.0f);

        float smoothT = switch (smoothing) {
            case "cinematic" -> easeInOutCubic(t);
            case "linear"    -> t;
            case "ease_in"   -> t * t;
            case "ease_out"  -> 1 - (1 - t) * (1 - t);
            default          -> easeInOutCubic(t);
        };

        currentX = lerp(startX, targetX, smoothT);
        currentY = lerp(startY, targetY, smoothT);
        currentZ = lerp(startZ, targetZ, smoothT);
        if (moveLookAtPlayer) {
            double[] p = MinecraftBridge.getPlayerPos();
            float[] aim = computeLookAngles(currentX, currentY, currentZ, new double[]{p[0], p[1] + 1.35, p[2]});
            currentPitch = aim[0];
            currentYaw = aim[1];
        } else {
            currentPitch = (float) lerp(startPitch, targetPitch, smoothT);
            currentYaw   = lerpAngle(startYaw, targetYaw, smoothT);
        }

        applyPosition();

        if (t >= 1.0f) {
            isMoving = false;
            AiOperatorClient.LOGGER.debug("[Camera] MOVE завершено.");
            if (announcePlacement) {
                announcePlacement = false;
                onAiCameraPlaced();
            }
        }
    }

    /** ИИ поставил камеру: сообщаем в чат и, если запись не идёт, возвращаем вид игроку. */
    private void onAiCameraPlaced() {
        boolean recording = isRecording || ObsLocalBridge.getInstance().isRecording();
        if (!recording) {
            exitCameraMode(); // точка камеры сохраняется, посмотреть можно через .cam peek
        }
        String coords = Math.round(currentX) + ", " + Math.round(currentY) + ", " + Math.round(currentZ);
        MinecraftBridge.printChatMessage(MinecraftBridge.CHAT_PREFIX + "§a📍 Камера поставлена (" + coords + "). "
                + (recording ? "§7Идёт запись — вы можете свободно передвигаться."
                             : "§7Можете свободно передвигаться, посмотреть кадр: .cam peek"));
    }

    private void tickOrbit() {
        // Если включено слежение за игроком — плавно двигаем центр орбиты вслед за выбранным персонажем!
        if (orbitFollowPlayer) {
            double[] liveTarget = !orbitTargetPlayer.isBlank()
                    ? findNearbyPlayerPos(orbitTargetPlayer)
                    : MinecraftBridge.getPlayerPos();
            if (liveTarget != null) {
                orbitCenterX = lerp(orbitCenterX, liveTarget[0], 0.2f);
                orbitCenterY = lerp(orbitCenterY, liveTarget[1], 0.2f);
                orbitCenterZ = lerp(orbitCenterZ, liveTarget[2], 0.2f);
            }
        }

        orbitAngle += orbitSpeed / 20.0;
        if (orbitAngle >= 360.0) orbitAngle -= 360.0;

        double radAngle = Math.toRadians(orbitAngle);
        currentX = orbitCenterX + orbitRadius * Math.cos(radAngle);
        currentY = orbitCenterY + orbitHeight;
        currentZ = orbitCenterZ + orbitRadius * Math.sin(radAngle);

        double dx = orbitCenterX - currentX;
        double dy = (orbitCenterY + 1.35) - currentY;
        double dz = orbitCenterZ - currentZ;
        currentYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        double dist = Math.sqrt(dx * dx + dz * dz);
        currentPitch = (float) -Math.toDegrees(Math.atan2(dy, Math.max(0.001, dist)));

        applyPosition();
    }

    private void applyPosition() {
        pinnedX = currentX;
        pinnedY = currentY;
        pinnedZ = currentZ;
        pinnedPitch = currentPitch;
        pinnedYaw = currentYaw;
        hasPinnedCamera = true;
        if (ReplayRecorder.isClipMarked() && !ReplayPlayer.getInstance().isActive()) {
            ReplayRecorder.recordCameraMove(
                    new double[]{currentX, currentY, currentZ},
                    new float[]{currentPitch, currentYaw}
            );
        }
        int generation = cameraGeneration;
        MinecraftBridge.execute(() -> {
            if (generation != cameraGeneration) return; // из режима камеры уже вышли
            tryApplyViaFreecam(currentX, currentY, currentZ, currentPitch, currentYaw);
        });
    }

    /**
     * Управляет FreeCamera через reflection API Freecam мода.
     * Freecam 1.5.x: net.xolt.freecam.Freecam + FreecamPosition
     */
    private boolean tryApplyViaFreecam(double x, double y, double z, float pitch, float yaw) {
        try {
            if (!FabricLoader.getInstance().isModLoaded("freecam")) return false;

            Class<?> freecamClass = Class.forName("net.xolt.freecam.Freecam");

            // 1. Активируем Freecam если ещё не активен (статический метод isEnabled())
            boolean isActive = (boolean) freecamClass.getMethod("isEnabled").invoke(null);
            if (!isActive) {
                freecamClass.getMethod("toggle").invoke(null);
                freecamActive = true;
                AiOperatorClient.LOGGER.info("[Camera] Freecam активирован автоматически!");
            } else {
                freecamActive = true;
            }

            applyCameraFov();

            // 2. Убеждаемся, что управление остаётся у игрока (чтобы игрок мог ходить/бегать/играть)
            boolean isPlayerControl = (boolean) freecamClass.getMethod("isPlayerControlEnabled").invoke(null);
            if (!isPlayerControl) {
                freecamClass.getMethod("switchControls").invoke(null);
                AiOperatorClient.LOGGER.info("[Camera] Управление переключено на игрока (камера автономна)!");
            }

            // 3. Создаём FreecamPosition и передаём в Freecam.moveToPosition
            Class<?> posClass = Class.forName("net.xolt.freecam.util.FreecamPosition");
            Object player = MinecraftBridge.getPlayer();
            Object posObj = null;
            for (var ctor : posClass.getConstructors()) {
                if (ctor.getParameterCount() == 1) {
                    posObj = ctor.newInstance(player);
                    break;
                }
            }

            if (posObj != null) {
                posClass.getField("x").setDouble(posObj, x);
                posClass.getField("y").setDouble(posObj, y);
                posClass.getField("z").setDouble(posObj, z);
                posClass.getField("pitch").setFloat(posObj, pitch);
                posClass.getField("yaw").setFloat(posObj, yaw);

                var moveToPosMethod = freecamClass.getMethod("moveToPosition", posClass);
                moveToPosMethod.invoke(null, posObj);
                return true;
            }
        } catch (ClassNotFoundException e) {
            // Freecam не установлен
        } catch (Exception e) {
            AiOperatorClient.LOGGER.debug("[Camera] Freecam reflection: {}", e.getMessage());
        }
        return false;
    }

    // ─── Геттеры ───────────────────────────────────────────────────────────────

    public double[] getCurrentPosition() {
        if (!isMoving && !isOrbiting && !isPathFlying && !freecamActive) {
            if (hasPinnedCamera) {
                return new double[]{pinnedX, pinnedY, pinnedZ};
            }
            double[] p = MinecraftBridge.getPlayerPos();
            currentX = p[0];
            currentY = p[1] + 1.62;
            currentZ = p[2];
        }
        return new double[]{currentX, currentY, currentZ};
    }

    public float[] getCurrentRotation() {
        if (!isMoving && !isOrbiting && !isPathFlying && !freecamActive) {
            if (hasPinnedCamera) {
                return new float[]{pinnedPitch, pinnedYaw};
            }
            float[] r = MinecraftBridge.getPlayerRot();
            currentPitch = r[0];
            currentYaw   = r[1];
        }
        return new float[]{currentPitch, currentYaw};
    }

    /** Позиция для мини-окошка превью-радара (сохраняет точку камеры даже на паузе .cam off). */
    public double[] getPreviewPosition() {
        if (isMoving || isOrbiting || isPathFlying || freecamActive || isPeeking) {
            return new double[]{currentX, currentY, currentZ};
        }
        if (hasPinnedCamera) {
            return new double[]{pinnedX, pinnedY, pinnedZ};
        }
        return MinecraftBridge.getPlayerPos();
    }

    /** Углы взгляда для мини-окошка превью-радара. */
    public float[] getPreviewRotation() {
        if (isMoving || isOrbiting || isPathFlying || freecamActive || isPeeking) {
            return new float[]{currentPitch, currentYaw};
        }
        if (hasPinnedCamera) {
            return new float[]{pinnedPitch, pinnedYaw};
        }
        return MinecraftBridge.getPlayerRot();
    }

    public long getRecordingElapsedSec() {
        long obsSec = ObsLocalBridge.getInstance().getRecordingElapsedSec();
        if (obsSec > 0L) return obsSec;
        if (isRecording && recordingStartMs > 0L) {
            return (System.currentTimeMillis() - recordingStartMs) / 1000L;
        }
        return 0L;
    }

    public boolean isMoving()        { return isMoving || isPathFlying; }
    public boolean isOrbiting()      { return isOrbiting; }
    public boolean hasPinnedCamera() { return hasPinnedCamera; }
    public boolean isRecording()     { return isRecording; }
    public boolean isFreecamActive() { return freecamActive; }
    public String getCurrentShader() { return currentShader; }

    // ─── Math Helpers ──────────────────────────────────────────────────────────

    private static double lerp(double a, double b, float t) {
        return a + (b - a) * t;
    }

    private static float lerpAngle(float a, float b, float t) {
        float diff = b - a;
        while (diff >  180f) diff -= 360f;
        while (diff < -180f) diff += 360f;
        return a + diff * t;
    }

    private static float easeInOutCubic(float t) {
        return t < 0.5f
                ? 4 * t * t * t
                : 1 - (float) Math.pow(-2 * t + 2, 3) / 2;
    }
}
