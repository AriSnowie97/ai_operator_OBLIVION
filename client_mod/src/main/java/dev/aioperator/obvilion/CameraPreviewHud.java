package dev.aioperator.obvilion;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CameraPreviewHud — компактное мини-окошко превью камеры «ИИ Оператор OBLIVION» в углу экрана.
 *
 * Показывает в реальном времени без просадки FPS и со 100% поддержкой Iris Shaders:
 *  - Мини-радар (позиция игрока, позиция камеры, направление и конус FOV, сохранённые точки, дистанция)
 *  - Точные координаты камеры (X, Y, Z), углы и FOV
 *  - Статус записи (мигающий ● REC с таймером), OBS и серверного плагина
 *  - Таймер быстрого предпросмотра кадра (.cam peek)
 *
 * Универсален для Minecraft 1.21.1 – 26.2:
 *  - 1.21.6 – 26.2+: HudElementRegistry + GuiGraphicsExtractor / GuiGraphics
 *  - 1.21.1 – 1.21.5: HudRenderCallback + DrawContext (Yarn / Intermediary)
 *  - Автоматически скрывается при нажатии F1 (isHudHidden()).
 */
public final class CameraPreviewHud {

    public enum Corner {
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_RIGHT
    }

    private static final CameraPreviewHud INSTANCE = new CameraPreviewHud();

    // Размеры мини-окошка
    private static final int BOX_W = 172;
    private static final int BOX_H = 134;
    private static final int MARGIN = 8;

    // Палитра OBLIVION (полный ARGB 0xAARRGGBB — обязательно для 1.21.6+ и 26.x!)
    private static final int COL_BG           = 0xCC0D0916; // глубокий тёмно-фиолетовый фон
    private static final int COL_HEADER_BG    = 0xE61E1038; // шапка OBLIVION
    private static final int COL_BORDER       = 0xFF9333EA; // неоновый фиолетовый контур
    private static final int COL_BORDER_REC   = 0xFFEF4444; // красный контур во время записи
    private static final int COL_BORDER_PEEK  = 0xFF22D3EE; // голубой контур в режиме превью кадра
    private static final int COL_RADAR_BG     = 0xD907050D; // фон радара
    private static final int COL_RADAR_GRID   = 0x28A855F7; // тонкая сетка радара
    private static final int COL_BRACKET      = 0x99C084FC; // уголки видоискателя
    private static final int COL_PLAYER       = 0xFF4ADE80; // игрок (зелёный)
    private static final int COL_PLAYER_LOOK  = 0xAA86EFAC; // взгляд игрока
    private static final int COL_CAMERA       = 0xFF22D3EE; // камера (голубой)
    private static final int COL_CAMERA_CONE  = 0x6622D3EE; // лучи конуса FOV камеры
    private static final int COL_WAYPOINT     = 0xFFFACC15; // сохранённая точка (золотой)
    private static final int COL_TEXT_WHITE   = 0xFFF8FAFC;
    private static final int COL_TEXT_MUTED   = 0xFFA1A1AA;
    private static final int COL_TEXT_CYAN    = 0xFF38BDF8;
    private static final int COL_TEXT_PURPLE  = 0xFFD8B4FE;
    private static final int COL_TEXT_RED     = 0xFFF87171;
    private static final int COL_TEXT_GREEN   = 0xFF4ADE80;

    private final AtomicBoolean registered = new AtomicBoolean(false);
    private volatile boolean enabled = true;
    private volatile Corner corner = Corner.TOP_RIGHT;
    private OperatorWebSocketClient wsClient;

    // Кэшированные методы рендера для конкретного класса DrawContext / GuiGraphicsExtractor
    private Class<?> cachedGraphicsClass;
    private Method fillMethod;
    private Method text6Method;
    private Method text5Method;
    private Method guiWidthMethod;
    private Method guiHeightMethod;

    private CameraPreviewHud() {}

    public static CameraPreviewHud getInstance() {
        return INSTANCE;
    }

