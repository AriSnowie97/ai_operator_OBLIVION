package dev.aioperator.obvilion;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;

/**
 * CameraWorldRenderer — рендер 3D-модели кинокамеры «ИИ Оператор OBLIVION» в стиле Minecraft.
 *
 * Появляется в мире ТОЛЬКО когда камера поставлена (.cam set / .cam tp / ракурсы / орбита / ИИ),
 * автоматически прячется во время .cam peek, в режиме повтора (.cam play) и если зритель
 * находится прямо внутри камеры (< 0.9 блока), чтобы не перекрывать обзор.
 */
public final class CameraWorldRenderer {

    private static final CameraWorldRenderer INSTANCE = new CameraWorldRenderer();

    private static final Identifier CAMERA_TEXTURE =
            Identifier.fromNamespaceAndPath("aioperator", "textures/entity/oblivion_camera.png");

    // 1 Minecraft-пиксель = 1/16 блока
    private static final float PX = 1.0f / 16.0f;

    // Индексы 16x16 тайлов на 64x64 текстуре (u0, v0, u1, v1)
    private static final float[] UV_CHASSIS  = tile(0, 0); // тёмный обсидиановый корпус
    private static final float[] UV_SIDE     = tile(1, 0); // боковая панель с фиолетовой полосой OBLIVION
    private static final float[] UV_BARREL   = tile(2, 0); // рифлёный тубус объектива
    private static final float[] UV_LENS     = tile(3, 0); // сапфировое стекло объектива с бликом
    private static final float[] UV_REEL     = tile(0, 1); // кинокатушка (бобины сверху)
    private static final float[] UV_LCD      = tile(1, 1); // откидной мини-экран видоискателя
    private static final float[] UV_LED_RED  = tile(2, 1); // горящий красный REC-индикатор
    private static final float[] UV_LED_PURP = tile(3, 1); // светящийся фиолетовый индикатор OBLIVION
    private static final float[] UV_CARBON   = tile(0, 2); // матовая бленда и наглазник
    private static final float[] UV_TRIPOD   = tile(1, 2); // тренога с фиолетовым кольцом

    private volatile OperatorWebSocketClient wsClient;
    private volatile boolean enabled = true;
    private volatile boolean registered = false;

    private CameraWorldRenderer() {}

    public static CameraWorldRenderer getInstance() {
        return INSTANCE;
    }

