package dev.aioperator.obvilion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * InGameCommandHandler — обработчик внутриигровых команд «ИИ Оператор OBLIVION».
 * Перехватывает сообщения из чата клиента (.cam / /cam / /aioperator),
 * чтобы сервер не ругался «Неизвестная команда».
 *
 * Новые команды v1.2.0:
 *  .cam rec [start|stop] — старт/стоп записи (OBS + уведомление «как ачивка») во время обычной игры
 *  .cam status           — статус подключения к серверному плагину OBLIVION, Core и OBS
 *  .cam toast [текст]    — тест всплывающего уведомления «ИИ Оператор OBLIVION»
 */
public class InGameCommandHandler {

    private static final Map<String, double[]> savedWaypoints = new ConcurrentHashMap<>();

    public static Map<String, double[]> getSavedWaypoints() {
        return savedWaypoints;
    }

    public static void register(OperatorWebSocketClient wsClient) {
        CameraController cameraController = wsClient.getCameraController();

        ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
            String trimmed = message.trim();
            String norm = normalizePrefix(trimmed);
            if (norm.equals(".aioper") || norm.startsWith(".aioper ")) {
                String prompt = trimmed.replaceFirst("^[.юЮ][^\\s]+", "").trim();
                handleAiChatPrompt(prompt, wsClient);
                return false;
            }
            if (norm.equals(".cam") || norm.startsWith(".cam ") || norm.equals(".op") || norm.startsWith(".op ")) {
                String args = trimmed.replaceFirst("^[.юЮ][^\\s]+", "").trim();
                handleCommand(args, cameraController, wsClient);
                return false;
            }
            return true;
        });

        ClientSendMessageEvents.ALLOW_COMMAND.register(command -> {
            String trimmed = command.trim();
            String norm = normalizePrefix("." + trimmed).substring(1);
            if (norm.equals("aioper") || norm.startsWith("aioper ")) {
                String prompt = trimmed.replaceFirst("^[^\\s]+", "").trim();
                handleAiChatPrompt(prompt, wsClient);
                return false;
            }
            if (norm.equals("cam") || norm.startsWith("cam ")) {
                String args = trimmed.replaceFirst("^[^\\s]+", "").trim();
                handleCommand(args, cameraController, wsClient);
                return false;
            }
            return true;
        });

        AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] Внутриигровые команды чата (.cam / /cam) зарегистрированы!");
    }

    /**
     * Защита от случайной кириллицы в префиксе команды (напр. ".сam" с русской 'с', ".сам", ".кам", "юcam"),
     * чтобы команда не улетала в общий чат сервера.
     */
    private static String normalizePrefix(String input) {
        if (input == null || input.isEmpty()) return "";
        int space = input.indexOf(' ');
        String head = (space >= 0 ? input.substring(0, space) : input).toLowerCase();
        if (head.startsWith("ю")) head = "." + head.substring(1);
        head = head.replace('с', 'c')
                   .replace('а', 'a')
                   .replace('м', 'm')
                   .replace('к', 'c')
                   .replace('о', 'o')
                   .replace('р', 'p')
                   .replace('е', 'e');
        if (head.equals(".каm") || head.equals(".kam")) head = ".cam";
        return space >= 0 ? head + input.substring(space) : head;
    }

    private static void handleAiChatPrompt(String prompt, OperatorWebSocketClient wsClient) {
        String prefix = MinecraftBridge.CHAT_PREFIX;
        if (prompt == null || prompt.isBlank()) {
            MinecraftBridge.printChatMessage(prefix + "§dИспользование: §f.aioper <запрос для ИИ-режиссёра>");
            MinecraftBridge.printChatMessage("§7Пример: §f.aioper облети вокруг меня и начни запись");
            return;
        }
        MinecraftBridge.printChatMessage(prefix + "§7🤖 Обрабатываю запрос: §f" + prompt);
        wsClient.sendAiPrompt(prompt);
    }

    private static void handleCommand(String args, CameraController cameraController, OperatorWebSocketClient wsClient) {
        String[] parts = args.isEmpty() ? new String[0] : args.split("\\s+");
        String sub = parts.length > 0 ? parts[0].toLowerCase() : "help";
        String prefix = MinecraftBridge.CHAT_PREFIX;

        switch (sub) {
            case "ai", "ask", "dir" -> {
                String prompt = parts.length > 1 ? args.substring(parts[0].length()).trim() : "";
                handleAiChatPrompt(prompt, wsClient);
            }
            case "hud", "preview", "radar", "minimap" -> {
                CameraPreviewHud hud = CameraPreviewHud.getInstance();
                String opt = parts.length > 1 ? parts[1].toLowerCase() : "toggle";
                switch (opt) {
                    case "on", "show" -> {
                        hud.setEnabled(true);
                        MinecraftBridge.printChatMessage(prefix + "§aМини-окошко превью камеры включено!");
                    }
                    case "off", "hide" -> {
                        hud.setEnabled(false);
                        MinecraftBridge.printChatMessage(prefix + "§7Мини-окошко превью камеры скрыто. (Включить: .cam hud on)");
                    }
                    case "left", "tl" -> {
                        hud.setEnabled(true);
                        hud.setCorner(CameraPreviewHud.Corner.TOP_LEFT);
                        MinecraftBridge.printChatMessage(prefix + "§aМини-окошко перемещено в левый верхний угол.");
                    }
                    case "right", "tr" -> {
                        hud.setEnabled(true);
                        hud.setCorner(CameraPreviewHud.Corner.TOP_RIGHT);
                        MinecraftBridge.printChatMessage(prefix + "§aМини-окошко перемещено в правый верхний угол.");
                    }
                    case "bottom", "br" -> {
                        hud.setEnabled(true);
                        hud.setCorner(CameraPreviewHud.Corner.BOTTOM_RIGHT);
                        MinecraftBridge.printChatMessage(prefix + "§aМини-окошко перемещено в правый нижний угол.");
                    }
                    default -> {
                        boolean now = hud.toggle();
                        MinecraftBridge.printChatMessage(prefix + (now
                                ? "§aМини-окошко превью камеры включено! §7(Угол: .cam hud left|right|bottom)"
                                : "§7Мини-окошко превью камеры скрыто."));
                    }
                }
            }
            case "peek", "look", "check" -> {
                float sec = 4.0f;
                if (parts.length > 1) {
                    try { sec = Float.parseFloat(parts[1]); } catch (Exception ignored) {}
                    if (!Float.isFinite(sec)) sec = 4.0f;
                    sec = Math.max(1.0f, Math.min(30.0f, sec));
                }
                boolean started = cameraController.toggleOrStartPeek(sec);
                if (started) {
                    MinecraftBridge.printChatMessage(prefix + "§b👁 Предпросмотр кадра камеры на " + Math.round(sec) + " сек! §7(Повторный .cam peek — выход сразу)");
                } else {
                    MinecraftBridge.printChatMessage(prefix + "§aВозврат к персонажу.");
                }
            }
            case "set", "pin", "mark" -> {
                cameraController.pinCameraAtPlayer();
                double[] pos = cameraController.getPreviewPosition();
                ToastNotifier.showCameraMode("Камера установлена");
                MinecraftBridge.printChatMessage(prefix + "§a🎥 3D-камера поставлена здесь ("
                        + Math.round(pos[0]) + ", " + Math.round(pos[1]) + ", " + Math.round(pos[2])
                        + ")! §7Отойдите — увидите модель в мире. Ракурс: §f.cam peek §7| Убрать: §f.cam clear");
            }
            case "clear", "remove", "unset", "unpin" -> {
                cameraController.clearPinnedCamera();
                ToastNotifier.showCameraMode("Камера убрана");
                MinecraftBridge.printChatMessage(prefix + "§7🎥 Поставленная камера и её 3D-модель убраны.");
            }
            case "model", "3d" -> {
                CameraWorldRenderer r3d = CameraWorldRenderer.getInstance();
                String opt = parts.length > 1 ? parts[1].toLowerCase() : "toggle";
                boolean now = switch (opt) {
                    case "on", "show" -> { r3d.setEnabled(true); yield true; }
                    case "off", "hide" -> { r3d.setEnabled(false); yield false; }
                    default -> r3d.toggle();
                };
                MinecraftBridge.printChatMessage(prefix + (now
                        ? "§a🎥 3D-модель поставленной камеры включена."
                        : "§73D-модель камеры скрыта."));
            }
            case "rec", "record", "recording" -> {
                String mode = parts.length > 1 ? parts[1].toLowerCase() : "toggle";
                boolean currentlyRec = ObsLocalBridge.getInstance().isRecording() || cameraController.isRecording();
                boolean start = switch (mode) {
                    case "start", "on" -> true;
                    case "stop", "off" -> false;
                    default -> !currentlyRec;
                };

                if (start) {
                    cameraController.startRecording();
                    ObsLocalBridge.getInstance().startRecording();
                    MinecraftBridge.printChatMessage(prefix + "§c● Запись запущена! §7Вы можете спокойно играть дальше.");
                } else {
                    cameraController.stopRecording();
                    ObsLocalBridge.getInstance().stopRecording();
                    MinecraftBridge.printChatMessage(prefix + "§7⏹ Запись остановлена.");
                }
            }
            case "replays", "clips", "records" -> {
                var list = ReplayPlayer.getInstance().listReplays();
                if (list.isEmpty()) {
                    MinecraftBridge.printChatMessage(prefix + "§7Сохранённых повторов (.aiorec) пока нет.");
                    MinecraftBridge.printChatMessage("§7Запишите сцену на сервере командой §f.cam rec start §7→ §f.cam rec stop§7, затем §f.cam play§7!");
                } else {
                    MinecraftBridge.printChatMessage("§5§l=== ПОВТОРЫ OBLIVION (" + list.size() + ") ===");
                    int limit = Math.min(list.size(), 10);
                    for (int i = 0; i < limit; i++) {
                        java.nio.file.Path p = list.get(i);
                        long sizeKb = 0L;
                        try { sizeKb = java.nio.file.Files.size(p) / 1024L; } catch (Exception ignored) {}
                        String sizeStr = sizeKb >= 1024L
                                ? String.format("%.1f МБ", sizeKb / 1024.0)
                                : (sizeKb + " КБ");
                        MinecraftBridge.printChatMessage("§d" + (i + 1) + ". §f" + p.getFileName() + " §7(" + sizeStr + ")");
                    }
                    MinecraftBridge.printChatMessage("§7Запустить: §f.cam play last §7или §f.cam play 1 §7| В OBS: §f.cam render last");
                }
            }
            case "play", "replay", "watch" -> {
                ReplayPlayer rp = ReplayPlayer.getInstance();
                String playSub = parts.length > 1 ? parts[1].toLowerCase() : "last";
                switch (playSub) {
                    case "pause", "resume", "p" -> {
                        if (!rp.isActive()) {
                            MinecraftBridge.printChatMessage(prefix + "§7Повтор сейчас не запущен. Запустить: §f.cam play last");
                        } else {
                            boolean paused = rp.togglePause();
                            MinecraftBridge.printChatMessage(prefix + (paused ? "§e⏸ Повтор на паузе." : "§a▶ Повтор продолжен."));
                        }
                    }
                    case "speed", "sp" -> {
                        if (!rp.isActive()) {
                            MinecraftBridge.printChatMessage(prefix + "§7Повтор сейчас не запущен.");
                        } else if (parts.length < 3) {
                            MinecraftBridge.printChatMessage(prefix + "§7Текущая скорость: §f" + rp.getSpeed() + "x §7(напр. .cam play speed 0.5)");
                        } else {
                            try {
                                double sp = Double.parseDouble(parts[2].replace(',', '.'));
                                rp.setSpeed(sp);
                                MinecraftBridge.printChatMessage(prefix + "§a⏩ Скорость повтора: §f" + rp.getSpeed() + "x");
                            } catch (Exception e) {
                                MinecraftBridge.printChatMessage("§cИспользование: .cam play speed <0.1..8.0>");
                            }
                        }
                    }
                    case "restart", "again" -> {
                        if (!rp.isActive()) {
                            MinecraftBridge.printChatMessage(prefix + "§7Повтор сейчас не запущен.");
                        } else {
                            rp.restart();
                            MinecraftBridge.printChatMessage(prefix + "§a↺ Перезапуск повтора с начала...");
                        }
                    }
                    case "stop", "exit", "quit", "close", "back" -> {
                        if (!rp.isActive()) {
                            MinecraftBridge.printChatMessage(prefix + "§7Повтор уже остановлен.");
                        } else {
                            MinecraftBridge.printChatMessage(prefix + "§7⏹ Выход из повтора → возвращаю на сервер...");
                            rp.stopPlayback(true, true);
                        }
                    }
                    case "names", "tags", "nicks" -> {
                        String opt = parts.length > 2 ? parts[2].toLowerCase() : "toggle";
                        boolean hidden = switch (opt) {
                            case "on", "show" -> rp.setHideNametags(false);
                            case "off", "hide" -> rp.setHideNametags(true);
                            default -> rp.toggleHideNametags();
                        };
                        MinecraftBridge.printChatMessage(prefix + (hidden
                                ? "§a🎬 Ники над персонажами в повторе скрыты (кино-режим)."
                                : "§eНики над персонажами в повторе показаны."));
                    }
                    case "orbit" -> {
                        String target = parts.length > 2 ? parts[2] : "me";
                        double rad = 5.5;
                        double spd = 28.0;
                        if (parts.length > 3) {
                            try { rad = Double.parseDouble(parts[3].replace(',', '.')); } catch (Exception ignored) {}
                        }
                        if (parts.length > 4) {
                            try { spd = Double.parseDouble(parts[4].replace(',', '.')); } catch (Exception ignored) {}
                        }
                        CinemaTimeline.getInstance().configureOrbit(target, rad, spd, 1.8);
                        MinecraftBridge.printChatMessage(prefix + "§a🌀 Режим повтора: ОБЛЁТ вокруг §f" + target
                                + " §7(R=" + rad + "м, скорость " + spd + "°/с)");
                    }
                    case "path", "spline", "keys" -> {
                        var kfs = CinemaTimeline.getInstance().getKeyframes();
                        if (kfs.size() < 2) {
                            MinecraftBridge.printChatMessage(prefix + "§eСначала добавьте хотя бы 2 точки пути: §f.cam key add");
                        } else {
                            CinemaTimeline.getInstance().setCameraMode(CinemaTimeline.CameraMode.PATH);
                            MinecraftBridge.printChatMessage(prefix + "§a🎬 Режим повтора: ПРОЛЁТ по " + kfs.size() + " точкам (Catmull-Rom)!");
                        }
                    }
                    case "free" -> {
                        CinemaTimeline.getInstance().setCameraMode(CinemaTimeline.CameraMode.FREE);
                        MinecraftBridge.printChatMessage(prefix + "§b🕊 Свободный полёт в повторе включён.");
                    }
                    case "menu", "title" -> {
                        if (!rp.isActive()) {
                            MinecraftBridge.printChatMessage(prefix + "§7Повтор уже остановлен.");
                        } else {
                            rp.stopPlayback(true, false);
                        }
                    }
                    default -> {
                        java.nio.file.Path file = rp.resolveReplayFile(playSub);
                        if (file == null) {
                            MinecraftBridge.printChatMessage(prefix + "§cПовтор «" + playSub + "» не найден. Список: §f.cam replays");
                        } else {
                            MinecraftBridge.printChatMessage(prefix + "§b🎬 Открываю повтор §f" + file.getFileName() + "§b...");
                            rp.startPlayback(file, false);
                        }
                    }
                }
            }
            case "render", "export" -> {
                ReplayPlayer rp = ReplayPlayer.getInstance();
                String query = "last";
                int modeIdx = 1;
                if (parts.length > 1 && !"orbit".equalsIgnoreCase(parts[1]) && !"path".equalsIgnoreCase(parts[1])) {
                    query = parts[1];
                    modeIdx = 2;
                }
                if (parts.length > modeIdx) {
                    String m = parts[modeIdx].toLowerCase();
                    if ("orbit".equals(m)) {
                        String target = parts.length > modeIdx + 1 ? parts[modeIdx + 1] : "me";
                        double rad = 5.5;
                        if (parts.length > modeIdx + 2) {
                            try { rad = Double.parseDouble(parts[modeIdx + 2].replace(',', '.')); } catch (Exception ignored) {}
                        }
                        CinemaTimeline.getInstance().configureOrbit(target, rad, 28.0, 1.8);
                    } else if ("path".equals(m) || "keys".equals(m)) {
                        CinemaTimeline.getInstance().setCameraMode(CinemaTimeline.CameraMode.PATH);
                    }
                }
                java.nio.file.Path file = rp.resolveReplayFile(query);
                if (file == null) {
                    MinecraftBridge.printChatMessage(prefix + "§cПовтор «" + query + "» не найден. Список: §f.cam replays");
                } else {
                    if (!ObsLocalBridge.getInstance().isConnected()) {
                        MinecraftBridge.printChatMessage(prefix + "§e⚠ OBS Studio (4455) не подключён — открою повтор с чистым экраном.");
                    } else {
                        MinecraftBridge.printChatMessage(prefix + "§c🔴 Рендер в OBS: §f" + file.getFileName()
                                + " §7(режим: §d" + CinemaTimeline.getInstance().getCameraMode() + "§7)");
                    }
                    rp.startPlayback(file, true);
                }
            }
            case "key", "kf", "keyframe", "path" -> {
                String kSub = "path".equals(sub) ? "play" : (parts.length > 1 ? parts[1].toLowerCase() : "add");
                CinemaTimeline tl = CinemaTimeline.getInstance();
                switch (kSub) {
                    case "play", "run", "start", "go" -> {
                        var kfs = tl.getKeyframes();
                        if (kfs.size() < 2) {
                            MinecraftBridge.printChatMessage(prefix + "§eНужно минимум 2 точки! Встаньте в 1-ю → §f.cam key add§e, затем во 2-ю → §f.cam key add§e, и снова §f.cam key play");
                        } else if (ReplayPlayer.getInstance().isActive()) {
                            tl.setCameraMode(CinemaTimeline.CameraMode.PATH);
                            MinecraftBridge.printChatMessage(prefix + "§a🎬 Включён пролёт по " + kfs.size() + " точкам в повторе!");
                        } else {
                            float durSec = 4.5f;
                            int durIdx = "path".equals(sub) ? 1 : 2;
                            if (parts.length > durIdx) {
                                try { durSec = Float.parseFloat(parts[durIdx].replace(',', '.')); } catch (Exception ignored) {}
                            }
                            durSec = Math.max(1.0f, Math.min(60.0f, durSec));
                            JsonObject pkt = new JsonObject();
                            JsonArray arr = new JsonArray();
                            for (var k : kfs) {
                                JsonObject p = new JsonObject();
                                p.addProperty("x", k.x);
                                p.addProperty("y", k.y);
                                p.addProperty("z", k.z);
                                arr.add(p);
                            }
                            pkt.add("points", arr);
                            pkt.addProperty("duration", durSec);
                            pkt.addProperty("look_at", "player");
                            cameraController.handleFlyPath(pkt);
                            MinecraftBridge.printChatMessage(prefix + String.format(
                                    "§a🎬 Запущен плавный пролёт через %d точек за %.1f сек!", kfs.size(), durSec));
                        }
                    }
                    case "add", "set", "+" -> {
                        Double explicitT = null;
                        if (parts.length > 2) {
                            try { explicitT = Double.parseDouble(parts[2].replace(',', '.')); } catch (Exception ignored) {}
                        }
                        var kf = ReplayPlayer.getInstance().captureCurrentViewerKeyframe(explicitT);
                        if (kf == null) {
                            MinecraftBridge.printChatMessage(prefix + "§cНе удалось захватить позицию камеры.");
                        } else {
                            int count = tl.getKeyframes().size();
                            if (count >= 2) tl.setCameraMode(CinemaTimeline.CameraMode.PATH);
                            MinecraftBridge.printChatMessage(prefix + String.format(
                                    "§a📍 Точка пути #%d добавлена (t=%.1fс, FOV=%d°) §7Всего: %d %s",
                                    count, kf.timeSec, kf.fov, count,
                                    count >= 2 ? "— запустить: §f.cam key play" : "— добавьте 2-ю: §f.cam key add"));
                        }
                    }
                    case "list", "ls" -> {
                        var kfs = tl.getKeyframes();
                        if (kfs.isEmpty()) {
                            MinecraftBridge.printChatMessage(prefix + "§7Точек пути пока нет. Подлетите в нужный кадр и напишите §f.cam key add");
                        } else {
                            MinecraftBridge.printChatMessage("§5§l=== ТОЧКИ ПУТИ (KEYFRAMES) ===");
                            for (int i = 0; i < kfs.size(); i++) {
                                var k = kfs.get(i);
                                MinecraftBridge.printChatMessage(String.format("§d%d. §f%.1fс §7(%.0f, %.0f, %.0f) FOV %d°",
                                        i + 1, k.timeSec, k.x, k.y, k.z, k.fov));
                            }
                        }
                    }
                    case "del", "rm", "remove" -> {
                        if (parts.length > 2) {
                            try {
                                int idx = Integer.parseInt(parts[2]);
                                boolean ok = tl.removeKeyframeByIndex(idx);
                                MinecraftBridge.printChatMessage(prefix + (ok ? "§eТочка #" + idx + " удалена." : "§cНет точки #" + idx));
                            } catch (Exception e) {
                                MinecraftBridge.printChatMessage("§cИспользование: .cam key del <номер>");
                            }
                        }
                    }
                    case "clear", "reset" -> {
                        tl.clearKeyframes();
                        tl.setCameraMode(CinemaTimeline.CameraMode.RECORDED);
                        MinecraftBridge.printChatMessage(prefix + "§7Все точки пути (keyframes) очищены.");
                    }
                    default -> MinecraftBridge.printChatMessage(prefix + "§7Использование: §f.cam key add [сек] | play [сек] | list | del <№> | clear");
                }
            }
            case "shader", "shaders" -> {
                String sArg = parts.length > 1 ? args.substring(parts[0].length()).trim() : "list";
                if ("list".equalsIgnoreCase(sArg) || "ls".equalsIgnoreCase(sArg)) {
                    var packs = IrisShaderBridge.listShaderPacks();
                    String cur = IrisShaderBridge.getCurrentShaderPack();
                    MinecraftBridge.printChatMessage("§5§l=== ШЕЙДЕРЫ IRIS (активен: §d" + cur + "§5) ===");
                    for (int i = 0; i < packs.size(); i++) {
                        MinecraftBridge.printChatMessage("§d" + (i + 1) + ". §f" + packs.get(i));
                    }
                    MinecraftBridge.printChatMessage("§7Включить: §f.cam shader <название|off>");
                } else {
                    String applied = IrisShaderBridge.applyShaderPack(sArg);
                    if (applied == null) {
                        MinecraftBridge.printChatMessage(prefix + "§cIris не найден.");
                    } else if ("none".equals(applied)) {
                        MinecraftBridge.printChatMessage(prefix + "§7✨ Шейдеры Iris выключены.");
                    } else {
                        MinecraftBridge.printChatMessage(prefix + "§a✨ Включён шейдерпак: §f" + applied);
                    }
                }
            }
            case "text", "title" -> {
                CinemaTimeline tl = CinemaTimeline.getInstance();
                String tSub = parts.length > 1 ? parts[1].toLowerCase() : "list";
                if ("clear".equals(tSub)) {
                    tl.clearTextOverlays();
                    MinecraftBridge.printChatMessage(prefix + "§7Все кино-титры очищены.");
                } else if ("list".equals(tSub)) {
                    var list = tl.getTextOverlays();
                    if (list.isEmpty()) {
                        MinecraftBridge.printChatMessage(prefix + "§7Титров нет. Добавить: §f.cam text add <текст>");
                    } else {
                        for (int i = 0; i < list.size(); i++) {
                            var ov = list.get(i);
                            MinecraftBridge.printChatMessage(String.format("§d%d. §f%s §7(%.1f–%.1fс, %s)",
                                    i + 1, ov.text, ov.startSec, ov.endSec, ov.position));
                        }
                    }
                } else {
                    String content = "add".equals(tSub)
                            ? (parts.length > 2 ? args.substring(args.toLowerCase().indexOf("add") + 3).trim() : "")
                            : args.substring(parts[0].length()).trim();
                    if (content.isBlank()) {
                        MinecraftBridge.printChatMessage("§cИспользование: .cam text add <текст> | .cam text clear");
                    } else {
                        double start = ReplayPlayer.getInstance().isActive() ? ReplayPlayer.getInstance().getCurrentClipSec() : 0.0;
                        tl.addTextOverlay(new CinemaTimeline.TextOverlay(content, "", start, start + 5.0, "center", "neon", 0xFFFFFFFF, 1.8f));
                        MinecraftBridge.printChatMessage(prefix + "§a📝 Титр добавлен: §f" + content + " §7(0–5с, детальнее — в OBLIVION Cinema Studio)");
                    }
                }
            }
            case "letterbox", "cinema", "bars" -> {
                CinemaTimeline tl = CinemaTimeline.getInstance();
                String opt = parts.length > 1 ? parts[1].toLowerCase() : "toggle";
                boolean now = switch (opt) {
                    case "on" -> { tl.setLetterboxEnabled(true); yield true; }
                    case "off" -> { tl.setLetterboxEnabled(false); yield false; }
                    default -> { boolean n = !tl.isLetterboxEnabled(); tl.setLetterboxEnabled(n); yield n; }
                };
                MinecraftBridge.printChatMessage(prefix + (now
                        ? "§a🎬 Киношные полосы 21:9 (Letterbox) включены!"
                        : "§7Киношные полосы 21:9 выключены."));
            }
            case "status", "info" -> {
                ServerPluginBridge spb = ServerPluginBridge.getInstance();
                boolean rec = ObsLocalBridge.getInstance().isRecording() || cameraController.isRecording();
                MinecraftBridge.printChatMessage("§5§l=== ИИ ОПЕРАТОР OBLIVION v" + AiOperatorClient.MOD_VERSION + " ===");
                MinecraftBridge.printChatMessage("§7• Плагин сервера: " + (spb.isServerAttached()
                        ? "§a✓ Подключён (v" + spb.getServerPluginVersion() + ", роль: " + spb.getServerRole() + ")"
                        : "§eНет плагина на сервере (автономный режим)"));
                boolean hasToken = wsClient.getConfig() != null
                        && wsClient.getConfig().getToken() != null
                        && !wsClient.getConfig().getToken().isBlank();
                MinecraftBridge.printChatMessage("§7• Core-сервер (ИИ): " + (wsClient.isConnected()
                        ? "§a✓ Подключён §8(" + wsClient.getActiveCoreUrl() + ")"
                        : (hasToken ? "§c✗ Отключён §8(проверь SECRET_TOKEN / сервер)"
                                    : "§c✗ Отключён §e(задайте core.token в config/aioperator.properties)")));
                MinecraftBridge.printChatMessage("§7• OBS Studio (4455): " + (ObsLocalBridge.getInstance().isConnected()
                        ? "§a✓ Подключён"
                        : "§7Не найден"));
                MinecraftBridge.printChatMessage("§7• Запись: " + (rec ? "§c● ИДЁТ ЗАПИСЬ" : "§7Остановлена"));
                String replayInfo = ReplayPlayer.getInstance().isActive()
                        ? "§b" + ReplayPlayer.getInstance().getStatusLine()
                        : (ReplayRecorder.isSessionRecording()
                                ? (ReplayRecorder.isClipMarked() ? "§c● Пишет клип (.aiorec)" : "§a✓ Буфер сессии активен")
                                : "§7Ожидание");
                MinecraftBridge.printChatMessage("§7• Повторы (Flashback): " + replayInfo
                        + " §8(" + ReplayPlayer.getInstance().listReplays().size() + " файл.)");
                MinecraftBridge.printChatMessage("§7• Minecraft: §f" + MinecraftBridge.getGameVersion()
                        + (MinecraftBridge.isFlashbackLoaded() ? " §d(+ Flashback)" : "")
                        + (EmotecraftBridge.isAvailable() ? " §a(+ Emotecraft)" : ""));
            }
            case "toast" -> {
                String text = parts.length > 1
                        ? args.substring(parts[0].length()).trim()
                        : "§c● Идёт запись (тест уведомления)";
                ToastNotifier.showCustom(MinecraftBridge.BRAND_TOAST_TITLE, text);
                MinecraftBridge.printChatMessage(prefix + "§aПоказано уведомление-ачивка: §f" + text);
            }
            case "off", "exit", "close", "disable", "pause" -> {
                cameraController.setManualOverride(true);
                MinecraftBridge.printChatMessage(prefix + "§aСвободная камера отключена! ИИ-оператор на паузе. (Вернуть: .cam on)");
            }
            case "on", "resume", "start", "enable" -> {
                cameraController.setManualOverride(false);
                MinecraftBridge.printChatMessage(prefix + "§aИИ-оператор возобновил работу! Камера слушает команды.");
            }
            case "unlock", "unblock", "reset_lock" -> {
                cameraController.setManualOverride(false);
                cameraController.exitCameraMode();
                if (wsClient != null) {
                    wsClient.unlockEmergency();
                }
                MinecraftBridge.printChatMessage(prefix + "§aЗапрос на снятие блокировки стоп-крана отправлен!");
            }
            case "front" -> {
                cameraController.setPresetFront();
                ToastNotifier.showCameraMode("Ракурс: спереди");
                MinecraftBridge.printChatMessage(prefix + "§a🎥 Ракурс: СПЕРЕДИ (вид на лицо)!");
            }
            case "back", "reset", "return" -> {
                cameraController.setPresetBehind();
                ToastNotifier.showCameraMode("Ракурс: сзади");
                MinecraftBridge.printChatMessage(prefix + "§e📍 Ракурс: СЗАДИ (вид за спиной)!");
            }
            case "side" -> {
                cameraController.setPresetSide(true);
                ToastNotifier.showCameraMode("Ракурс: сбоку");
                MinecraftBridge.printChatMessage(prefix + "§d🎬 Ракурс: СБОКУ (профиль)!");
            }
            case "top" -> {
                cameraController.setPresetTop();
                ToastNotifier.showCameraMode("Ракурс: сверху");
                MinecraftBridge.printChatMessage(prefix + "§6🦅 Ракурс: СВЕРХУ (изометрия)!");
            }
            case "tp", "pos", "goto_pos" -> {
                if (parts.length >= 4) {
                    try {
                        double x = Double.parseDouble(parts[1]);
                        double y = Double.parseDouble(parts[2]);
                        double z = Double.parseDouble(parts[3]);
                        float pitch = parts.length >= 5 ? Float.parseFloat(parts[4]) : 0f;
                        float yaw = parts.length >= 6 ? Float.parseFloat(parts[5]) : 0f;
                        if (!RemoteInput.inRange(x, -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD)
                                || !RemoteInput.inRange(y, -4096, 4096)
                                || !RemoteInput.inRange(z, -RemoteInput.MAX_COORD, RemoteInput.MAX_COORD)
                                || !RemoteInput.inRange(pitch, -90, 90) || !Float.isFinite(yaw)) {
                            MinecraftBridge.printChatMessage("§cНекорректные координаты (допустимы конечные числа в пределах мира)");
                            break;
                        }
                        cameraController.pinCameraAt(x, y, z, pitch, yaw);
                        MinecraftBridge.printChatMessage(prefix + "§a📍 Камера поставлена (" + Math.round(x) + ", " + Math.round(y) + ", " + Math.round(z) + "). §7Посмотреть кадр: .cam peek");
                    } catch (Exception e) {
                        MinecraftBridge.printChatMessage("§cИспользование: .cam tp <X> <Y> <Z> [pitch] [yaw]");
                    }
                } else {
                    MinecraftBridge.printChatMessage("§cИспользование: .cam tp <X> <Y> <Z> [pitch] [yaw]");
                }
            }
            case "save" -> {
                if (parts.length >= 2) {
                    String name = RemoteInput.text(parts[1].toLowerCase(), 32);
                    if (name.isBlank() || (savedWaypoints.size() >= 50 && !savedWaypoints.containsKey(name))) {
                        MinecraftBridge.printChatMessage("§cНекорректное имя точки или достигнут лимит (50)");
                        break;
                    }
                    double[] pos = cameraController.getCurrentPosition();
                    float[] rot = cameraController.getCurrentRotation();
                    savedWaypoints.put(name, new double[]{pos[0], pos[1], pos[2], rot[0], rot[1]});
                    MinecraftBridge.printChatMessage(prefix + "§a💾 Точка '" + name + "' сохранена! (" +
                            Math.round(pos[0]) + ", " + Math.round(pos[1]) + ", " + Math.round(pos[2]) + ")");
                } else {
                    MinecraftBridge.printChatMessage("§cИспользование: .cam save <название>");
                }
            }
            case "goto", "load" -> {
                if (parts.length >= 2) {
                    String name = parts[1].toLowerCase();
                    double[] pt = savedWaypoints.get(name);
                    if (pt != null) {
                        cameraController.moveToPosition(pt[0], pt[1], pt[2], (float) pt[3], (float) pt[4], 2.0f);
                        MinecraftBridge.printChatMessage(prefix + "§a✈️ Перелёт к точке '" + name + "'!");
                    } else {
                        MinecraftBridge.printChatMessage("§cТочка '" + name + "' не найдена. Список: .cam list");
                    }
                } else {
                    MinecraftBridge.printChatMessage("§cИспользование: .cam goto <название>");
                }
            }
            case "list", "points" -> {
                if (savedWaypoints.isEmpty()) {
                    MinecraftBridge.printChatMessage(prefix + "§7Нет сохранённых точек. Используйте: .cam save <имя>");
                } else {
                    MinecraftBridge.printChatMessage(prefix + "§eСохранённые ракурсы:");
                    savedWaypoints.forEach((name, pt) -> MinecraftBridge.printChatMessage(
                            "§7 - §f" + name + " §7(" + Math.round(pt[0]) + ", " + Math.round(pt[1]) + ", " + Math.round(pt[2]) + ")"));
                }
            }
            case "lock", "player", "ctrl" -> {
                boolean playerCtrl = cameraController.togglePlayerControl();
                if (playerCtrl) {
                    MinecraftBridge.printChatMessage(prefix + "§a🔒 Камера зафиксирована! Управление на игроке (вы можете играть).");
                } else {
                    MinecraftBridge.printChatMessage(prefix + "§e🕹️ Управление на камере (полёт на WASD).");
                }
            }
            case "orbit" -> {
                double[] p = MinecraftBridge.getPlayerPos();
                double radius = 10.0;
                if (parts.length > 1) {
                    try { radius = Double.parseDouble(parts[1]); } catch (Exception ignored) {}
                    if (!Double.isFinite(radius)) radius = 10.0;
                    radius = Math.max(1.0, Math.min(200.0, radius));
                }
                JsonObject pkt = new JsonObject();
                JsonArray arr = new JsonArray();
                arr.add(p[0]); arr.add(p[1]); arr.add(p[2]);
                pkt.add("center", arr);
                pkt.addProperty("radius", radius);
                pkt.addProperty("speed", 15.0);
                pkt.addProperty("height", 3.5);
                cameraController.handleOrbit(pkt);
                ToastNotifier.showCameraMode("Орбита (" + Math.round(radius) + "м)");
                MinecraftBridge.printChatMessage(prefix + "§a🌀 Орбита вокруг вас запущена (радиус: " + radius + "м)!");
            }
            case "stop" -> {
                cameraController.handleEmergencyStop(new JsonObject());
                if (wsClient != null) {
                    wsClient.unlockEmergency();
                }
            }
            case "fov" -> {
                if (parts.length > 1) {
                    try {
                        int fov = Math.max(30, Math.min(110, Integer.parseInt(parts[1])));
                        cameraController.setCameraFov(fov);
                        MinecraftBridge.printChatMessage(prefix + "§d🔍 FOV камеры: " + fov + "°");
                    } catch (Exception e) {
                        MinecraftBridge.printChatMessage("§cИспользование: .cam fov <число>");
                    }
                } else {
                    MinecraftBridge.printChatMessage(prefix + "FOV камеры: " + cameraController.getCameraFov() + "°");
                }
            }
            case "free" -> {
                try {
                    Class<?> freecamClass = Class.forName("net.xolt.freecam.Freecam");
                    freecamClass.getMethod("toggle").invoke(null);
                    boolean isEnabled = (boolean) freecamClass.getMethod("isEnabled").invoke(null);
                    MinecraftBridge.printChatMessage(prefix + "Freecam: " + (isEnabled ? "§aВКЛ (летайте на WASD)" : "§cВЫКЛ"));
                } catch (Exception e) {
                    MinecraftBridge.printChatMessage("§cFreecam не найден.");
                }
            }
            default -> {
                MinecraftBridge.printChatMessage("§5§l=== ИИ ОПЕРАТОР OBLIVION ===");
                MinecraftBridge.printChatMessage("§d.aioper <запрос> §7- сказать ИИ-агенту (напр. §f.aioper облети меня и начни запись§7)");
                MinecraftBridge.printChatMessage("§d.cam hud [on|off|left|right|bottom] §7- мини-окошко превью и радара");
                MinecraftBridge.printChatMessage("§d.cam peek [сек] §7- заглянуть в кадр камеры (4с) и вернуться к игре");
                MinecraftBridge.printChatMessage("§d.cam set / clear / model §7- поставить / убрать 3D-камеру в мире");
                MinecraftBridge.printChatMessage("§d.cam rec [start|stop] §7- запись повтора (.aiorec) + OBS + уведомление");
                MinecraftBridge.printChatMessage("§b.cam replays §7- список сохранённых повторов (.aiorec)");
                MinecraftBridge.printChatMessage("§b.cam play [last|orbit <ник>|path|pause|speed|stop] §7- просмотр повтора");
                MinecraftBridge.printChatMessage("§b.cam render [last] [orbit <ник> [R]|path] §7- рендер в OBS без HUD");
                MinecraftBridge.printChatMessage("§d.cam key [add|play [сек]|list|del|clear] §7- точки пути (keyframes) и пролёт");
                MinecraftBridge.printChatMessage("§d.cam shader [list|имя|off] / text / letterbox §7- шейдеры, титры и 21:9");
                MinecraftBridge.printChatMessage("§d.cam status / toast §7- статус плагина/OBS/повторов / тест ачивки");
                MinecraftBridge.printChatMessage("§a.cam off / on §7- пауза / возобновить ИИ-оператора");
                MinecraftBridge.printChatMessage("§e.cam front / back / side / top §7- быстрые ракурсы");
                MinecraftBridge.printChatMessage("§e.cam orbit [R] §7- запустить облёт вокруг вас");
                MinecraftBridge.printChatMessage("§e.cam save / goto / list §7- сохранённые точки");
                MinecraftBridge.printChatMessage("§e.cam lock / tp X Y Z / fov <число> §7- управление камерой");
                MinecraftBridge.printChatMessage("§c.cam stop / unlock §7- стоп-кран и снятие блокировки");
                MinecraftBridge.printChatMessage("§7(Команды работают и через слэш: §f/cam ...§7, на сервере: §f/aiop§7)");
            }
        }
    }
}
