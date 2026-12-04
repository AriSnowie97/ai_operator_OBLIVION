package dev.aioperator.oblivion.plugin;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * AiOperatorCommand — серверная команда /aiop (алиасы /aioperator, /oblivioncam)
 * с автодополнением (TabCompleter) для системы «ИИ Оператор OBLIVION».
 */
public final class AiOperatorCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS = Arrays.asList("ai", "status", "list", "rec", "cam", "toast", "reload", "help");
    private static final List<String> REC_MODES = Arrays.asList("start", "stop", "toggle");
    private static final List<String> CAM_ACTIONS = Arrays.asList("hud", "peek", "set", "front", "back", "side", "top", "orbit", "off", "on", "stop", "fov");

    private final AiOperatorPlugin plugin;
    private final OperatorSessionManager sessions;

    public AiOperatorCommand(AiOperatorPlugin plugin, OperatorSessionManager sessions) {
        this.plugin = plugin;
        this.sessions = sessions;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase() : "help";

        // Explicit permission gate for every action that talks to a client mod (not only plugin.yml's command permission)
        switch (sub) {
            case "ai", "cam", "rec", "toast" -> {
                if (!sender.hasPermission("aioperator.use")) {
                    sender.sendMessage(plugin.getChatPrefix() + "§cНедостаточно прав (требуется aioperator.use).");
                    return true;
                }
            }
            default -> { }
        }

        switch (sub) {
            case "ai"     -> handleAi(sender, args);
            case "status" -> handleStatus(sender);
            case "list"   -> handleList(sender);
            case "rec"    -> handleRec(sender, args);
            case "cam"    -> handleCam(sender, args);
            case "toast"  -> handleToast(sender, args);
            case "reload" -> handleReload(sender);
            default       -> sendHelp(sender);
        }
        return true;
    }

    private void handleAi(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(plugin.getChatPrefix() + "§cЭта команда доступна только в игре.");
            return;
        }
        if (!sessions.isAttached(player)) {
            sender.sendMessage(plugin.getChatPrefix() + "§cУ вас не подключён клиентский мод " + plugin.getBrandName() + ".");
            return;
        }
        if (args.length < 2) {
            player.sendMessage(plugin.getChatPrefix() + "§eИспользование: §f/aiop ai <запрос> §7(или сразу §f.ai <запрос>§7)");
            return;
        }
        String prompt = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        if (prompt.length() > 500) prompt = prompt.substring(0, 500);
        com.google.gson.JsonObject pkt = new com.google.gson.JsonObject();
        pkt.addProperty("type", "AI_PROMPT");
        pkt.addProperty("prompt", prompt);
        sessions.sendPacket(player, pkt);
    }

    private void handleStatus(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(plugin.getChatPrefix() + "Подключено игроков с модом: §d" + sessions.getAllSessions().size());
            return;
        }

        OperatorSessionManager.ModdedPlayerSession s = sessions.getSession(player.getUniqueId());
        if (s == null) {
            player.sendMessage(plugin.getChatPrefix() + "§eКлиентский мод §d" + plugin.getBrandName() + " §eне обнаружен.");
            player.sendMessage("§7Установите Fabric-мод §fai-operator-client.jar §7(1.21.1 – 26.2) в папку §fmods/§7, чтобы автоматически подключиться к серверу.");
            return;
        }

        player.sendMessage("§5§l=== " + plugin.getBrandName() + " ===");
        player.sendMessage("§7• Статус: §a✓ Подключён к серверу");
        player.sendMessage("§7• Версия мода: §fv" + s.getModVersion() + " §8(MC " + s.getMcVersion() + ")");
        player.sendMessage("§7• OBS Studio: " + (s.isObsConnected() ? "§a✓ Подключён" : "§7Не подключён"));
        player.sendMessage("§7• Запись: " + (s.isRecording() ? "§c● ИДЁТ ЗАПИСЬ" : "§7Ожидание"));
        player.sendMessage("§7• Камера: " + (s.isManualOverride()
                ? "§eПауза (обычная игра)"
                : (s.isFreecamActive() ? "§bСвободная камера" : "§aГотов")));
        if (s.isHasFlashback()) {
            player.sendMessage("§7• Flashback: §aобнаружен (совместимый режим)");
        }
    }

    private void handleList(CommandSender sender) {
        if (!sender.hasPermission("aioperator.list")) {
            sender.sendMessage(plugin.getChatPrefix() + "§cНедостаточно прав.");
            return;
        }

        Collection<OperatorSessionManager.ModdedPlayerSession> all = sessions.getAllSessions();
        sender.sendMessage("§5§l=== Игроки с модом " + plugin.getBrandName() + " (" + all.size() + ") ===");
        if (all.isEmpty()) {
            sender.sendMessage("§7Сейчас на сервере нет игроков с подключённым модом.");
            return;
        }

        for (OperatorSessionManager.ModdedPlayerSession s : all) {
            StringBuilder badges = new StringBuilder();
            if (s.isRecording())     badges.append(" §c[● REC]");
            if (s.isObsConnected())  badges.append(" §a[OBS]");
            if (s.isFreecamActive()) badges.append(" §b[Freecam]");
            if (s.isHasFlashback())  badges.append(" §d[Flashback]");
            sender.sendMessage("§7• §f" + s.getPlayerName() + " §8(v" + s.getModVersion() + ")" + badges);
        }
    }

    private void handleRec(CommandSender sender, String[] args) {
        String mode = args.length > 1 ? args[1].toLowerCase() : "toggle";
        Player target;

        if (args.length > 2) {
            if (!sender.hasPermission("aioperator.admin")) {
                sender.sendMessage(plugin.getChatPrefix() + "§cУправлять записью других игроков могут только администраторы.");
                return;
            }
            target = Bukkit.getPlayerExact(args[2]);
            if (target == null) {
                sender.sendMessage(plugin.getChatPrefix() + "§cИгрок '" + args[2] + "' не в сети.");
                return;
            }
        } else if (sender instanceof Player p) {
            target = p;
        } else {
            sender.sendMessage(plugin.getChatPrefix() + "§cИз консоли укажите игрока: /aiop rec <start|stop> <игрок>");
            return;
        }

        OperatorSessionManager.ModdedPlayerSession s = sessions.getSession(target.getUniqueId());
        if (s == null) {
            sender.sendMessage(plugin.getChatPrefix() + "§cУ игрока §f" + target.getName() + " §cне обнаружен мод " + plugin.getBrandName() + ".");
            return;
        }

        boolean shouldStart = switch (mode) {
            case "start", "on" -> true;
            case "stop", "off" -> false;
            default -> !s.isRecording();
        };

        sessions.sendRecordingCommand(target, shouldStart);
        sender.sendMessage(plugin.getChatPrefix()
                + (shouldStart ? "§c● Команда СТАРТ записи отправлена " : "§7⏹ Команда СТОП записи отправлена ")
                + "§f" + target.getName() + "§7.");
    }

    private void handleCam(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(plugin.getChatPrefix() + "§cЭта команда доступна только в игре.");
            return;
        }
        if (!sessions.isAttached(player)) {
            sender.sendMessage(plugin.getChatPrefix() + "§cУ вас не подключён клиентский мод " + plugin.getBrandName() + ".");
            return;
        }
        if (args.length < 2) {
            player.sendMessage(plugin.getChatPrefix() + "§eИспользование: §f/aiop cam <front|back|side|top|orbit|off|on|stop|fov> [значение]");
            return;
        }

        String action = args[1].toLowerCase();
        Double value = null;
        if (args.length >= 3) {
            try {
                value = Double.parseDouble(args[2]);
            } catch (NumberFormatException e) {
                player.sendMessage(plugin.getChatPrefix() + "§cНекорректное число: " + args[2]);
                return;
            }
        }

        sessions.sendCameraCommand(player, action, value);
        player.sendMessage(plugin.getChatPrefix() + "§aКоманда камеры §f" + action + " §aпередана в мод!");
    }

    private void handleToast(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(plugin.getChatPrefix() + "§eИспользование: §f/aiop toast <игрок|all> <текст>");
            return;
        }

        // Если обычный игрок пишет "/aiop toast <текст>" (без чужого ника) — показываем тестовый тост ему же
        Player directTarget = Bukkit.getPlayerExact(args[1]);
        boolean isAll = "all".equalsIgnoreCase(args[1]);

        if ((directTarget != null || isAll) && args.length >= 3) {
            if (!sender.hasPermission("aioperator.admin") && (! (sender instanceof Player p) || !p.equals(directTarget))) {
                sender.sendMessage(plugin.getChatPrefix() + "§cНедостаточно прав для отправки уведомлений другим игрокам.");
                return;
            }
            String text = capToast(String.join(" ", Arrays.copyOfRange(args, 2, args.length)));
            if (isAll) {
                int count = 0;
                for (OperatorSessionManager.ModdedPlayerSession s : sessions.getAllSessions()) {
                    Player p = Bukkit.getPlayer(s.getUuid());
                    if (p != null && p.isOnline()) {
                        sessions.sendToast(p, plugin.getToastTitle(), text);
                        count++;
                    }
                }
                sender.sendMessage(plugin.getChatPrefix() + "§aToast-уведомление отправлено §d" + count + " §aигрокам с модом!");
            } else {
                if (!sessions.isAttached(directTarget)) {
                    sender.sendMessage(plugin.getChatPrefix() + "§cУ игрока §f" + directTarget.getName() + " §cнет мода.");
                    return;
                }
                sessions.sendToast(directTarget, plugin.getToastTitle(), text);
                sender.sendMessage(plugin.getChatPrefix() + "§aToast-уведомление отправлено игроку §f" + directTarget.getName() + "§a!");
            }
            return;
        }

        if (sender instanceof Player self && sessions.isAttached(self)) {
            String text = capToast(String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
            sessions.sendToast(self, plugin.getToastTitle(), text);
            self.sendMessage(plugin.getChatPrefix() + "§aToast-уведомление показано!");
        } else {
            sender.sendMessage(plugin.getChatPrefix() + "§eИспользование: §f/aiop toast <игрок|all> <текст>");
        }
    }

    private static String capToast(String text) {
        return text.length() > 80 ? text.substring(0, 80) : text;
    }

    private void handleReload(CommandSender sender) {
        if (!sender.hasPermission("aioperator.admin")) {
            sender.sendMessage(plugin.getChatPrefix() + "§cНедостаточно прав (требуется aioperator.admin).");
            return;
        }
        plugin.reloadConfig();
        sessions.pushConfigToAll();
        sender.sendMessage(plugin.getChatPrefix() + "§aКонфигурация перезагружена и отправлена подключённым игрокам!");
    }

    private void sendHelp(CommandSender sender) {
        sender.sendMessage("§5§l=== " + plugin.getBrandName() + " (Серверный плагин) ===");
        sender.sendMessage("§d/aiop ai <запрос> §7— команда ИИ-агенту (напр. облети меня и запиши)");
        sender.sendMessage("§d/aiop status §7— проверить подключение вашего мода и OBS");
        sender.sendMessage("§d/aiop list §7— список игроков онлайн с модом и статусом [REC]");
        sender.sendMessage("§d/aiop rec [start|stop|toggle] §7— управление записью + ачивка");
        sender.sendMessage("§d/aiop cam <front|back|side|top|orbit|off|on|stop> §7— команды камеры");
        sender.sendMessage("§d/aiop toast <игрок|all> <текст> §7— отправить Toast-уведомление");
        if (sender.hasPermission("aioperator.admin")) {
            sender.sendMessage("§e/aiop reload §7— перезагрузить config.yml");
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return filterPrefix(SUBCOMMANDS, args[0]);
        }
        if (args.length == 2) {
            return switch (args[0].toLowerCase()) {
                case "rec"   -> filterPrefix(REC_MODES, args[1]);
                case "cam"   -> filterPrefix(CAM_ACTIONS, args[1]);
                case "toast" -> {
                    List<String> targets = new ArrayList<>();
                    if (sender.hasPermission("aioperator.admin")) targets.add("all");
                    for (OperatorSessionManager.ModdedPlayerSession s : sessions.getAllSessions()) {
                        targets.add(s.getPlayerName());
                    }
                    yield filterPrefix(targets, args[1]);
                }
                default -> Collections.emptyList();
            };
        }
        if (args.length == 3 && "rec".equalsIgnoreCase(args[0]) && sender.hasPermission("aioperator.admin")) {
            List<String> names = new ArrayList<>();
            for (OperatorSessionManager.ModdedPlayerSession s : sessions.getAllSessions()) {
                names.add(s.getPlayerName());
            }
            return filterPrefix(names, args[2]);
        }
        return Collections.emptyList();
    }

    private static List<String> filterPrefix(List<String> options, String prefix) {
        String lower = prefix == null ? "" : prefix.toLowerCase();
        List<String> out = new ArrayList<>();
        for (String opt : options) {
            if (opt.toLowerCase().startsWith(lower)) {
                out.add(opt);
            }
        }
        return out;
    }
}
