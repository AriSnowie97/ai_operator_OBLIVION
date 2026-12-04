package dev.aioperator.obvilion;

/**
 * ToastNotifier — фирменные всплывающие уведомления «как ачивка» (Minecraft Toast)
 * для мода «ИИ Оператор OBLIVION» в стиле Flashback.
 *
 * Включает защиту от дублирования (чтобы при одновременном событии от OBS и Core
 * уведомление о старте/остановке записи показывалось ровно один раз).
 */
public final class ToastNotifier {

    private static volatile boolean enabled = true;
    private static volatile long lastRecordingToastMs = 0L;
    private static volatile Boolean lastRecordingState = null;

    private ToastNotifier() {}

    public static void setEnabled(boolean showToasts) {
        enabled = showToasts;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void showConnectedToServer(String subtitle) {
        if (!enabled) return;
        String text = (subtitle != null && !subtitle.isBlank()) ? subtitle : "§a✓ Подключено к серверу!";
        MinecraftBridge.showToast(MinecraftBridge.BRAND_TOAST_TITLE, text);
    }

    public static void showRecordingStarted(String source) {
        if (!enabled) return;
        long now = System.currentTimeMillis();
        if (Boolean.TRUE.equals(lastRecordingState) && (now - lastRecordingToastMs) < 1800L) {
            return;
        }
        lastRecordingState = Boolean.TRUE;
        lastRecordingToastMs = now;

        String suffix = (source != null && !source.isBlank()) ? " (" + source + ")" : "";
        MinecraftBridge.showToast(MinecraftBridge.BRAND_TOAST_TITLE, "§c● Идёт запись" + suffix);
    }

    public static void showRecordingStopped() {
        if (!enabled) return;
        long now = System.currentTimeMillis();
        if (Boolean.FALSE.equals(lastRecordingState) && (now - lastRecordingToastMs) < 1800L) {
            return;
        }
        lastRecordingState = Boolean.FALSE;
        lastRecordingToastMs = now;

        MinecraftBridge.showToast(MinecraftBridge.BRAND_TOAST_TITLE, "§7⏹ Запись остановлена");
    }

    public static void showCameraMode(String detail) {
        if (!enabled) return;
        MinecraftBridge.showToast(MinecraftBridge.BRAND_TOAST_TITLE, "§b🎥 " + detail);
    }

    public static void showPaused() {
        if (!enabled) return;
        MinecraftBridge.showToast(MinecraftBridge.BRAND_TOAST_TITLE, "§e⏸ Пауза — обычный режим игры");
    }

    public static void showResumed() {
        if (!enabled) return;
        MinecraftBridge.showToast(MinecraftBridge.BRAND_TOAST_TITLE, "§a▶ Оператор активен");
    }

    public static void showEmergencyStop() {
        if (!enabled) return;
        MinecraftBridge.showToast(MinecraftBridge.BRAND_TOAST_TITLE, "§c🛑 Стоп-кран! Возврат к игроку");
    }

    public static void showCustom(String title, String subtitle) {
        if (!enabled) return;
        String safeTitle = (title != null && !title.isBlank()) ? title : MinecraftBridge.BRAND_TOAST_TITLE;
        String safeSub = subtitle != null ? subtitle : "";
        MinecraftBridge.showToast(safeTitle, safeSub);
    }
}
