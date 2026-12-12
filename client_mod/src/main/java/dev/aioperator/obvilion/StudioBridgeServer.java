package dev.aioperator.obvilion;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * StudioBridgeServer — локальный HTTP-мост (строго 127.0.0.1:28420) для отдельного приложения
 * «OBLIVION Cinema Studio». Позволяет видеоредактору мгновенно:
 *  - читать список повторов, игроков в кадре, установленных шейдеров Iris и таймлайн,
 *  - запускать повтор/рендер в OBS, менять шейдеры, FOV, скорость, паузу,
 *  - захватывать текущую позицию камеры как Keyframe и добавлять кино-титры в реальном времени!
 */
public final class StudioBridgeServer {

    public static final int PORT = 28420;
    private static final StudioBridgeServer INSTANCE = new StudioBridgeServer();
    private static final Gson GSON = new Gson();

    private HttpServer server;

    private StudioBridgeServer() {}

    public static StudioBridgeServer getInstance() {
        return INSTANCE;
    }

    public synchronized void start() {
        if (server != null) return;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
            server.createContext("/api/state", this::handleState);
            server.createContext("/api/play", this::handlePlay);
            server.createContext("/api/control", this::handleControl);
            server.createContext("/api/shader", this::handleShader);
            server.createContext("/api/timeline", this::handleTimeline);
            server.createContext("/api/keyframe/capture", this::handleCaptureKeyframe);
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "ai-operator-studio-bridge");
                t.setDaemon(true);
                return t;
            }));
            server.start();
            AiOperatorClient.LOGGER.info("[StudioBridge] 🎬 Локальный мост для OBLIVION Cinema Studio запущен на http://127.0.0.1:{}", PORT);
        } catch (Throwable t) {
            AiOperatorClient.LOGGER.warn("[StudioBridge] Не удалось запустить локальный мост ({}): {}", PORT, t.getMessage());
        }
    }

    private void handleState(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;

        ReplayPlayer rp = ReplayPlayer.getInstance();
        CinemaTimeline tl = CinemaTimeline.getInstance();
        JsonObject root = new JsonObject();

        root.addProperty("connected", true);
        root.addProperty("mc_version", MinecraftBridge.getGameVersion());
        root.addProperty("obs_connected", ObsLocalBridge.getInstance().isConnected());
        root.addProperty("iris_loaded", IrisShaderBridge.isIrisLoaded());
        root.addProperty("emotecraft_loaded", EmotecraftBridge.isAvailable());
        root.addProperty("current_shader", IrisShaderBridge.getCurrentShaderPack());
        root.addProperty("fov", MinecraftBridge.getFov());
        root.addProperty("camera_fov", AiOperatorClient.cameraFov());
        root.addProperty("in_world", MinecraftBridge.isPlayerInWorld());

        // Статус плеера
        JsonObject replayObj = new JsonObject();
        replayObj.addProperty("active", rp.isActive());
        replayObj.addProperty("paused", rp.isPaused());
        replayObj.addProperty("speed", rp.getSpeed());
        replayObj.addProperty("current_sec", rp.getCurrentClipSec());
        replayObj.addProperty("duration_sec", rp.getClipDurationSec());
        replayObj.addProperty("file", rp.getCurrentFileName());
        replayObj.addProperty("hide_nametags", rp.isHideNametags());
        root.add("replay", replayObj);

        // Список файлов повторов
        JsonArray replaysArr = new JsonArray();
        for (Path p : rp.listReplays()) {
            JsonObject item = new JsonObject();
            item.addProperty("name", p.getFileName().toString());
            try {
                item.addProperty("size_bytes", Files.size(p));
                item.addProperty("modified_ms", Files.getLastModifiedTime(p).toMillis());
            } catch (IOException ignored) {}
            replaysArr.add(item);
        }
        root.add("replays", replaysArr);

        // Список установленных шейдеров Iris
        JsonArray shadersArr = new JsonArray();
        for (String pack : IrisShaderBridge.listShaderPacks()) {
            shadersArr.add(pack);
        }
        root.add("shaders", shadersArr);

        // Игроки в текущей сцене (для авто-облёта!)
        JsonArray playersArr = new JsonArray();
        for (String name : rp.listPlayersInScene()) {
            playersArr.add(name);
        }
        root.add("players", playersArr);

        // Таймлайн (режим камеры, орбита, keyframes, титры, letterbox)
        JsonObject tlObj = new JsonObject();
        tlObj.addProperty("camera_mode", tl.getCameraMode().name());
        tlObj.addProperty("orbit_target", tl.getOrbitTarget());
        tlObj.addProperty("orbit_radius", tl.getOrbitRadius());
        tlObj.addProperty("orbit_speed", tl.getOrbitSpeedDeg());
        tlObj.addProperty("orbit_height", tl.getOrbitHeight());
        tlObj.addProperty("letterbox", tl.isLetterboxEnabled());

        JsonArray kfArr = new JsonArray();
        for (CinemaTimeline.Keyframe k : tl.getKeyframes()) {
            JsonObject ko = new JsonObject();
            ko.addProperty("id", k.id);
            ko.addProperty("time_sec", k.timeSec);
            ko.addProperty("x", k.x);
            ko.addProperty("y", k.y);
            ko.addProperty("z", k.z);
            ko.addProperty("pitch", k.pitch);
            ko.addProperty("yaw", k.yaw);
            ko.addProperty("fov", k.fov);
            kfArr.add(ko);
        }
        tlObj.add("keyframes", kfArr);

        JsonArray txtArr = new JsonArray();
        for (CinemaTimeline.TextOverlay ov : tl.getTextOverlays()) {
            JsonObject to = new JsonObject();
            to.addProperty("id", ov.id);
            to.addProperty("text", ov.text);
            to.addProperty("subtitle", ov.subtitle);
            to.addProperty("start_sec", ov.startSec);
            to.addProperty("end_sec", ov.endSec);
            to.addProperty("position", ov.position);
            to.addProperty("style", ov.style);
            to.addProperty("color", String.format("#%06X", ov.colorArgb & 0xFFFFFF));
            to.addProperty("scale", ov.scale);
            txtArr.add(to);
        }
        tlObj.add("texts", txtArr);
        root.add("timeline", tlObj);

        sendJson(ex, 200, root);
    }

    private void handlePlay(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        JsonObject body = readJsonBody(ex);
        String fileQuery = str(body, "file", "last");
        boolean autoRender = bool(body, "render", false);

        if (body.has("mode")) {
            applyModeFromJson(body);
        }

        Path file = ReplayPlayer.getInstance().resolveReplayFile(fileQuery);
        JsonObject resp = new JsonObject();
        if (file == null) {
            resp.addProperty("ok", false);
            resp.addProperty("error", "Файл повтора не найден: " + fileQuery);
            sendJson(ex, 404, resp);
            return;
        }

        ReplayPlayer.getInstance().startPlayback(file, autoRender);
        resp.addProperty("ok", true);
        resp.addProperty("file", file.getFileName().toString());
        resp.addProperty("render", autoRender);
        sendJson(ex, 200, resp);
    }

    private void handleControl(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        JsonObject body = readJsonBody(ex);
        String action = str(body, "action", "").toLowerCase();
        ReplayPlayer rp = ReplayPlayer.getInstance();
        JsonObject resp = new JsonObject();
        resp.addProperty("ok", true);

        switch (action) {
            case "pause", "toggle_pause" -> resp.addProperty("paused", rp.togglePause());
            case "speed" -> {
                rp.setSpeed(num(body, "value", 1.0));
                resp.addProperty("speed", rp.getSpeed());
            }
            case "restart" -> rp.restart();
            case "stop" -> rp.stopPlayback(true, true);
            case "menu" -> rp.stopPlayback(true, false);
            case "names" -> {
                boolean hide = body.has("hide") ? body.get("hide").getAsBoolean() : !rp.isHideNametags();
                resp.addProperty("hide_nametags", rp.setHideNametags(hide));
            }
            case "fov" -> {
                int fov = (int) Math.max(30, Math.min(110, Math.round(num(body, "value", 70.0))));
                MinecraftBridge.setFov(fov);
                OperatorWebSocketClient ws = AiOperatorClient.getWsClient();
                if (ws != null) ws.getCameraController().setCameraFov(fov);
                resp.addProperty("fov", fov);
            }
            default -> {
                resp.addProperty("ok", false);
                resp.addProperty("error", "Неизвестное действие: " + action);
            }
        }
        sendJson(ex, 200, resp);
    }

    private void handleShader(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        JsonObject body = readJsonBody(ex);
        String pack = str(body, "pack", "none");
        String applied = IrisShaderBridge.applyShaderPack(pack);
        JsonObject resp = new JsonObject();
        resp.addProperty("ok", applied != null);
        resp.addProperty("shader", applied != null ? applied : "none");
        sendJson(ex, 200, resp);
    }

    private void handleTimeline(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        JsonObject body = readJsonBody(ex);
        CinemaTimeline tl = CinemaTimeline.getInstance();

        applyModeFromJson(body);

        if (body.has("letterbox")) {
            tl.setLetterboxEnabled(body.get("letterbox").getAsBoolean());
        }

        if (body.has("texts") && body.get("texts").isJsonArray()) {
            List<CinemaTimeline.TextOverlay> list = new ArrayList<>();
            for (JsonElement el : body.getAsJsonArray("texts")) {
                if (!el.isJsonObject()) continue;
                JsonObject o = el.getAsJsonObject();
                CinemaTimeline.TextOverlay ov = new CinemaTimeline.TextOverlay(
                        str(o, "text", ""),
                        str(o, "subtitle", ""),
                        num(o, "start_sec", 0.0),
                        num(o, "end_sec", 5.0),
                        str(o, "position", "center"),
                        str(o, "style", "neon"),
                        parseColor(str(o, "color", "#FFFFFF")),
                        (float) num(o, "scale", 1.6)
                );
                if (o.has("id") && !o.get("id").getAsString().isBlank()) {
                    ov.id = o.get("id").getAsString();
                }
                list.add(ov);
            }
            tl.setTextOverlays(list);
        }

        if (body.has("keyframes") && body.get("keyframes").isJsonArray()) {
            List<CinemaTimeline.Keyframe> kfs = new ArrayList<>();
            for (JsonElement el : body.getAsJsonArray("keyframes")) {
                if (!el.isJsonObject()) continue;
                JsonObject o = el.getAsJsonObject();
                CinemaTimeline.Keyframe kf = new CinemaTimeline.Keyframe(
                        num(o, "time_sec", 0.0),
                        num(o, "x", 0.0),
                        num(o, "y", 80.0),
                        num(o, "z", 0.0),
                        (float) num(o, "pitch", 0.0),
                        (float) num(o, "yaw", 0.0),
                        (int) Math.round(num(o, "fov", 70.0))
                );
                if (o.has("id") && !o.get("id").getAsString().isBlank()) {
                    kf.id = o.get("id").getAsString();
                }
                kfs.add(kf);
            }
            tl.setKeyframes(kfs);
        }

        JsonObject resp = new JsonObject();
        resp.addProperty("ok", true);
        sendJson(ex, 200, resp);
    }

    private void handleCaptureKeyframe(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        JsonObject body = readJsonBody(ex);
        Double explicitTime = body.has("time_sec") ? num(body, "time_sec", 0.0) : null;
        CinemaTimeline.Keyframe kf = ReplayPlayer.getInstance().captureCurrentViewerKeyframe(explicitTime);
        JsonObject resp = new JsonObject();
        if (kf == null) {
            resp.addProperty("ok", false);
            resp.addProperty("error", "Игрок не в мире/повторе");
            sendJson(ex, 400, resp);
            return;
        }
        resp.addProperty("ok", true);
        resp.addProperty("id", kf.id);
        resp.addProperty("time_sec", kf.timeSec);
        resp.addProperty("x", kf.x);
        resp.addProperty("y", kf.y);
        resp.addProperty("z", kf.z);
        resp.addProperty("fov", kf.fov);
        sendJson(ex, 200, resp);
    }

    private static void applyModeFromJson(JsonObject body) {
        CinemaTimeline tl = CinemaTimeline.getInstance();
        String modeStr = str(body, "camera_mode", str(body, "mode", ""));
        if (body.has("orbit_target") || body.has("orbit_radius") || body.has("orbit_speed") || body.has("orbit_height")) {
            tl.configureOrbit(
                    str(body, "orbit_target", tl.getOrbitTarget()),
                    num(body, "orbit_radius", tl.getOrbitRadius()),
                    num(body, "orbit_speed", tl.getOrbitSpeedDeg()),
                    num(body, "orbit_height", tl.getOrbitHeight())
            );
        }
        if (!modeStr.isBlank()) {
            try {
                tl.setCameraMode(CinemaTimeline.CameraMode.valueOf(modeStr.trim().toUpperCase()));
            } catch (IllegalArgumentException ignored) {}
        }
    }

    private static int parseColor(String hex) {
        try {
            String clean = hex.replace("#", "").trim();
            return 0xFF000000 | Integer.parseInt(clean, 16);
        } catch (Throwable ignored) {
            return 0xFFFFFFFF;
        }
    }

    private static boolean handleCorsPreflight(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return true;
        }
        return false;
    }

    private static JsonObject readJsonBody(HttpExchange ex) throws IOException {
        try (InputStream is = ex.getRequestBody()) {
            String raw = new String(is.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) return new JsonObject();
            JsonObject obj = GSON.fromJson(raw, JsonObject.class);
            return obj != null ? obj : new JsonObject();
        } catch (Throwable ignored) {
            return new JsonObject();
        }
    }

    private static void sendJson(HttpExchange ex, int status, JsonObject obj) throws IOException {
        byte[] bytes = GSON.toJson(obj).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String str(JsonObject o, String k, String def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : def;
    }

    private static boolean bool(JsonObject o, String k, boolean def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsBoolean() : def;
    }

    private static double num(JsonObject o, String k, double def) {
        try {
            return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsDouble() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }
}