    public void register(OperatorWebSocketClient wsClient) {
        this.wsClient = wsClient;
        if (registered) return;
        registered = true;
        LevelRenderEvents.COLLECT_SUBMITS.register(this::onCollectSubmits);
        AiOperatorClient.LOGGER.info("[Camera3D] 3D-модель камеры OBLIVION зарегистрирована.");
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean toggle() {
        this.enabled = !this.enabled;
        return this.enabled;
    }

    private void onCollectSubmits(LevelRenderContext ctx) {
        if (!enabled || wsClient == null) return;
        if (ReplayPlayer.getInstance().isActive()) return;

        CameraController cam = wsClient.getCameraController();
        if (cam == null) return;

        // Показываем модель ТОЛЬКО когда камера реально куда-то поставлена или летит
        if (!cam.hasPinnedCamera() && !cam.isMoving() && !cam.isOrbiting()) return;
        // Прячем во время предпросмотра .cam peek (мы смотрим глазами самой камеры)
        if (cam.isPeeking()) return;

        if (ctx.levelState() == null || ctx.levelState().cameraRenderState == null) return;
        Vec3 viewPos = ctx.levelState().cameraRenderState.pos;
        if (viewPos == null) return;

        double[] camPos = cam.getPreviewPosition();
        float[] camRot = cam.getPreviewRotation();
        double dx = camPos[0] - viewPos.x;
        double dy = camPos[1] - viewPos.y;
        double dz = camPos[2] - viewPos.z;
        double distSq = dx * dx + dy * dy + dz * dz;

        // Если зритель смотрит прямо из точки камеры (< 0.85 блока) или слишком далеко (> 160 блоков) — не рисуем
        if (distSq < 0.72 || distSq > 160.0 * 160.0) return;

        boolean recording = cam.isRecording() || ObsLocalBridge.getInstance().isRecording();
        long nowMs = System.currentTimeMillis();
        boolean blinkOn = ((nowMs / 500L) % 2L) == 0L;
        float reelAngleDeg = recording ? ((nowMs % 4000L) / 4000.0f) * 360.0f : 0.0f;
        float hoverBob = (cam.isMoving() || cam.isOrbiting())
                ? (float) Math.sin(nowMs / 350.0) * 0.03f
                : 0.0f;

        int bodyLight = resolveWorldLight(camPos[0], camPos[1], camPos[2]);
        int glowLight = LightCoordsUtil.FULL_BRIGHT;

        PoseStack poseStack = ctx.poseStack();
        SubmitNodeCollector collector = ctx.submitNodeCollector();
        if (poseStack == null || collector == null) return;

        float pitch = camRot[0];
        float yaw = camRot[1];

        RenderType solidType = RenderTypes.entitySolid(CAMERA_TEXTURE);

        // ── 1. Штатив / стойка (вращается только по yaw, стоит вертикально) ──────
        poseStack.pushPose();
        poseStack.translate(dx, dy + hoverBob, dz);
        poseStack.mulPose(Axis.YP.rotationDegrees(-yaw));

        collector.submitCustomGeometry(poseStack, solidType, (pose, vc) -> {
            // Шарнирная головка под камерой
            drawBox(pose, vc, -1.6f, -5.2f, -1.6f, 1.6f, -3.5f, 1.6f, bodyLight,
                    UV_TRIPOD, UV_TRIPOD, UV_CHASSIS, UV_CHASSIS, UV_TRIPOD, UV_TRIPOD);
        });

        // Три ножки треноги (разведены под 120°)
        float[] legAngles = {0f, 120f, 240f};
        for (float legYaw : legAngles) {
            poseStack.pushPose();
            poseStack.translate(0.0, -4.8 * PX, 0.0);
            poseStack.mulPose(Axis.YP.rotationDegrees(legYaw));
            poseStack.mulPose(Axis.XP.rotationDegrees(22.0f));
            collector.submitCustomGeometry(poseStack, solidType, (pose, vc) ->
                    drawBox(pose, vc, -0.55f, -7.2f, -0.55f, 0.55f, 0.0f, 0.55f, bodyLight,
                            UV_TRIPOD, UV_TRIPOD, UV_CARBON, UV_CARBON, UV_TRIPOD, UV_TRIPOD)
            );
            poseStack.popPose();
        }
        poseStack.popPose();

        // ── 2. Голова кинокамеры (поворачивается по yaw и pitch вслед за взглядом) ─
        poseStack.pushPose();
        poseStack.translate(dx, dy + hoverBob, dz);
        poseStack.mulPose(Axis.YP.rotationDegrees(-yaw));
        poseStack.mulPose(Axis.XP.rotationDegrees(pitch));

        // 2а. Корпус, объектив, бленда, наглазник и откидной экран
        collector.submitCustomGeometry(poseStack, solidType, (pose, vc) -> {
            // Главный корпус камеры (9 × 7 × 11 px)
            drawBox(pose, vc, -4.5f, -3.5f, -5.5f, 4.5f, 3.5f, 5.5f, bodyLight,
                    UV_CHASSIS, UV_CHASSIS, UV_CHASSIS, UV_CHASSIS, UV_SIDE, UV_SIDE);

            // Рифлёный тубус объектива (5 × 5 × 3 px, смотрит в +Z)
            drawBox(pose, vc, -2.5f, -2.5f, 5.5f, 2.5f, 2.5f, 8.5f, bodyLight,
                    UV_LENS, UV_CARBON, UV_BARREL, UV_BARREL, UV_BARREL, UV_BARREL);

            // Сапфировое стекло объектива (чуть утоплено, но ярко поблёскивает)
            drawBox(pose, vc, -2.0f, -2.0f, 8.3f, 2.0f, 2.0f, 8.8f, glowLight,
                    UV_LENS, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON);

            // Кино-бленда (Matte Box) вокруг объектива: 4 тонкие створки
            drawBox(pose, vc, -3.8f,  2.5f, 8.4f,  3.8f,  3.4f, 10.6f, bodyLight,
                    UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON); // верх
            drawBox(pose, vc, -3.8f, -3.4f, 8.4f,  3.8f, -2.5f, 10.6f, bodyLight,
                    UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON); // низ
            drawBox(pose, vc,  2.9f, -3.4f, 8.4f,  3.8f,  3.4f, 10.6f, bodyLight,
                    UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON); // лев
            drawBox(pose, vc, -3.8f, -3.4f, 8.4f, -2.9f,  3.4f, 10.6f, bodyLight,
                    UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON); // прав

            // Задний окуляр видоискателя (смотрит в -Z)
            drawBox(pose, vc, -1.6f, -1.4f, -7.8f, 1.6f, 1.4f, -5.5f, bodyLight,
                    UV_CARBON, UV_LENS, UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON);

            // Светящийся Tally LED сверху спереди (мигает красным при записи, фиолетовый в ожидании)
            float[] ledUv = recording ? (blinkOn ? UV_LED_RED : UV_CARBON) : UV_LED_PURP;
            int ledLight = (recording && !blinkOn) ? bodyLight : glowLight;
            drawBox(pose, vc, -1.1f, 3.5f, 4.0f, 1.1f, 5.0f, 5.5f, ledLight,
                    ledUv, ledUv, ledUv, UV_CARBON, ledUv, ledUv);
        });

        // 2б. Две классические кино-бобины сверху (плавно крутятся при записи!)
        float[] reelCentersZ = {-2.8f, 1.6f};
        for (float rz : reelCentersZ) {
            poseStack.pushPose();
            poseStack.translate(0.0, 5.8 * PX, rz * PX);
            if (reelAngleDeg != 0.0f) {
                poseStack.mulPose(Axis.XP.rotationDegrees(reelAngleDeg));
            }
            collector.submitCustomGeometry(poseStack, solidType, (pose, vc) ->
                    drawBox(pose, vc, -1.3f, -2.3f, -2.3f, 1.3f, 2.3f, 2.3f, bodyLight,
                            UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_REEL, UV_REEL)
            );
            poseStack.popPose();
        }

        // 2в. Откидной LCD-экранчик предпросмотра сбоку (светится в темноте!)
        poseStack.pushPose();
        poseStack.translate(4.6 * PX, 0.0, 0.0);
        poseStack.mulPose(Axis.YP.rotationDegrees(22.0f));
        collector.submitCustomGeometry(poseStack, solidType, (pose, vc) ->
                drawBox(pose, vc, 0.0f, -2.2f, -2.8f, 0.9f, 2.2f, 2.8f, glowLight,
                        UV_CARBON, UV_CARBON, UV_CARBON, UV_CARBON, UV_LCD, UV_CARBON)
        );
        poseStack.popPose();

        // 2г. Тонкие полупрозрачные линии конуса обзора (показывают, куда именно целится камера)
        final int lr = recording ? 239 : 168;
        final int lg = recording ? 68  : 85;
        final int lb = recording ? 68  : 247;
        final int la = 175;
        collector.submitCustomGeometry(poseStack, RenderTypes.lines(), (pose, vc) -> {
            float zNear = 10.6f * PX;
            float xNear = 3.4f * PX;
            float yNear = 2.8f * PX;

            float zFar = 1.65f;
            float fovRad = (float) Math.toRadians(Math.max(30, Math.min(110, AiOperatorClient.cameraFov())) * 0.5);
            float yFar = Math.min(1.1f, (float) Math.tan(fovRad) * (zFar - zNear) * 0.55f);
            float xFar = yFar * 1.65f; // 16:9 пропорция кадра

            // 4 луча конуса обзора
            drawLine(pose, vc, -xNear,  yNear, zNear, -xFar,  yFar, zFar, lr, lg, lb, la);
            drawLine(pose, vc,  xNear,  yNear, zNear,  xFar,  yFar, zFar, lr, lg, lb, la);
            drawLine(pose, vc,  xNear, -yNear, zNear,  xFar, -yFar, zFar, lr, lg, lb, la);
            drawLine(pose, vc, -xNear, -yNear, zNear, -xFar, -yFar, zFar, lr, lg, lb, la);

            // Дальняя рамка кадра 16:9
            drawLine(pose, vc, -xFar,  yFar, zFar,  xFar,  yFar, zFar, lr, lg, lb, la);
            drawLine(pose, vc,  xFar,  yFar, zFar,  xFar, -yFar, zFar, lr, lg, lb, la);
            drawLine(pose, vc,  xFar, -yFar, zFar, -xFar, -yFar, zFar, lr, lg, lb, la);
            drawLine(pose, vc, -xFar, -yFar, zFar, -xFar,  yFar, zFar, lr, lg, lb, la);
        });

        poseStack.popPose();
    }

    private static int resolveWorldLight(double x, double y, double z) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.level != null) {
                BlockPos bp = BlockPos.containing(x, y, z);
                int blockL = mc.level.getLightEngine().getLayerListener(LightLayer.BLOCK).getLightValue(bp);
                int skyL = mc.level.getLightEngine().getLayerListener(LightLayer.SKY).getLightValue(bp);
                return LightCoordsUtil.pack(Math.max(5, blockL), Math.max(5, skyL));
            }
        } catch (Throwable ignored) {}
        return LightCoordsUtil.FULL_BRIGHT;
    }

    private static float[] tile(int col, int row) {
        // Небольшой отступ 0.15px внутрь, чтобы не было подтекания соседних тайлов текстуры
        float pad = 0.15f / 64.0f;
        float u0 = (col * 16.0f) / 64.0f + pad;
        float v0 = (row * 16.0f) / 64.0f + pad;
        float u1 = ((col + 1) * 16.0f) / 64.0f - pad;
        float v1 = ((row + 1) * 16.0f) / 64.0f - pad;
        return new float[]{u0, v0, u1, v1};
    }

    /**
     * Рисует воксельный параллелепипед в координатах пикселей Minecraft (1/16 блока).
     * Грани: front(+Z), back(-Z), top(+Y), bottom(-Y), left(+X), right(-X).
     */
    private static void drawBox(PoseStack.Pose pose, VertexConsumer vc,
                                float px0, float py0, float pz0,
                                float px1, float py1, float pz1,
                                int light,
                                float[] uvFront, float[] uvBack,
                                float[] uvTop, float[] uvBottom,
                                float[] uvLeft, float[] uvRight) {
        float x0 = px0 * PX, y0 = py0 * PX, z0 = pz0 * PX;
        float x1 = px1 * PX, y1 = py1 * PX, z1 = pz1 * PX;

        // +Z (Front)
        quad(pose, vc, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, 0, 0, 1, uvFront, light);
        // -Z (Back)
        quad(pose, vc, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, 0, 0, -1, uvBack, light);
        // +Y (Top)
        quad(pose, vc, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, 0, 1, 0, uvTop, light);
        // -Y (Bottom)
        quad(pose, vc, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, 0, -1, 0, uvBottom, light);
        // +X (Left side of camera when looking +Z)
        quad(pose, vc, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, 1, 0, 0, uvLeft, light);
        // -X (Right side of camera when looking +Z)
        quad(pose, vc, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, -1, 0, 0, uvRight, light);
    }

    private static void quad(PoseStack.Pose pose, VertexConsumer vc,
                             float x0, float y0, float z0,
                             float x1, float y1, float z1,
                             float x2, float y2, float z2,
                             float x3, float y3, float z3,
                             float nx, float ny, float nz,
                             float[] uv, int light) {
        int overlay = OverlayTexture.NO_OVERLAY;
        vc.addVertex(pose, x0, y0, z0).setColor(255, 255, 255, 255).setUv(uv[0], uv[3]).setOverlay(overlay).setLight(light).setNormal(pose, nx, ny, nz);
        vc.addVertex(pose, x1, y1, z1).setColor(255, 255, 255, 255).setUv(uv[2], uv[3]).setOverlay(overlay).setLight(light).setNormal(pose, nx, ny, nz);
        vc.addVertex(pose, x2, y2, z2).setColor(255, 255, 255, 255).setUv(uv[2], uv[1]).setOverlay(overlay).setLight(light).setNormal(pose, nx, ny, nz);
        vc.addVertex(pose, x3, y3, z3).setColor(255, 255, 255, 255).setUv(uv[0], uv[1]).setOverlay(overlay).setLight(light).setNormal(pose, nx, ny, nz);
    }

    private static void drawLine(PoseStack.Pose pose, VertexConsumer vc,
                                 float x0, float y0, float z0,
                                 float x1, float y1, float z1,
                                 int r, int g, int b, int a) {
        float dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        float nx = len > 1e-5f ? dx / len : 0f;
        float ny = len > 1e-5f ? dy / len : 1f;
        float nz = len > 1e-5f ? dz / len : 0f;
        vc.addVertex(pose, x0, y0, z0).setColor(r, g, b, a).setNormal(pose, nx, ny, nz).setLineWidth(1.5f);
        vc.addVertex(pose, x1, y1, z1).setColor(r, g, b, a).setNormal(pose, nx, ny, nz).setLineWidth(1.5f);
    }
}
