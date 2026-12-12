package dev.aioperator.obvilion;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.List;

/**
 * CinemaOverlayHud — рисует кино-титры, субтитры и чёрные полосы 21:9 (Letterbox)
 * поверх кадра повтора:
 *  - Во время обычного просмотра (.cam play): через HudElementRegistry (мышь свободна!)
 *  - Во время чистого рендера в OBS (.cam render): через прозрачный CinemaRenderScreen,
 *    который виден ДАЖЕ при скрытом ванильном HUD (mc.options.hideGui = true)!
 */
public final class CinemaOverlayHud {

    private static final CinemaOverlayHud INSTANCE = new CinemaOverlayHud();
    private volatile boolean registered = false;

    private CinemaOverlayHud() {}

    public static CinemaOverlayHud getInstance() {
        return INSTANCE;
    }

    public void register() {
        if (registered) return;
        registered = true;
        HudElementRegistry.addLast(
                Identifier.fromNamespaceAndPath("aioperator", "cinema_overlay"),
                (graphics, deltaTracker) -> {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc == null || mc.options == null) return;
                    // Если открыт наш CinemaRenderScreen, он рисует сам — не дублируем
                    if (mc.screen instanceof CinemaRenderScreen) return;
                    if (!ReplayPlayer.getInstance().isActive()) return;
                    renderOverlays(graphics);
                }
        );
    }

    /** Открывает прозрачный экран поверх мира во время .cam render, если есть титры или полосы 21:9. */
    public static void openRenderOverlayIfNeeded() {
        if (!CinemaTimeline.getInstance().hasActiveVisualOverlays()) return;
        MinecraftBridge.execute(() -> {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && !(mc.screen instanceof CinemaRenderScreen)) {
                    mc.setScreen(new CinemaRenderScreen());
                }
            } catch (Throwable ignored) {}
        });
    }

    /** Закрывает экран рендер-оверлея, если он был открыт. */
    public static void closeRenderOverlayIfOpen() {
        MinecraftBridge.execute(() -> {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.screen instanceof CinemaRenderScreen) {
                    mc.setScreen(null);
                }
            } catch (Throwable ignored) {}
        });
    }

    public static void renderOverlays(GuiGraphicsExtractor g) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.font == null) return;

        CinemaTimeline tl = CinemaTimeline.getInstance();
        int w = g.guiWidth();
        int h = g.guiHeight();

        // 1. Чёрные киношные полосы 21:9 (Letterbox)
        if (tl.isLetterboxEnabled()) {
            int barH = Math.max(16, (int) Math.round(h * 0.11));
            g.fill(0, 0, w, barH, 0xFF000000);
            g.fill(0, h - barH, w, h, 0xFF000000);
        }

        // 2. Текстовые титры по текущему времени повтора
        List<CinemaTimeline.TextOverlay> overlays = tl.getTextOverlays();
        if (overlays.isEmpty()) return;

        double nowSec = ReplayPlayer.getInstance().getCurrentClipSec();
        Font font = mc.font;

        for (CinemaTimeline.TextOverlay ov : overlays) {
            if (nowSec < ov.startSec || nowSec > ov.endSec) continue;

            // Плавный fade-in / fade-out (0.35 сек)
            double fade = Math.min(0.35, (ov.endSec - ov.startSec) * 0.3);
            double alphaF = 1.0;
            if (fade > 0.01) {
                if (nowSec - ov.startSec < fade) {
                    alphaF = (nowSec - ov.startSec) / fade;
                } else if (ov.endSec - nowSec < fade) {
                    alphaF = (ov.endSec - nowSec) / fade;
                }
            }
            int alpha = Math.max(8, Math.min(255, (int) Math.round(alphaF * 255.0)));
            int rgb = ov.colorArgb & 0x00FFFFFF;
            int textColor = (alpha << 24) | rgb;
            int subColor = ((int) (alpha * 0.85) << 24) | 0xE2E8F0;
            int bgAlpha = (int) Math.round(alphaF * 165.0);
            int accentColor = (alpha << 24) | 0xA855F7;

            float scale = ov.scale;
            int titleW = (int) (font.width(ov.text) * scale);
            int subW = ov.subtitle.isEmpty() ? 0 : font.width(ov.subtitle);
            int blockW = Math.max(titleW, subW);
            int lineH = (int) (10 * scale);
            int blockH = lineH + (ov.subtitle.isEmpty() ? 0 : 12);

            int baseX;
            int baseY;
            boolean centered = !"lower_third".equalsIgnoreCase(ov.position);

            switch (ov.position.toLowerCase()) {
                case "top" -> {
                    baseX = w / 2;
                    baseY = tl.isLetterboxEnabled() ? (int) (h * 0.14) : 24;
                }
                case "bottom" -> {
                    baseX = w / 2;
                    baseY = (tl.isLetterboxEnabled() ? (int) (h * 0.86) : h - 28) - blockH;
                }
                case "lower_third" -> {
                    baseX = 24;
                    baseY = (tl.isLetterboxEnabled() ? (int) (h * 0.84) : h - 38) - blockH;
                }
                default -> { // center
                    baseX = w / 2;
                    baseY = (h - blockH) / 2;
                }
            }

            // Плашка стиля (neon / subtitle / cinema)
            if ("neon".equalsIgnoreCase(ov.style) || "lower_third".equalsIgnoreCase(ov.position)) {
                int padX = 10;
                int padY = 6;
                int left = centered ? (baseX - blockW / 2 - padX) : (baseX - padX);
                int top = baseY - padY;
                int right = left + blockW + padX * 2;
                int bottom = baseY + blockH + padY;
                g.fill(left, top, right, bottom, (bgAlpha << 24) | 0x0D0916);
                // Неоновая фиолетовая полоска OBLIVION слева или снизу
                if (!centered) {
                    g.fill(left, top, left + 3, bottom, accentColor);
                } else {
                    g.fill(left, bottom - 2, right, bottom, accentColor);
                }
            } else if ("subtitle".equalsIgnoreCase(ov.style)) {
                int padX = 8;
                int padY = 4;
                int left = centered ? (baseX - blockW / 2 - padX) : (baseX - padX);
                g.fill(left, baseY - padY, left + blockW + padX * 2, baseY + blockH + padY, (bgAlpha << 24) | 0x000000);
            }

            // Основной заголовок (масштабированный)
            g.pose().pushMatrix();
            if (centered) {
                g.pose().translate(baseX, baseY);
                g.pose().scale(scale, scale);
                g.centeredText(font, ov.text, 0, 0, textColor);
            } else {
                g.pose().translate(baseX, baseY);
                g.pose().scale(scale, scale);
                g.text(font, ov.text, 0, 0, textColor, true);
            }
            g.pose().popMatrix();

            // Подзаголовок (если задан)
            if (!ov.subtitle.isEmpty()) {
                int subY = baseY + lineH + 3;
                if (centered) {
                    g.centeredText(font, ov.subtitle, baseX, subY, subColor);
                } else {
                    g.text(font, ov.subtitle, baseX, subY, subColor, true);
                }
            }
        }
    }

    /** Прозрачный экран для отображения кино-титров и полос 21:9 при скрытом HUD во время .cam render. */
    public static final class CinemaRenderScreen extends Screen {
        public CinemaRenderScreen() {
            super(Component.literal("OBLIVION Cinema Render"));
        }

        @Override
        public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
            // Прозрачный фон — видно только игровой мир с шейдерами!
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
            renderOverlays(graphics);
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        public boolean shouldCloseOnEsc() {
            return true;
        }
    }
}