    public void register(OperatorWebSocketClient wsClient, boolean enabledByDefault) {
        this.wsClient = wsClient;
        this.enabled = enabledByDefault;
        if (!registered.compareAndSet(false, true)) {
            return;
        }

        if (tryRegisterViaHudElementRegistry()) {
            AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] ✅ Мини-HUD превью камеры зарегистрирован (HudElementRegistry).");
            return;
        }
        if (tryRegisterViaHudRenderCallback()) {
            AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] ✅ Мини-HUD превью камеры зарегистрирован (HudRenderCallback).");
            return;
        }
        AiOperatorClient.LOGGER.warn("[ИИ Оператор OBLIVION] Не удалось зарегистрировать HUD-оверлей на этой версии Fabric API.");
    }

    private boolean tryRegisterViaHudElementRegistry() {
        try {
            Class<?> registryClass = Class.forName("net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry");

            // Ищем addLast(Identifier, HudElement)
            Method addLast = null;
            for (Method m : registryClass.getMethods()) {
                if (Modifier.isStatic(m.getModifiers()) && m.getName().equals("addLast") && m.getParameterCount() == 2) {
                    addLast = m;
                    break;
                }
            }
            if (addLast == null) return false;

            Class<?> idClass = addLast.getParameterTypes()[0];
            Class<?> elementInterface = addLast.getParameterTypes()[1];

            Object hudId = createIdentifier(idClass, "oblivion", "camera_preview_hud");
            if (hudId == null) return false;

            Object elementProxy = Proxy.newProxyInstance(
                    elementInterface.getClassLoader(),
                    new Class<?>[]{elementInterface},
                    (proxy, method, args) -> {
                        if ("toString".equals(method.getName())) return "OblivionCameraPreviewHud";
                        if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                        if ("equals".equals(method.getName()) && args != null && args.length == 1) return proxy == args[0];
                        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
                        if (args != null && args.length >= 1 && args[0] != null) {
                            render(args[0]);
                        }
                        return null;
                    }
            );

            addLast.invoke(null, hudId, elementProxy);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean tryRegisterViaHudRenderCallback() {
        try {
            Class<?> cbClass = Class.forName("net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback");
            Object event = cbClass.getField("EVENT").get(null);

            Object proxyCallback = Proxy.newProxyInstance(
                    cbClass.getClassLoader(),
                    new Class<?>[]{cbClass},
                    (proxy, method, args) -> {
                        if ("toString".equals(method.getName())) return "OblivionCameraPreviewHudCallback";
                        if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                        if ("equals".equals(method.getName()) && args != null && args.length == 1) return proxy == args[0];
                        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
                        if (args != null && args.length >= 1 && args[0] != null) {
                            render(args[0]);
                        }
                        return null;
                    }
            );

            event.getClass().getMethod("register", Object.class).invoke(event, proxyCallback);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ─── Главный цикл отрисовки мини-окошка ────────────────────────────────────

    private void render(Object graphics) {
        if (!enabled || wsClient == null) return;
        if (!MinecraftBridge.isPlayerInWorld() || MinecraftBridge.isHudHidden()) return;

        try {
            resolveGraphicsMethods(graphics.getClass());
            Object font = MinecraftBridge.getFontRenderer();
            if (fillMethod == null || font == null) return;

            int screenW = getScreenWidth(graphics);
            int screenH = getScreenHeight(graphics);

            int x = switch (corner) {
                case TOP_LEFT     -> MARGIN;
                case TOP_RIGHT    -> Math.max(MARGIN, screenW - BOX_W - MARGIN);
                case BOTTOM_RIGHT -> Math.max(MARGIN, screenW - BOX_W - MARGIN);
            };
            int y = switch (corner) {
                case TOP_LEFT     -> MARGIN;
                case TOP_RIGHT    -> MARGIN; // вровень с миникартой у верхнего края
                case BOTTOM_RIGHT -> Math.max(MARGIN, screenH - BOX_H - MARGIN);
            };

            CameraController cam = wsClient.getCameraController();
            boolean recording = ObsLocalBridge.getInstance().isRecording() || cam.isRecording();
            boolean peeking = cam.isPeeking();
            boolean blinkOn = ((System.currentTimeMillis() / 550L) % 2L) == 0L;

            int borderColor = peeking ? COL_BORDER_PEEK : (recording ? COL_BORDER_REC : COL_BORDER);

            // 1. Основная карточка и неоновая рамка (1px)
            fill(graphics, x, y, x + BOX_W, y + BOX_H, COL_BG);
            drawBorder(graphics, x, y, BOX_W, BOX_H, borderColor);

            // 2. Заголовок «ИИ Оператор OBLIVION»
            fill(graphics, x + 1, y + 1, x + BOX_W - 1, y + 15, COL_HEADER_BG);
            fill(graphics, x + 1, y + 15, x + BOX_W - 1, y + 16, borderColor);

            if (peeking) {
                String peekText = String.format("👁 ПРЕВЬЮ КАДРА %.1fс", cam.getPeekRemainingSec());
                drawText(graphics, font, peekText, x + 5, y + 4, COL_TEXT_CYAN);
            } else {
                drawText(graphics, font, "ИИ Оператор OBLIVION", x + 5, y + 4, COL_TEXT_PURPLE);
                if (recording) {
                    int dotCol = blinkOn ? COL_TEXT_RED : 0xFF7F1D1D;
                    fill(graphics, x + BOX_W - 31, y + 5, x + BOX_W - 26, y + 10, dotCol);
                    drawText(graphics, font, "REC", x + BOX_W - 23, y + 4, COL_TEXT_RED);
                }
            }

            // 3. Мини-радар (превью-видоискатель позиции камеры)
            int rx = x + 6;
            int ry = y + 20;
            int rw = BOX_W - 12; // 160 px
            int rh = 64;
            renderCameraRadar(graphics, font, cam, rx, ry, rw, rh);

            // 4. Телеметрия камеры (3 компактные строки)
            double[] camPos = cam.getPreviewPosition();
            float[] camRot = cam.getPreviewRotation();
            int fov = AiOperatorClient.cameraFov();

            int ty = ry + rh + 5;
            String coordsLine = String.format("Кам: %.0f, %.0f, %.0f", camPos[0], camPos[1], camPos[2]);
            drawText(graphics, font, coordsLine, x + 6, ty, COL_TEXT_CYAN);

            String modeLabel = resolveModeLabel(cam);
            String rotLine = String.format("FOV %d° | %s", fov, modeLabel);
            drawText(graphics, font, rotLine, x + 6, ty + 11, COL_TEXT_WHITE);

            // Нижняя строка: статус повтора / записи + таймер + OBS / Сервер
            String statusLine;
            String rightHint = ".cam peek";
            int statusCol;
            if (ReplayPlayer.getInstance().isActive()) {
                statusLine = ReplayPlayer.getInstance().getStatusLine();
                statusCol = COL_TEXT_CYAN;
                rightHint = ".cam play";
            } else if (recording) {
                String timer = formatDuration(cam.getRecordingElapsedSec());
                statusLine = (blinkOn ? "● " : "○ ") + "ЗАПИСЬ " + timer;
                statusCol = COL_TEXT_RED;
            } else {
                boolean srv = ServerPluginBridge.getInstance().isServerAttached();
                boolean obs = ObsLocalBridge.getInstance().isConnected();
                statusLine = (srv ? "OBLIVION ✓" : "Локально") + (obs ? " · OBS ✓" : " · OBS —");
                statusCol = srv ? COL_TEXT_GREEN : COL_TEXT_MUTED;
            }
            drawText(graphics, font, statusLine, x + 6, ty + 22, statusCol);
            drawText(graphics, font, rightHint, x + BOX_W - 50, ty + 22, COL_TEXT_MUTED);

        } catch (Throwable t) {
            AiOperatorClient.LOGGER.debug("[HUD] Ошибка рендера превью-окошка: {}", t.getMessage());
        }
    }

    private void renderCameraRadar(Object graphics, Object font, CameraController cam,
                                   int rx, int ry, int rw, int rh) {
        fill(graphics, rx, ry, rx + rw, ry + rh, COL_RADAR_BG);
        drawBorder(graphics, rx, ry, rw, rh, 0x669333EA);

        // Сетка третей (Rule of Thirds) + перекрестие в центре
        int cx = rx + rw / 2;
        int cy = ry + rh / 2;
        fill(graphics, rx + rw / 3, ry + 1, rx + rw / 3 + 1, ry + rh - 1, COL_RADAR_GRID);
        fill(graphics, rx + (2 * rw) / 3, ry + 1, rx + (2 * rw) / 3 + 1, ry + rh - 1, COL_RADAR_GRID);
        fill(graphics, rx + 1, ry + rh / 3, rx + rw - 1, ry + rh / 3 + 1, COL_RADAR_GRID);
        fill(graphics, rx + 1, ry + (2 * rh) / 3, rx + rw - 1, ry + (2 * rh) / 3 + 1, COL_RADAR_GRID);

        // Уголки кино-видоискателя ┌ ┐ └ ┘
        drawCornerBrackets(graphics, rx + 3, ry + 3, rw - 6, rh - 6, COL_BRACKET);

        double[] pPos = MinecraftBridge.getPlayerPos();
        float[] pRot = MinecraftBridge.getPlayerRot();
        double[] cPos = cam.getPreviewPosition();
        float[] cRot = cam.getPreviewRotation();

        double dx = cPos[0] - pPos[0];
        double dy = cPos[1] - pPos[1];
        double dz = cPos[2] - pPos[2];
        double distXZ = Math.sqrt(dx * dx + dz * dz);
        double dist3D = Math.sqrt(dx * dx + dy * dy + dz * dz);

        // Автоматический масштаб радара (16м -> 32м -> 64м -> 128м)
        double radarRange = 20.0;
        if (distXZ > 14.0) radarRange = 40.0;
        if (distXZ > 32.0) radarRange = 80.0;
        if (distXZ > 68.0) radarRange = 160.0;

        double maxRadiusPx = Math.min(rw, rh) / 2.0 - 7.0;
        double scale = maxRadiusPx / radarRange;

        // Сохранённые точки камеры (золотые маркеры)
        Map<String, double[]> waypoints = InGameCommandHandler.getSavedWaypoints();
        for (double[] wp : waypoints.values()) {
            int wx = cx + (int) Math.round((wp[0] - pPos[0]) * scale);
            int wz = cy + (int) Math.round((wp[2] - pPos[2]) * scale);
            if (wx > rx + 3 && wx < rx + rw - 3 && wz > ry + 3 && wz < ry + rh - 3) {
                fill(graphics, wx - 1, wz - 1, wx + 2, wz + 2, COL_WAYPOINT);
            }
        }

        // Позиция камеры на радаре (ориентация: вверх = Север -Z, вправо = Восток +X)
        double camPxX = cx + dx * scale;
        double camPxY = cy + dz * scale;

        // Зажимаем точку камеры внутри радара, если она дальше radarRange
        boolean clamped = false;
        double relX = camPxX - cx;
        double relY = camPxY - cy;
        double relLen = Math.sqrt(relX * relX + relY * relY);
        if (relLen > maxRadiusPx) {
            camPxX = cx + (relX / relLen) * maxRadiusPx;
            camPxY = cy + (relY / relLen) * maxRadiusPx;
            clamped = true;
        }
        int camX = (int) Math.round(camPxX);
        int camY = (int) Math.round(camPxY);

        // Конус обзора (FOV) камеры — два луча, показывающих, куда камера смотрит!
        // В Minecraft yaw=0 -> +Z (вниз на карте), yaw=90 -> -X (влево), yaw=180 -> -Z (вверх), yaw=270 -> +X (вправо)
        double fovHalf = Math.max(15.0, Math.min(55.0, AiOperatorClient.cameraFov() * 0.45));
        drawRay(graphics, camX, camY, cRot[1] - fovHalf, 16, rx + 2, ry + 2, rx + rw - 2, ry + rh - 2, COL_CAMERA_CONE);
        drawRay(graphics, camX, camY, cRot[1] + fovHalf, 16, rx + 2, ry + 2, rx + rw - 2, ry + rh - 2, COL_CAMERA_CONE);
        drawRay(graphics, camX, camY, cRot[1],           11, rx + 2, ry + 2, rx + rw - 2, ry + rh - 2, 0xCC22D3EE);

        // Линия связи между игроком и камерой, если камера отлетела дальше 1.5 блока
        if (distXZ > 1.5) {
            drawDottedLine(graphics, cx, cy, camX, camY, 0x5538BDF8);
        }

        // Направление взгляда игрока (короткий зелёный луч)
        drawRay(graphics, cx, cy, pRot[1], 8, rx + 2, ry + 2, rx + rw - 2, ry + rh - 2, COL_PLAYER_LOOK);

        // Точка игрока в центре (зелёный маркер)
        fill(graphics, cx - 2, cy - 2, cx + 3, cy + 3, 0xFF052E16);
        fill(graphics, cx - 1, cy - 1, cx + 2, cy + 2, COL_PLAYER);

        // Точка камеры (голубой ромб / квадрат с обводкой)
        int camCol = clamped ? 0xFFF59E0B : COL_CAMERA;
        fill(graphics, camX - 3, camY - 3, camX + 4, camY + 4, 0xFF082F49);
        fill(graphics, camX - 2, camY - 2, camX + 3, camY + 3, camCol);
        fill(graphics, camX,     camY,     camX + 1, camY + 1, 0xFFFFFFFF);

        // Подпись значка камеры (прижата к краям радара, чтобы не вылезала за рамку)
        String camLabel = "Камера";
        int labelW = 36; // ширина слова «Камера» в стандартном шрифте
        int labelX = Math.max(rx + 2, Math.min(camX - labelW / 2, rx + rw - labelW - 2));
        int labelY = camY + 15 < ry + rh ? camY + 6 : camY - 13;
        drawText(graphics, font, camLabel, labelX, labelY, camCol);

        // Подпись Севера ("N") и дистанции до камеры
        drawText(graphics, font, "N", cx - 2, ry + 2, 0x88E2E8F0);
        String distText = String.format("%.0fм", dist3D);
        drawText(graphics, font, distText, rx + 4, ry + rh - 10, COL_TEXT_CYAN);

        String dyText = (dy >= 0 ? "+" : "") + Math.round(dy) + "Y";
        drawText(graphics, font, dyText, rx + rw - 28, ry + rh - 10, COL_TEXT_MUTED);
    }

    private void drawRay(Object graphics, int startX, int startY, double yawDeg, int length,
                         int minX, int minY, int maxX, int maxY, int color) {
        double rad = Math.toRadians(yawDeg);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);
        for (int i = 2; i <= length; i += 2) {
            int px = startX + (int) Math.round(dirX * i);
            int py = startY + (int) Math.round(dirZ * i);
            if (px >= minX && px < maxX && py >= minY && py < maxY) {
                fill(graphics, px, py, px + 1, py + 1, color);
            }
        }
    }

    private void drawDottedLine(Object graphics, int x0, int y0, int x1, int y1, int color) {
        int steps = Math.max(Math.abs(x1 - x0), Math.abs(y1 - y0));
        if (steps <= 2) return;
        for (int i = 3; i < steps - 2; i += 4) {
            int px = x0 + (x1 - x0) * i / steps;
            int py = y0 + (y1 - y0) * i / steps;
            fill(graphics, px, py, px + 1, py + 1, color);
        }
    }

    private void drawBorder(Object graphics, int x, int y, int w, int h, int color) {
        fill(graphics, x,         y,         x + w,     y + 1,     color); // верх
        fill(graphics, x,         y + h - 1, x + w,     y + h,     color); // низ
        fill(graphics, x,         y,         x + 1,     y + h,     color); // лево
        fill(graphics, x + w - 1, y,         x + w,     y + h,     color); // право
    }

    private void drawCornerBrackets(Object graphics, int x, int y, int w, int h, int color) {
        int len = 6;
        // Левый верх
        fill(graphics, x, y, x + len, y + 1, color);
        fill(graphics, x, y, x + 1, y + len, color);
        // Правый верх
        fill(graphics, x + w - len, y, x + w, y + 1, color);
        fill(graphics, x + w - 1, y, x + w, y + len, color);
        // Левый низ
        fill(graphics, x, y + h - 1, x + len, y + h, color);
        fill(graphics, x, y + h - len, x + 1, y + h, color);
        // Правый низ
        fill(graphics, x + w - len, y + h - 1, x + w, y + h, color);
        fill(graphics, x + w - 1, y + h - len, x + w, y + h, color);
    }

    private static String resolveModeLabel(CameraController cam) {
        if (ReplayPlayer.getInstance().isActive()) return "Повтор";
        if (cam.isPeeking())        return "Превью";
        if (cam.isOrbiting())       return "Орбита";
        if (cam.isMoving())         return "Полёт";
        if (cam.isFreecamActive())  return "Камера";
        if (cam.isManualOverride()) return "Пауза";
        if (cam.hasPinnedCamera())  return "Точка";
        return "Готов";
    }

    private static String formatDuration(long totalSec) {
        long min = Math.max(0L, totalSec) / 60L;
        long sec = Math.max(0L, totalSec) % 60L;
        return String.format("%02d:%02d", min, sec);
    }

    // ─── Универсальные reflection-вызовы DrawContext / GuiGraphicsExtractor ────

    private void resolveGraphicsMethods(Class<?> cls) {
        if (cls == cachedGraphicsClass) return;
        cachedGraphicsClass = cls;
        fillMethod = null;
        text6Method = null;
        text5Method = null;
        guiWidthMethod = null;
        guiHeightMethod = null;

        // 1. fill(int, int, int, int, int)
        for (String name : new String[]{"fill", "method_25294"}) {
            try {
                fillMethod = cls.getMethod(name, int.class, int.class, int.class, int.class, int.class);
                break;
            } catch (NoSuchMethodException ignored) {}
        }

        // 2. text / drawString / drawText (Font, String, int, int, int, boolean)
        String[] text6Names = {"text", "drawString", "drawText", "method_51433"};
        outer6:
        for (String name : text6Names) {
            for (Method m : cls.getMethods()) {
                if (!m.getName().equals(name)) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 6
                        && p[1] == String.class
                        && p[2] == int.class && p[3] == int.class
                        && p[4] == int.class && p[5] == boolean.class) {
                    text6Method = m;
                    break outer6;
                }
            }
        }

        // 3. Fallback: drawTextWithShadow / drawString (Font, String, int, int, int)
        if (text6Method == null) {
            String[] text5Names = {"drawTextWithShadow", "drawString", "text", "method_25303"};
            outer5:
            for (String name : text5Names) {
                for (Method m : cls.getMethods()) {
                    if (!m.getName().equals(name)) continue;
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length == 5
                            && p[1] == String.class
                            && p[2] == int.class && p[3] == int.class && p[4] == int.class) {
                        text5Method = m;
                        break outer5;
                    }
                }
            }
        }

        // 4. Размеры экрана: guiWidth / getScaledWindowWidth / method_51421
        for (String name : new String[]{"guiWidth", "getScaledWindowWidth", "method_51421"}) {
            try {
                guiWidthMethod = cls.getMethod(name);
                break;
            } catch (NoSuchMethodException ignored) {}
        }
        for (String name : new String[]{"guiHeight", "getScaledWindowHeight", "method_51443"}) {
            try {
                guiHeightMethod = cls.getMethod(name);
                break;
            } catch (NoSuchMethodException ignored) {}
        }
    }

    private void fill(Object graphics, int x1, int y1, int x2, int y2, int argb) {
        if (fillMethod == null) return;
        try {
            fillMethod.invoke(graphics, x1, y1, x2, y2, argb);
        } catch (Throwable ignored) {}
    }

    private void drawText(Object graphics, Object font, String text, int x, int y, int argb) {
        try {
            if (text6Method != null) {
                text6Method.invoke(graphics, font, text, x, y, argb, true);
            } else if (text5Method != null) {
                text5Method.invoke(graphics, font, text, x, y, argb);
            }
        } catch (Throwable ignored) {}
    }

    private int getScreenWidth(Object graphics) {
        if (guiWidthMethod != null) {
            try {
                return (int) guiWidthMethod.invoke(graphics);
            } catch (Throwable ignored) {}
        }
        return 427;
    }

    private int getScreenHeight(Object graphics) {
        if (guiHeightMethod != null) {
            try {
                return (int) guiHeightMethod.invoke(graphics);
            } catch (Throwable ignored) {}
        }
        return 240;
    }

    private static Object createIdentifier(Class<?> idClass, String namespace, String path) {
        String full = namespace + ":" + path;
        for (String methodName : new String[]{"fromNamespaceAndPath", "of", "tryBuild", "method_60655", "method_43902"}) {
            try {
                Method m = idClass.getMethod(methodName, String.class, String.class);
                if (Modifier.isStatic(m.getModifiers()) && idClass.isAssignableFrom(m.getReturnType())) {
                    Object res = m.invoke(null, namespace, path);
                    if (res != null && full.equals(res.toString())) return res;
                }
            } catch (Throwable ignored) {}
        }
        for (String methodName : new String[]{"parse", "tryParse", "of", "method_60654", "method_12829"}) {
            try {
                Method m = idClass.getMethod(methodName, String.class);
                if (Modifier.isStatic(m.getModifiers()) && idClass.isAssignableFrom(m.getReturnType())) {
                    Object res = m.invoke(null, full);
                    if (res != null && full.equals(res.toString())) return res;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    // ─── Управление HUD ────────────────────────────────────────────────────────

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean toggle() {
        this.enabled = !this.enabled;
        return this.enabled;
    }

    public void setCorner(Corner corner) {
        if (corner != null) this.corner = corner;
    }

    public Corner getCorner() {
        return corner;
    }
}
