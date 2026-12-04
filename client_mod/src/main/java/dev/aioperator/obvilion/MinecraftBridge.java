package dev.aioperator.obvilion;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.Executor;

/**
 * MinecraftBridge — универсальный мост к клиенту Minecraft.
 * Использует рефлексию с поддержкой всех маппингов:
 *  - Mojang unobfuscated (Minecraft 26.1 – 26.2+)
 *  - Yarn (dev-среда 1.21.x)
 *  - Intermediary (релизный Fabric 1.21.1 – 1.21.11)
 *
 * Предоставляет единый API для позиции, FOV, FPS, чата, ActionBar
 * и всплывающих уведомлений «как ачивка» (Minecraft Toast) с брендингом «ИИ Оператор OBLIVION».
 */
public class MinecraftBridge {

    public static final String BRAND_NAME = "ИИ Оператор OBLIVION";
    public static final String BRAND_TOAST_TITLE = "§d§lИИ Оператор OBLIVION";
    public static final String CHAT_PREFIX = "§5[§dИИ Оператор OBLIVION§5] §r";

    private static Class<?> mcClass;
    private static Object mcInstance;

    // Кэш для Toast-уведомлений
    private static Object cachedOblivionToastId;
    private static volatile boolean toastInitLogged = false;

    // ─── Minecraft Instance ────────────────────────────────────────────────────

    public static Object getMinecraft() {
        if (mcInstance == null) {
            // 1. Mojang mappings (Minecraft 26.1 / 26.2+ unobfuscated)
            mcInstance = tryLoadMinecraft("net.minecraft.client.Minecraft", "getInstance");
            // 2. Yarn mappings (1.21.x dev)
            if (mcInstance == null) {
                mcInstance = tryLoadMinecraft("net.minecraft.client.MinecraftClient", "getInstance");
            }
            // 3. Intermediary mappings (production Fabric 1.21.1 – 1.21.11)
            if (mcInstance == null) {
                mcInstance = tryLoadMinecraft("net.minecraft.class_310", "method_1551");
            }
        }
        return mcInstance;
    }

