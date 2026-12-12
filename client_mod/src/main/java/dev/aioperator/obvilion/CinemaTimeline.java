package dev.aioperator.obvilion;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * CinemaTimeline — единое состояние режиссёрского таймлайна повтора для внутриигровых команд
 * и отдельного приложения OBLIVION Cinema Studio:
 *  - Режимы камеры: FREE / RECORDED / ORBIT (облёт любого игрока!) / PATH (Catmull-Rom сплайн по Keyframes!)
 *  - Кино-титры / текст поверх видео с таймингом, стилями и плавным появлением (fade)
 *  - Киношные чёрные полосы 21:9 (Letterbox)
 */
public final class CinemaTimeline {

    private static final CinemaTimeline INSTANCE = new CinemaTimeline();

    public enum CameraMode {
        FREE,      // свободный полёт зрителя
        RECORDED,  // камера следует за записанными TYPE_CAMERA из .aiorec
        ORBIT,     // плавный облёт вокруг выбранного игрока (себя или любого игрока сервера!)
        PATH       // плавный Catmull-Rom пролёт по ключевым точкам (Keyframes)
    }

    public static final class Keyframe {
        public String id;
        public double timeSec;
        public double x, y, z;
        public float pitch, yaw;
        public int fov;

        public Keyframe(double timeSec, double x, double y, double z, float pitch, float yaw, int fov) {
            this.id = UUID.randomUUID().toString().substring(0, 8);
            this.timeSec = Math.max(0.0, timeSec);
            this.x = x;
            this.y = y;
            this.z = z;
            this.pitch = pitch;
            this.yaw = yaw;
            this.fov = Math.max(30, Math.min(110, fov));
        }
    }

    public static final class TextOverlay {
        public String id;
        public String text;
        public String subtitle;
        public double startSec;
        public double endSec;
        public String position; // "top", "center", "bottom", "lower_third"
        public String style;    // "cinema", "neon", "subtitle"
        public int colorArgb;   // 0xFFFFFFFF
        public float scale;     // 1.0 .. 3.0

        public TextOverlay(String text, String subtitle, double startSec, double endSec,
                           String position, String style, int colorArgb, float scale) {
            this.id = UUID.randomUUID().toString().substring(0, 8);
            this.text = text != null ? text : "";
            this.subtitle = subtitle != null ? subtitle : "";
            this.startSec = Math.max(0.0, startSec);
            this.endSec = Math.max(this.startSec + 0.2, endSec);
            this.position = position != null ? position : "center";
            this.style = style != null ? style : "neon";
            this.colorArgb = colorArgb;
            this.scale = Math.max(0.8f, Math.min(3.5f, scale));
        }
    }

    public static final class CameraSample {
        public final double x, y, z;
        public final float pitch, yaw;
        public final int fov;

