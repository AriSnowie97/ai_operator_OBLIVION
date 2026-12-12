package dev.aioperator.obvilion;

import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * IrisShaderBridge — управление реальными шейдерами Iris (1.11.x / MC 26.1.2) через reflection.
 * Позволяет получать список всех шейдерпаков из папки shaderpacks/ и мгновенно переключать их
 * прямо во время просмотра повтора или из OBLIVION Cinema Studio.
 */
public final class IrisShaderBridge {

    private IrisShaderBridge() {}

    public static boolean isIrisLoaded() {
        return FabricLoader.getInstance().isModLoaded("iris");
    }

    /** Список установленных шейдерпаков (.zip и папок) в инстансе Minecraft. */
    public static List<String> listShaderPacks() {
        Path dir = FabricLoader.getInstance().getGameDir().resolve("shaderpacks");
        if (!Files.isDirectory(dir)) return Collections.emptyList();
        List<String> packs = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.filter(p -> {
                String name = p.getFileName().toString();
                if (name.startsWith(".") || name.endsWith(".txt")) return false;
                return Files.isDirectory(p) || name.toLowerCase().endsWith(".zip");
            }).map(p -> p.getFileName().toString())
              .sorted(Comparator.comparing(String::toLowerCase))
              .forEach(packs::add);
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.debug("[IrisBridge] Ошибка сканирования shaderpacks: {}", t.getMessage());
        }
        return packs;
    }

    /** Возвращает имя активного шейдерпака или "none", если шейдеры выключены. */
    public static String getCurrentShaderPack() {
        if (!isIrisLoaded()) return "none";
        try {
            Class<?> irisCls = Class.forName("net.irisshaders.iris.Iris");
            Object cfg = irisCls.getMethod("getIrisConfig").invoke(null);
            if (cfg == null) return "none";
            boolean enabled = (boolean) cfg.getClass().getMethod("areShadersEnabled").invoke(cfg);
            if (!enabled) return "none";
            Object opt = cfg.getClass().getMethod("getShaderPackName").invoke(cfg);
            if (opt instanceof Optional<?> o && o.isPresent()) {
                String name = String.valueOf(o.get());
                return name.isBlank() ? "none" : name;
            }
        } catch (Throwable ignored) {}
        return "none";
    }

    /**
     * Включает указанный шейдерпак (или отключает шейдеры, если pack == "none" / "off" / "").
     * Поддерживает поиск по части имени (например, "solas" -> "Solas Shader V3.7.zip").
     */
    public static String applyShaderPack(String query) {
        if (!isIrisLoaded()) {
            AiOperatorClient.LOGGER.warn("[IrisBridge] Iris не установлен.");
            return null;
        }

        final boolean disable = (query == null || query.isBlank()
                || "none".equalsIgnoreCase(query.trim())
                || "off".equalsIgnoreCase(query.trim())
                || "disable".equalsIgnoreCase(query.trim()));

        String resolvedName = "none";
        if (!disable) {
            String q = query.trim();
            List<String> available = listShaderPacks();
            resolvedName = q;
            for (String p : available) {
                if (p.equalsIgnoreCase(q)) {
                    resolvedName = p;
                    break;
                }
            }
            if (resolvedName.equals(q)) {
                String lower = q.toLowerCase();
                for (String p : available) {
                    if (p.toLowerCase().contains(lower)) {
                        resolvedName = p;
                        break;
                    }
                }
            }
        }

        final String finalPack = resolvedName;
        MinecraftBridge.execute(() -> {
            try {
                Class<?> irisCls = Class.forName("net.irisshaders.iris.Iris");
                Object cfg = irisCls.getMethod("getIrisConfig").invoke(null);
                if (cfg == null) return;
                if (disable) {
                    cfg.getClass().getMethod("setShadersEnabled", boolean.class).invoke(cfg, false);
                } else {
                    cfg.getClass().getMethod("setShaderPackName", String.class).invoke(cfg, finalPack);
                    cfg.getClass().getMethod("setShadersEnabled", boolean.class).invoke(cfg, true);
                }
                cfg.getClass().getMethod("save").invoke(cfg);
                irisCls.getMethod("reload").invoke(null);
                AiOperatorClient.LOGGER.info("[IrisBridge] ✨ Шейдеры → {}", disable ? "ВЫКЛ" : finalPack);
            } catch (Throwable t) {
                AiOperatorClient.LOGGER.error("[IrisBridge] Ошибка переключения шейдеров: {}", t.toString());
            }
        });
        return disable ? "none" : finalPack;
    }
}