    private static Object tryLoadMinecraft(String className, String getInstanceMethod) {
        try {
            Class<?> cls = Class.forName(className);
            Object inst = cls.getMethod(getInstanceMethod).invoke(null);
            if (inst != null) {
                mcClass = cls;
                return inst;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static void execute(Runnable runnable) {
        Object mc = getMinecraft();
        if (mc instanceof Executor executor) {
            executor.execute(runnable);
        } else {
            runnable.run();
        }
    }

    // ─── Версия Minecraft и совместимость ──────────────────────────────────────

    public static String getGameVersion() {
        return getMinecraftVersion();
    }

    public static boolean isFlashbackLoaded() {
        try {
            return FabricLoader.getInstance().isModLoaded("flashback");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Возвращает Font / TextRenderer для отрисовки текста в HUD (Mojang 26.x / Yarn / Intermediary). */
    public static Object getFontRenderer() {
        Object mc = getMinecraft();
        if (mc == null) return null;
        return getFieldValue(mc, "font", "textRenderer", "field_1772");
    }

    /** Возвращает true, если игрок скрыл интерфейс клавишей F1 (чтобы чистая запись не засорялась HUD). */
    public static boolean isHudHidden() {
        Object mc = getMinecraft();
        if (mc == null) return false;
        Object options = getFieldValue(mc, "options", "field_1690");
        if (options == null) return false;
        Object hidden = getFieldValue(options, "hideGui", "hudHidden", "field_1842");
        return Boolean.TRUE.equals(hidden);
    }

    public static String getMinecraftVersion() {
        try {
            var opt = FabricLoader.getInstance().getModContainer("minecraft");
            if (opt.isPresent()) {
                return opt.get().getMetadata().getVersion().getFriendlyString();
            }
        } catch (Throwable ignored) {}

        Object mc = getMinecraft();
        if (mc != null && mcClass != null) {
            Object v = invokeNoArg(mc, "getLaunchedVersion", "getGameVersion", "method_1515");
            if (v instanceof String s && !s.isEmpty()) return s;
        }
        return "unknown";
    }

    // ─── Игрок ─────────────────────────────────────────────────────────────────

    public static Object getPlayer() {
        Object mc = getMinecraft();
        if (mc == null || mcClass == null) return null;
        return getFieldValue(mc, "player", "field_1724");
    }

    public static boolean isPlayerInWorld() {
        return getPlayer() != null;
    }

    public static String getPlayerName() {
        Object player = getPlayer();
        if (player == null) return "Unknown";
        try {
            Object profile = invokeNoArg(player, "getGameProfile", "method_7334");
            if (profile != null) {
                Object name = invokeNoArg(profile, "getName", "name");
                if (name instanceof String s && !s.isEmpty()) return s;
            }
            Object scoreboardName = invokeNoArg(player, "getScoreboardName", "getNameForScoreboard", "method_5820");
            if (scoreboardName instanceof String s && !s.isEmpty()) return s;
        } catch (Throwable ignored) {}
        return "Unknown";
    }

    public static double[] getPlayerPos() {
        Object player = getPlayer();
        if (player == null) return new double[]{0, 100, 0};
        try {
            Double x = invokeDouble(player, "getX", "method_23317");
            Double y = invokeDouble(player, "getY", "method_23318");
            Double z = invokeDouble(player, "getZ", "method_23321");
            if (x != null && y != null && z != null) {
                return new double[]{x, y, z};
            }
        } catch (Throwable ignored) {}
        return new double[]{0, 100, 0};
    }

    public static float[] getPlayerRot() {
        Object player = getPlayer();
        if (player == null) return new float[]{0, 0};
        try {
            Float pitch = invokeFloat(player, "getXRot", "getPitch", "method_36455");
            Float yaw = invokeFloat(player, "getYRot", "getYaw", "method_36454");
            if (pitch != null && yaw != null) {
                return new float[]{pitch, yaw};
            }
        } catch (Throwable ignored) {}
        return new float[]{0, 0};
    }

    // ─── FPS и FOV ─────────────────────────────────────────────────────────────

    public static int getFps() {
        Object mc = getMinecraft();
        if (mc == null) return 60;
        Object fps = invokeNoArg(mc, "getFps", "getCurrentFps", "method_47599");
        return (fps instanceof Integer i) ? i : 60;
    }

    public static int getFov() {
        Object mc = getMinecraft();
        if (mc == null) return 70;
        try {
            Object options = getFieldValue(mc, "options", "field_1690");
            if (options == null) return 70;
            Object fovOption = invokeNoArg(options, "fov", "getFov", "method_41808");
            if (fovOption == null) return 70;
            Object val = invokeNoArg(fovOption, "get", "getValue", "method_41753");
            if (val instanceof Integer i) return i;
        } catch (Throwable ignored) {}
        return 70;
    }

    public static void setFov(int fov) {
        execute(() -> {
            try {
                Object mc = getMinecraft();
                if (mc == null) return;
                Object options = getFieldValue(mc, "options", "field_1690");
                if (options == null) return;
                Object fovOption = invokeNoArg(options, "fov", "getFov", "method_41808");
                if (fovOption == null) return;
                for (String mName : new String[]{"set", "setValue", "method_41748"}) {
                    try {
                        fovOption.getClass().getMethod(mName, Object.class).invoke(fovOption, fov);
                        return;
                    } catch (NoSuchMethodException ignored) {}
                }
            } catch (Throwable ignored) {}
        });
    }

    // ─── Всплывающие уведомления «как ачивка» (Minecraft Toast) ───────────────

    /**
     * Показывает фирменное всплывающее уведомление «как ачивка» в правом верхнем углу экрана
     * с заголовком «ИИ Оператор OBLIVION».
     */
    public static void showOblivionToast(String subtitle) {
        showToast(BRAND_TOAST_TITLE, subtitle);
    }

    /**
     * Показывает всплывающее системное уведомление (Toast) в стиле достижения Minecraft.
     * Работает на Mojang (26.1–26.2), Yarn (1.21.x dev) и Intermediary (1.21.1–1.21.11).
     */
    public static void showToast(String title, String subtitle) {
        execute(() -> {
            try {
                Object mc = getMinecraft();
                if (mc == null) return;

                Object toastManager = resolveToastManager(mc);
                if (toastManager == null) {
                    AiOperatorClient.LOGGER.debug("[Toast] ToastManager не найден, fallback на ActionBar");
                    showActionBarInternal(title + " §7— §f" + subtitle);
                    return;
                }

                Object titleComp = createTextComponent(title);
                Object subtitleComp = subtitle != null && !subtitle.isEmpty()
                        ? createTextComponent(subtitle)
                        : null;
                if (titleComp == null) return;

                Class<?> textClass = resolveTextInterface(titleComp);
                Class<?> systemToastClass = resolveSystemToastClass();
                if (systemToastClass == null) {
                    showActionBarInternal(title + " §7— §f" + subtitle);
                    return;
                }

                Class<?> toastTypeClass = resolveSystemToastIdClass(systemToastClass);
                Object toastId = getOrCreateToastId(toastTypeClass);
                if (toastId == null) {
                    showActionBarInternal(title + " §7— §f" + subtitle);
                    return;
                }

                // Способ 1: статический метод SystemToast.addOrUpdate / SystemToast.show / method_1990
                // (плавно обновляет тост «ИИ Оператор OBLIVION», не плодя дубликаты!)
                for (String methodName : new String[]{"addOrUpdate", "show", "method_1990", "add", "method_27024"}) {
                    Method m = findStaticToastMethod(systemToastClass, methodName, toastManager.getClass(), toastTypeClass, textClass);
                    if (m != null) {
                        m.invoke(null, toastManager, toastId, titleComp, subtitleComp);
                        if (!toastInitLogged) {
                            toastInitLogged = true;
                            AiOperatorClient.LOGGER.info("[Toast] ✅ Toast-уведомления активны ({}#{})",
                                    systemToastClass.getSimpleName(), methodName);
                        }
                        return;
                    }
                }

                // Способ 2: конструктор new SystemToast(toastId, title, subtitle) + toastManager.addToast(toast)
                Constructor<?> ctor = systemToastClass.getConstructor(toastTypeClass, textClass, textClass);
                Object toastInstance = ctor.newInstance(toastId, titleComp, subtitleComp);

                if (addToastToManager(toastManager, toastInstance)) {
                    if (!toastInitLogged) {
                        toastInitLogged = true;
                        AiOperatorClient.LOGGER.info("[Toast] ✅ Toast-уведомления активны (через конструктор)");
                    }
                    return;
                }

                // Fallback на ActionBar, если всё не подошло
                showActionBarInternal(title + " §7— §f" + subtitle);
            } catch (Throwable t) {
                AiOperatorClient.LOGGER.warn("[Toast] Ошибка показа Toast: {}", t.getMessage());
                showActionBarInternal(title + " §7— §f" + subtitle);
            }
        });
    }

    private static Object resolveToastManager(Object mc) {
        // Прямые геттеры (Mojang / Yarn / Intermediary)
        Object tm = invokeNoArg(mc, "getToastManager", "getToasts", "method_1566");
        if (tm != null) return tm;

        // Поиск в объекте gui (на случай новых снапшотов 26.x)
        Object gui = getFieldValue(mc, "gui", "inGameHud", "field_1705");
        if (gui != null) {
            tm = invokeNoArg(gui, "toastManager", "getToastManager");
            if (tm != null) return tm;
        }

        // Последний резерв: сканируем поля Minecraft на тип ToastManager / ToastComponent / class_374
        for (Field f : mc.getClass().getDeclaredFields()) {
            String typeName = f.getType().getName();
            if (typeName.endsWith("ToastManager") || typeName.endsWith("ToastComponent") || typeName.endsWith("class_374")) {
                try {
                    f.setAccessible(true);
                    Object val = f.get(mc);
                    if (val != null) return val;
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static Class<?> resolveSystemToastClass() {
        for (String name : new String[]{
                "net.minecraft.client.gui.components.toasts.SystemToast", // Mojang 26.x
                "net.minecraft.client.toast.SystemToast",                 // Yarn 1.21.x
                "net.minecraft.class_370"                                 // Intermediary 1.21.1–1.21.11
        }) {
            try {
                return Class.forName(name);
            } catch (ClassNotFoundException ignored) {}
        }
        return null;
    }

    private static Class<?> resolveSystemToastIdClass(Class<?> systemToastClass) {
        for (Class<?> inner : systemToastClass.getDeclaredClasses()) {
            String sn = inner.getSimpleName();
            if (sn.equals("SystemToastId") || sn.equals("Type") || sn.equals("class_9037")) {
                return inner;
            }
        }
        Class<?>[] declared = systemToastClass.getDeclaredClasses();
        return declared.length > 0 ? declared[0] : null;
    }

    private static Object getOrCreateToastId(Class<?> toastTypeClass) {
        if (toastTypeClass == null) return null;
        if (cachedOblivionToastId != null && toastTypeClass.isInstance(cachedOblivionToastId)) {
            return cachedOblivionToastId;
        }

        // Пытаемся создать собственный ID с длительностью 4500 мс (4.5 сек — комфортно читается!)
        try {
            Constructor<?> longCtor = toastTypeClass.getConstructor(long.class);
            cachedOblivionToastId = longCtor.newInstance(4500L);
            return cachedOblivionToastId;
        } catch (Throwable ignored) {}

        // 0-арг конструктор
        try {
            Constructor<?> defaultCtor = toastTypeClass.getConstructor();
            cachedOblivionToastId = defaultCtor.newInstance();
            return cachedOblivionToastId;
        } catch (Throwable ignored) {}

        // Резерв: первое статическое поле того же типа (например NARRATOR_TOGGLE / PERIODIC_NOTIFICATION)
        for (Field f : toastTypeClass.getFields()) {
            if (Modifier.isStatic(f.getModifiers()) && toastTypeClass.isAssignableFrom(f.getType())) {
                try {
                    cachedOblivionToastId = f.get(null);
                    if (cachedOblivionToastId != null) return cachedOblivionToastId;
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static Method findStaticToastMethod(Class<?> systemToastClass, String name,
                                                Class<?> managerCls, Class<?> typeCls, Class<?> textCls) {
        for (Method m : systemToastClass.getMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            if (!m.getName().equals(name)) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 4
                    && p[0].isAssignableFrom(managerCls)
                    && p[1].isAssignableFrom(typeCls)
                    && p[2].isAssignableFrom(textCls)
                    && p[3].isAssignableFrom(textCls)) {
                return m;
            }
        }
        return null;
    }

    private static boolean addToastToManager(Object toastManager, Object toastInstance) {
        for (Method m : toastManager.getClass().getMethods()) {
            if (m.getParameterCount() == 1 && m.getParameterTypes()[0].isAssignableFrom(toastInstance.getClass())) {
                String n = m.getName();
                if (n.equals("addToast") || n.equals("add") || n.equals("method_1999")) {
                    try {
                        m.invoke(toastManager, toastInstance);
                        return true;
                    } catch (Throwable ignored) {}
                }
            }
        }
        return false;
    }

    // ─── Text / Component + Чат + ActionBar ────────────────────────────────────

    public static Object createTextComponent(String message) {
        String safe = message != null ? message : "";
        // 1. Mojang mappings (26.x)
        Object comp = tryStaticStringMethod("net.minecraft.network.chat.Component", "literal", safe);
        if (comp != null) return comp;
        // 2. Yarn mappings (1.21.x dev)
        comp = tryStaticStringMethod("net.minecraft.text.Text", "literal", safe);
        if (comp != null) return comp;
        // 3. Intermediary mappings (1.21.1 – 1.21.11)
        return tryStaticStringMethod("net.minecraft.class_2561", "method_43470", safe);
    }

    private static Class<?> resolveTextInterface(Object textObj) {
        for (String name : new String[]{
                "net.minecraft.network.chat.Component",
                "net.minecraft.text.Text",
                "net.minecraft.class_2561"
        }) {
            try {
                Class<?> cls = Class.forName(name);
                if (cls.isInstance(textObj)) return cls;
            } catch (ClassNotFoundException ignored) {}
        }
        return textObj.getClass();
    }

    private static Object tryStaticStringMethod(String className, String methodName, String arg) {
        try {
            Class<?> cls = Class.forName(className);
            return cls.getMethod(methodName, String.class).invoke(null, arg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void printChatMessage(String message) {
        execute(() -> sendPlayerMessageInternal(message, false));
    }

    public static void showActionBar(String message) {
        execute(() -> showActionBarInternal(message));
    }

    private static void showActionBarInternal(String message) {
        sendPlayerMessageInternal(message, true);
    }

    private static void sendPlayerMessageInternal(String message, boolean actionBar) {
        try {
            Object player = getPlayer();
            if (player == null) return;

            Object comp = createTextComponent(message);
            if (comp == null) return;
            Class<?> textClass = resolveTextInterface(comp);

            // (Component/Text, boolean overlay/actionBar) — Mojang, Yarn, Intermediary
            for (String mName : new String[]{"displayClientMessage", "sendMessage", "method_7353"}) {
                try {
                    player.getClass().getMethod(mName, textClass, boolean.class).invoke(player, comp, actionBar);
                    return;
                } catch (NoSuchMethodException ignored) {}
            }

            // (Component/Text) — резерв для чата
            for (String mName : new String[]{"sendSystemMessage", "sendMessage"}) {
                try {
                    player.getClass().getMethod(mName, textClass).invoke(player, comp);
                    return;
                } catch (NoSuchMethodException ignored) {}
            }
        } catch (Throwable e) {
            AiOperatorClient.LOGGER.error("[ИИ Оператор OBLIVION] Ошибка вывода сообщения: {}", e.getMessage());
        }
    }

    // ─── Вспомогательные reflection-методы ─────────────────────────────────────

    private static Object getFieldValue(Object obj, String... names) {
        Class<?> cls = obj.getClass();
        for (String name : names) {
            try {
                return cls.getField(name).get(obj);
            } catch (Throwable ignored) {}
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Object invokeNoArg(Object obj, String... methodNames) {
        Class<?> cls = obj.getClass();
        for (String name : methodNames) {
            try {
                return cls.getMethod(name).invoke(obj);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Double invokeDouble(Object obj, String... methodNames) {
        Object res = invokeNoArg(obj, methodNames);
        return (res instanceof Number n) ? n.doubleValue() : null;
    }

    private static Float invokeFloat(Object obj, String... methodNames) {
        Object res = invokeNoArg(obj, methodNames);
        return (res instanceof Number n) ? n.floatValue() : null;
    }
}