        public CameraSample(double x, double y, double z, float pitch, float yaw, int fov) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.pitch = pitch;
            this.yaw = yaw;
            this.fov = fov;
        }
    }

    private volatile CameraMode cameraMode = CameraMode.RECORDED;

    // Параметры облёта (Вариант 1: вокруг любого игрока!)
    private volatile String orbitTarget = "me";
    private volatile double orbitRadius = 5.5;
    private volatile double orbitSpeedDeg = 28.0; // градусов/сек
    private volatile double orbitHeight = 1.8;
    private volatile double orbitStartAngleDeg = 0.0;

    // Ключевые точки пролёта (Вариант 2: Catmull-Rom Keyframes!)
    private final CopyOnWriteArrayList<Keyframe> keyframes = new CopyOnWriteArrayList<>();

    // Титры / текстовые слои поверх видео
    private final CopyOnWriteArrayList<TextOverlay> textOverlays = new CopyOnWriteArrayList<>();

    // Киношные полосы 21:9 (Letterbox)
    private volatile boolean letterboxEnabled = false;

    private CinemaTimeline() {}

    public static CinemaTimeline getInstance() {
        return INSTANCE;
    }

    // ─── Режим камеры и орбита ─────────────────────────────────────────────────

    public CameraMode getCameraMode() { return cameraMode; }
    public void setCameraMode(CameraMode mode) {
        if (mode != null) this.cameraMode = mode;
    }

    public String getOrbitTarget() { return orbitTarget; }
    public double getOrbitRadius() { return orbitRadius; }
    public double getOrbitSpeedDeg() { return orbitSpeedDeg; }
    public double getOrbitHeight() { return orbitHeight; }

    public void configureOrbit(String target, double radius, double speedDeg, double height) {
        this.orbitTarget = (target == null || target.isBlank()) ? "me" : target.trim();
        this.orbitRadius = Math.max(1.5, Math.min(60.0, radius));
        this.orbitSpeedDeg = Math.max(-180.0, Math.min(180.0, speedDeg));
        this.orbitHeight = Math.max(-5.0, Math.min(25.0, height));
        this.cameraMode = CameraMode.ORBIT;
    }

    public boolean isLetterboxEnabled() { return letterboxEnabled; }
    public void setLetterboxEnabled(boolean enabled) { this.letterboxEnabled = enabled; }

    // ─── Keyframes (Вариант 2) ─────────────────────────────────────────────────

    public List<Keyframe> getKeyframes() {
        return new ArrayList<>(keyframes);
    }

    public Keyframe addKeyframe(double timeSec, double x, double y, double z, float pitch, float yaw, int fov) {
        Keyframe kf = new Keyframe(timeSec, x, y, z, pitch, yaw, fov);
        keyframes.add(kf);
        sortKeyframes();
        return kf;
    }

    public void setKeyframes(List<Keyframe> list) {
        keyframes.clear();
        if (list != null) {
            keyframes.addAll(list);
            sortKeyframes();
        }
    }

    public boolean removeKeyframeByIndex(int indexOneBased) {
        int idx = indexOneBased - 1;
        if (idx < 0 || idx >= keyframes.size()) return false;
        keyframes.remove(idx);
        return true;
    }

    public boolean removeKeyframeById(String id) {
        return keyframes.removeIf(k -> k.id.equals(id));
    }

    public void clearKeyframes() {
        keyframes.clear();
    }

    private void sortKeyframes() {
        List<Keyframe> sorted = new ArrayList<>(keyframes);
        sorted.sort(Comparator.comparingDouble(k -> k.timeSec));
        keyframes.clear();
        keyframes.addAll(sorted);
    }

    // ─── Титры / Текстовые слои ────────────────────────────────────────────────

    public List<TextOverlay> getTextOverlays() {
        return new ArrayList<>(textOverlays);
    }

    public TextOverlay addTextOverlay(TextOverlay overlay) {
        textOverlays.add(overlay);
        return overlay;
    }

    public void setTextOverlays(List<TextOverlay> list) {
        textOverlays.clear();
        if (list != null) textOverlays.addAll(list);
    }

    public boolean removeTextOverlay(String id) {
        return textOverlays.removeIf(t -> t.id.equals(id));
    }

    public void clearTextOverlays() {
        textOverlays.clear();
    }

    public boolean hasActiveVisualOverlays() {
        return letterboxEnabled || !textOverlays.isEmpty();
    }

    // ─── Математика камеры (Орбита вокруг игрока + Catmull-Rom сплайн) ─────────

    /** Вычисляет позицию камеры для плавного облёта цели (targetPos = ноги игрока). */
    public CameraSample sampleOrbit(double clipTimeSec, double[] targetPos, int fallbackFov) {
        double angleDeg = orbitStartAngleDeg + clipTimeSec * orbitSpeedDeg;
        double rad = Math.toRadians(angleDeg);

        double cx = targetPos[0] + Math.cos(rad) * orbitRadius;
        double cy = targetPos[1] + 1.4 + orbitHeight; // уровень глаз камеры!
        double cz = targetPos[2] + Math.sin(rad) * orbitRadius;

        // Смотрим точно на уровень груди/головы выбранного игрока (targetPos.y + 1.35)
        double lookX = targetPos[0] - cx;
        double lookY = (targetPos[1] + 1.35) - cy;
        double lookZ = targetPos[2] - cz;
        double horiz = Math.sqrt(lookX * lookX + lookZ * lookZ);

        float yaw = (float) Math.toDegrees(Math.atan2(-lookX, lookZ));
        float pitch = (float) -Math.toDegrees(Math.atan2(lookY, Math.max(0.001, horiz)));
        return new CameraSample(cx, cy, cz, pitch, yaw, fallbackFov);
    }

    /**
     * Вычисляет идеально плавный Catmull-Rom сплайн по Keyframes для заданного времени клипа (в сек).
     * Если у всех keyframes timeSec == 0, автоматически распределяет их равномерно по clipDurationSec!
     */
    public CameraSample samplePath(double clipTimeSec, double clipDurationSec) {
        List<Keyframe> list = new ArrayList<>(keyframes);
        if (list.isEmpty()) return null;
        if (list.size() == 1) {
            Keyframe k = list.get(0);
            return new CameraSample(k.x, k.y, k.z, k.pitch, k.yaw, k.fov);
        }

        // Проверяем, заданы ли разные тайминги, или распределяем равномерно по длине клипа
        boolean allSameTime = true;
        double firstT = list.get(0).timeSec;
        for (Keyframe k : list) {
            if (Math.abs(k.timeSec - firstT) > 0.05) {
                allSameTime = false;
                break;
            }
        }

        double[] times = new double[list.size()];
        double totalDur = Math.max(1.0, clipDurationSec);
        for (int i = 0; i < list.size(); i++) {
            times[i] = allSameTime
                    ? (totalDur * i) / (list.size() - 1)
                    : list.get(i).timeSec;
        }

        if (clipTimeSec <= times[0]) {
            Keyframe k = list.get(0);
            return new CameraSample(k.x, k.y, k.z, k.pitch, k.yaw, k.fov);
        }
        int lastIdx = list.size() - 1;
        if (clipTimeSec >= times[lastIdx]) {
            Keyframe k = list.get(lastIdx);
            return new CameraSample(k.x, k.y, k.z, k.pitch, k.yaw, k.fov);
        }

        // Ищем текущий сегмент [i, i+1]
        int seg = 0;
        for (int i = 0; i < lastIdx; i++) {
            if (clipTimeSec >= times[i] && clipTimeSec <= times[i + 1]) {
                seg = i;
                break;
            }
        }

        double segLen = Math.max(0.001, times[seg + 1] - times[seg]);
        double t = Math.max(0.0, Math.min(1.0, (clipTimeSec - times[seg]) / segLen));

        Keyframe p0 = list.get(Math.max(0, seg - 1));
        Keyframe p1 = list.get(seg);
        Keyframe p2 = list.get(Math.min(lastIdx, seg + 1));
        Keyframe p3 = list.get(Math.min(lastIdx, seg + 2));

        double x = catmullRom(p0.x, p1.x, p2.x, p3.x, t);
        double y = catmullRom(p0.y, p1.y, p2.y, p3.y, t);
        double z = catmullRom(p0.z, p1.z, p2.z, p3.z, t);

        // Разворачиваем углы yaw, чтобы не было резкого разворота через ±180°
        double y1 = p1.yaw;
        double y0 = unwrapAngle(y1, p0.yaw);
        double y2 = unwrapAngle(y1, p2.yaw);
        double y3 = unwrapAngle(y2, p3.yaw);
        float yaw = (float) catmullRom(y0, y1, y2, y3, t);

        float pitch = (float) Math.max(-89.5, Math.min(89.5, catmullRom(p0.pitch, p1.pitch, p2.pitch, p3.pitch, t)));
        int fov = (int) Math.round(Math.max(30.0, Math.min(110.0, catmullRom(p0.fov, p1.fov, p2.fov, p3.fov, t))));

        return new CameraSample(x, y, z, pitch, yaw, fov);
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

    private static double unwrapAngle(double ref, double angle) {
        double diff = angle - ref;
        while (diff > 180.0) diff -= 360.0;
        while (diff < -180.0) diff += 360.0;
        return ref + diff;
    }
}
