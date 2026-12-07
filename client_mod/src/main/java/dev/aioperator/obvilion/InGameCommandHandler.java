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
            if (trimmed.equals(".aioper") || trimmed.startsWith(".aioper ")) {
                String prompt = trimmed.replaceFirst("^\\.aioper", "").trim();
                handleAiChatPrompt(prompt, wsClient);
                return false;
            }
            if (trimmed.equals(".cam") || trimmed.startsWith(".cam ") || trimmed.equals(".op") || trimmed.startsWith(".op ")) {
                String args = trimmed.replaceFirst("^\\.(cam|op)", "").trim();
                handleCommand(args, cameraController, wsClient);
                return false;
            }
            return true;
        });

        ClientSendMessageEvents.ALLOW_COMMAND.register(command -> {
            String trimmed = command.trim();
            if (trimmed.equals("aioper") || trimmed.startsWith("aioper ")) {
                String prompt = trimmed.replaceFirst("^aioper", "").trim();
                handleAiChatPrompt(prompt, wsClient);
                return false;
            }
            if (trimmed.equals("cam") || trimmed.startsWith("cam ")) {
                String args = trimmed.replaceFirst("^cam", "").trim();
                handleCommand(args, cameraController, wsClient);
                return false;
            }
            return true;
        });

        AiOperatorClient.LOGGER.info("[ИИ Оператор OBLIVION] Внутриигровые команды чата (.cam / /cam) зарегистрированы!");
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
                ToastNotifier.showCameraMode("Точка камеры установлена");
                MinecraftBridge.printChatMessage(prefix + "§a📍 Камера отмечена здесь ("
                        + Math.round(pos[0]) + ", " + Math.round(pos[1]) + ", " + Math.round(pos[2])
                        + ")! §7Отойдите и проверьте ракурс через .cam peek.");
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
                MinecraftBridge.printChatMessage("§7• Minecraft: §f" + MinecraftBridge.getGameVersion()
                        + (MinecraftBridge.isFlashbackLoaded() ? " §d(+ Flashback)" : ""));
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
                MinecraftBridge.printChatMessage("§d.cam set §7- поставить маркер камеры здесь (играя от 1-го лица)");
                MinecraftBridge.printChatMessage("§d.cam rec [start|stop] §7- запись OBS + уведомление «как ачивка»");
                MinecraftBridge.printChatMessage("§d.cam status / toast §7- статус плагина/OBS / тест ачивки");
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
