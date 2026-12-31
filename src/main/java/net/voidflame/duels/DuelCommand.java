package net.voidflame.duels;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.*;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class DuelCommand implements CommandExecutor, TabCompleter {
    private final VoidFlameDuelsPlugin plugin;

    public DuelCommand(VoidFlameDuelsPlugin plugin) { this.plugin = plugin; }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Players only.");
            return true;
        }
        return switch (command.getName().toLowerCase(Locale.ROOT)) {
            case "duels" -> { plugin.nativeMenus().openQueue(p); yield true; }
            case "queue" -> queue(p, args);
            case "duel" -> duel(p, args);
            case "accept" -> accept(p, args);
            case "deny" -> deny(p, args);
            case "leave" -> leave(p);
            case "rematch" -> rematch(p, args);
            case "rejoin" -> rejoin(p);
            case "spectate" -> spectate(p, args);
            case "kiteditor" -> kitEditor(p, args);
            default -> true;
        };
    }

    private boolean queue(Player p, String[] args) {
        if (args.length == 0) { plugin.menu().open(p); return true; }
        if (args[0].equalsIgnoreCase("leave")) {
            p.sendMessage(plugin.queueManager().leave(p) ? plugin.message("left-queue") : plugin.message("not-queued"));
            return true;
        }
        boolean ranked = false;
        String kitArg = args[0];
        if (args.length >= 2 && (args[0].equalsIgnoreCase("ranked") || args[0].equalsIgnoreCase("unranked"))) {
            ranked = args[0].equalsIgnoreCase("ranked");
            kitArg = args[1];
        }
        KitType kit = parseKit(kitArg);
        if (kit == null) { p.sendMessage(plugin.message("unknown-kit")); return true; }
        UUID id = p.getUniqueId();
        if (plugin.partyManager().partyOf(id) != null) {
            p.sendMessage(plugin.message("party-cannot-queue"));
            return true;
        }
        if (plugin.matchManager().isInMatch(id) || plugin.matchManager().isDisconnected(id)
                || plugin.ffaManager().isInFfa(id) || plugin.spectatorManager().isSpectating(id)) {
            p.sendMessage(plugin.message("already-in-match"));
            return true;
        }
        if (plugin.kitEditorManager().isEditing(id)) {
            p.sendMessage(ChatColor.RED + "Finish or cancel the kit editor before joining a queue.");
            return true;
        }
        if (plugin.queueManager().isQueued(id)) {
            p.sendMessage(plugin.message("already-queued"));
            return true;
        }
        if (ranked && !plugin.getConfig().getBoolean("queue.ranked.enabled", true)) {
            p.sendMessage(ChatColor.RED + "Ranked queue is currently disabled.");
            return true;
        }
        boolean ok = plugin.queueManager().join(p, kit, ranked);
        String queueType = ranked ? "Ranked" : "Unranked";
        p.sendMessage(ok
                ? plugin.message("joined-queue").replace("<kit>", pretty(kit)).replace("<type>", queueType)
                : ChatColor.RED + "This queue is unavailable for the selected kit right now.");
        return true;
    }

    private boolean duel(Player p, String[] args) {
        if (!plugin.playerSettings().duelRequests(p)) { p.sendMessage(plugin.message("duel-unavailable")); return true; }
        if (args.length >= 2 && args[0].equalsIgnoreCase("accept")) {
            Player sender = Bukkit.getPlayerExact(args[1]);
            if (sender == null) { p.sendMessage(plugin.message("player-not-found")); return true; }
            DuelRequestManager.Request request = plugin.requests().getFrom(p, sender);
            if (request == null) { p.sendMessage(plugin.message("request-expired")); return true; }
            if (!acceptRequest(p, sender, request)) {
                p.sendMessage(plugin.message("duel-start-failed"));
                return true;
            }
            p.sendMessage(plugin.message("request-accepted"));
            return true;
        }
        if (args.length < 1) { p.sendMessage(ChatColor.YELLOW + "/duel <player> [kit]"); return true; }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target != null && !plugin.playerSettings().duelRequests(target)) { p.sendMessage(plugin.message("duel-unavailable")); return true; }
        if (target == null) { p.sendMessage(plugin.message("player-not-found")); return true; }
        KitType kit = args.length >= 2 ? parseKit(args[1]) : KitType.SWORD;
        if (kit == null) { p.sendMessage(plugin.message("unknown-kit")); return true; }
        if (!plugin.requests().send(p, target, kit)) {
            p.sendMessage(plugin.message("duel-unavailable"));
            return true;
        }
        p.sendMessage(plugin.message("duel-sent").replace("<player>", target.getName()));
        target.sendMessage(plugin.message("duel-received").replace("<player>", p.getName()).replace("<kit>", pretty(kit)));
        return true;
    }

    private boolean accept(Player p, String[] args) {
        DuelRequestManager.Request request;
        Player sender;
        if (args.length >= 1) {
            sender = Bukkit.getPlayerExact(args[0]);
            if (sender == null) { p.sendMessage(plugin.message("player-not-found")); return true; }
            request = plugin.requests().getFrom(p, sender);
        } else {
            request = plugin.requests().get(p);
            sender = request == null ? null : Bukkit.getPlayer(request.sender());
        }
        if (request == null || sender == null || !sender.isOnline()) {
            p.sendMessage(plugin.message("request-expired"));
            return true;
        }
        if (!plugin.playerSettings().duelRequests(p) || !plugin.playerSettings().duelRequests(sender)) {
            plugin.requests().remove(p);
            cancelSpecial(request);
            p.sendMessage(plugin.message("duel-unavailable"));
            return true;
        }
        if (!acceptRequest(p, sender, request)) {
            p.sendMessage(plugin.message("duel-start-failed"));
            return true;
        }
        p.sendMessage(plugin.message("request-accepted"));
        return true;
    }

    private boolean acceptRequest(Player target, Player sender, DuelRequestManager.Request request) {
        if (!plugin.matchManager().startDirect(target, sender, request.kit())) return false;
        Match match = plugin.matchManager().get(target.getUniqueId());
        if (match == null) return false;
        switch (request.type()) {
            case DIRECT_CHALLENGE -> match.markDirectChallenge();
            case TIER_DEFENSE -> match.markTierDefense(request.specialPlayer());
            case NORMAL -> { }
        }
        plugin.requests().remove(target);
        return true;
    }

    private boolean deny(Player p, String[] args) {
        DuelRequestManager.Request request;
        Player sender;
        if (args.length >= 1) {
            sender = Bukkit.getPlayerExact(args[0]);
            if (sender == null) { p.sendMessage(plugin.message("player-not-found")); return true; }
            request = plugin.requests().getFrom(p, sender);
        } else {
            request = plugin.requests().get(p);
            sender = request == null ? null : Bukkit.getPlayer(request.sender());
        }
        if (request == null || sender == null || !sender.isOnline()) {
            p.sendMessage(plugin.message("request-expired"));
            return true;
        }
        plugin.requests().remove(p);
        cancelSpecial(request);
        p.sendMessage(ChatColor.GRAY + "Duel request denied.");
        sender.sendMessage(ChatColor.RED + p.getName() + " denied your duel request.");
        return true;
    }

    private void cancelSpecial(DuelRequestManager.Request request) {
        if (plugin.tierIntegration() != null) plugin.tierIntegration().cancelRequest(request);
    }

    private boolean leave(Player p) {
        if (plugin.queueManager().leave(p)) {
            p.sendMessage(plugin.message("left-queue"));
            return true;
        }
        Match active = plugin.matchManager().get(p.getUniqueId());
        if (active != null) {
            active.finish(active.opponent(p.getUniqueId()));
            p.sendMessage(plugin.message("left-match"));
            return true;
        }
        p.sendMessage(ChatColor.GRAY + "You are not in a queue or match.");
        return true;
    }

    private boolean rematch(Player p, String[] args) {
        if (args.length >= 2 && args[0].equalsIgnoreCase("accept")) {
            Player target = Bukkit.getPlayerExact(args[1]);
            if (target == null) { p.sendMessage(plugin.message("player-not-found")); return true; }
            p.sendMessage(plugin.rematches().accept(p, target) ? plugin.message("request-accepted") : plugin.message("request-expired"));
            return true;
        }
        p.sendMessage(plugin.rematches().send(p) ? plugin.message("rematch-sent") : plugin.message("request-expired"));
        return true;
    }

    private boolean rejoin(Player p) {
        p.sendMessage(plugin.matchManager().rejoin(p) ? plugin.message("rejoined") : plugin.message("no-rejoin"));
        return true;
    }

    private boolean spectate(Player p, String[] args) {
        if (args.length < 1) { p.sendMessage(ChatColor.YELLOW + "/spectate <player>"); return true; }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) { p.sendMessage(plugin.message("player-not-found")); return true; }
        if (!plugin.spectatorManager().spectate(p, target)) p.sendMessage(plugin.message("spectate-failed"));
        return true;
    }

    private boolean kitEditor(Player p, String[] args) {
        if (args.length < 1) {
            p.sendMessage(ChatColor.YELLOW + "/kiteditor <kit>");
            return true;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("dialog")) {
            if (args.length < 3) { p.sendMessage(ChatColor.YELLOW + "Usage: /kiteditor <kit> dialog <slot|save|reset|cancel> [slot]"); return true; }
            String rawSlot = args.length >= 4 ? args[3] : "";
            plugin.kitEditorManager().dialogAction(p, args[2], rawSlot);
            return true;
        }
        KitType kit = parseKit(args[0]);
        if (kit == null) {
            p.sendMessage(plugin.message("unknown-kit"));
            return true;
        }
        if (!plugin.kitManager().openEditor(p, kit)) {
            p.sendMessage(plugin.message("kit-editor-failed"));
        }
        return true;
    }

    private KitType parseKit(String input) {
        try { return KitType.fromConfig(input); }
        catch (IllegalArgumentException e) { return null; }
    }

    private String pretty(KitType k) { return k == KitType.SPEAR_MACE ? "Spear & Mace" : k.name().replace('_', ' '); }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        String name = command.getName().toLowerCase(Locale.ROOT);
        if (name.equals("queue") && args.length == 1) {
            out.add("ranked");
            out.add("unranked");
            for (KitType k : KitType.values()) out.add(pretty(k).toLowerCase(Locale.ROOT));
        } else if ((name.equals("queue") || name.equals("duel") || name.equals("kiteditor")) && args.length == 1) {
            if (name.equals("duel")) out.add("accept");
            for (KitType k : KitType.values()) out.add(pretty(k).toLowerCase(Locale.ROOT));
            if (name.equals("duel")) Bukkit.getOnlinePlayers().stream().map(Player::getName)
                    .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(args[0].toLowerCase(Locale.ROOT))).forEach(out::add);
        } else if ((name.equals("duel") || name.equals("rematch")) && args.length == 2 && args[0].equalsIgnoreCase("accept")) {
            Bukkit.getOnlinePlayers().stream().map(Player::getName).filter(n -> n.toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))).forEach(out::add);
        } else if (name.equals("spectate") && args.length == 1) {
            Bukkit.getOnlinePlayers().stream().filter(x -> plugin.matchManager().isInMatch(x.getUniqueId())).map(Player::getName)
                    .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(args[0].toLowerCase(Locale.ROOT))).forEach(out::add);
        }
        return out.stream().distinct().limit(50).toList();
    }
}
