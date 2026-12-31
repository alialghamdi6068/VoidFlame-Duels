package net.voidflame.duels;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.EventExecutor;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Optional bridge to Ali-Tiers without a compile-time dependency.
 * Ali-Tiers owns the tier data; VoidFlame-Duels owns the actual match lifecycle.
 */
public final class AliTiersIntegration implements Listener {
    private final VoidFlameDuelsPlugin plugin;
    private Plugin tiersPlugin;
    private Method recordPlacementResult;
    private Method recordTierDefenseResult;
    private Method cancelTierDefense;

    public AliTiersIntegration(VoidFlameDuelsPlugin plugin) {
        this.plugin = plugin;
    }

    public void enable() {
        tiersPlugin = Bukkit.getPluginManager().getPlugin("Ali-Tiers");
        if (tiersPlugin == null || !tiersPlugin.isEnabled()) {
            plugin.getLogger().info("Ali-Tiers not found; tier integration is disabled.");
            return;
        }
        try {
            ClassLoader loader = tiersPlugin.getClass().getClassLoader();
            Class<?> pluginClass = tiersPlugin.getClass();
            recordPlacementResult = pluginClass.getMethod("recordPlacementResult",
                    UUID.class, String.class, boolean.class);
            recordTierDefenseResult = pluginClass.getMethod("recordTierDefenseResult",
                    UUID.class, UUID.class, String.class, boolean.class);
            cancelTierDefense = pluginClass.getMethod("cancelTierDefense",
                    UUID.class, UUID.class, String.class);

            register(loader, "net.ali.tiers.event.TierMatchFoundEvent", this::handleTierTest);
            register(loader, "net.ali.tiers.event.TierProgressionMatchRequestEvent", this::handleMatchRequest);
            plugin.getLogger().info("Ali-Tiers events connected to VoidFlame-Duels.");
        } catch (ReflectiveOperationException | LinkageError ex) {
            plugin.getLogger().severe("Ali-Tiers is installed but its integration API could not be loaded: "
                    + ex.getMessage());
            tiersPlugin = null;
        }
    }

    @SuppressWarnings("unchecked")
    private void register(ClassLoader loader, String className, Consumer<Event> handler)
            throws ClassNotFoundException {
        Class<?> raw = Class.forName(className, true, loader);
        if (!Event.class.isAssignableFrom(raw)) {
            throw new IllegalStateException(className + " is not a Bukkit Event.");
        }
        Class<? extends Event> eventClass = (Class<? extends Event>) raw;
        EventExecutor executor = (listener, event) -> {
            try {
                handler.accept(event);
            } catch (RuntimeException ex) {
                plugin.getLogger().severe("Ali-Tiers event handling failed: " + ex.getMessage());
            }
        };
        Bukkit.getPluginManager().registerEvent(eventClass, this, EventPriority.NORMAL,
                executor, plugin, true);
    }

    private void handleTierTest(Event event) {
        Player applicant = (Player) invoke(event, "firstPlayer");
        Player tester = (Player) invoke(event, "secondPlayer");
        String kitName = (String) invoke(event, "kit");
        if (applicant == null || tester == null || kitName == null) return;
        KitType kit = parseKit(kitName);
        if (kit == null) {
            applicant.sendMessage("§cThis tier-test kit is not supported by VoidFlame-Duels.");
            return;
        }
        if (plugin.matchManager().startTierTest(applicant, tester, kit)) {
            invoke(event, "markHandled");
        }
    }

    private void handleMatchRequest(Event event) {
        UUID firstId = (UUID) invoke(event, "firstPlayer");
        UUID secondId = (UUID) invoke(event, "secondPlayer");
        String kitName = (String) invoke(event, "kit");
        Object rawType = invoke(event, "matchType");
        if (firstId == null || kitName == null || rawType == null) return;
        Player first = Bukkit.getPlayer(firstId);
        Player second = secondId == null ? null : Bukkit.getPlayer(secondId);
        if (first == null || !first.isOnline()) return;
        KitType kit = parseKit(kitName);
        if (kit == null) {
            first.sendMessage("§cThis challenge kit is not supported by VoidFlame-Duels.");
            return;
        }

        boolean accepted = switch (rawType.toString()) {
            case "DIRECT_CHALLENGE" -> second != null && plugin.requests().send(first, second, kit,
                    DuelRequestManager.RequestType.DIRECT_CHALLENGE, null);
            case "RANDOM_CHALLENGE" -> plugin.matchManager().joinRandomChallenge(first, kit);
            case "TIER_DEFENSE" -> second != null && plugin.requests().send(first, second, kit,
                    DuelRequestManager.RequestType.TIER_DEFENSE, second.getUniqueId());
            default -> false;
        };
        if (accepted) {
            invoke(event, "markHandled");
            if (second != null) {
                second.sendMessage("§d" + first.getName() + " challenged you in " + kit.name() + ". Use /accept or /deny.");
                first.sendMessage("§aChallenge request sent to " + second.getName() + ".");
            } else {
                first.sendMessage("§aRandom " + kit.name() + " challenge joined.");
            }
        }
    }

    public void cancelRequest(DuelRequestManager.Request request) {
        if (request == null || tiersPlugin == null || !tiersPlugin.isEnabled()
                || request.type() != DuelRequestManager.RequestType.TIER_DEFENSE) return;
        try {
            cancelTierDefense.invoke(tiersPlugin, request.specialPlayer(), request.sender(), request.kit().name());
        } catch (ReflectiveOperationException ex) {
            plugin.getLogger().warning("Could not cancel a denied or expired tier-defense request: " + ex.getMessage());
        }
    }

    public void recordCompletedMatch(Match match, UUID winner) {
        if (tiersPlugin == null || !tiersPlugin.isEnabled()) return;
        try {
            String kit = match.kit().name();
            if (match.specialType() == Match.SpecialType.TIER_TEST) {
                UUID applicant = match.specialPlayer();
                recordPlacementResult.invoke(tiersPlugin, applicant, kit, winner.equals(applicant));
            } else if (match.specialType() == Match.SpecialType.TIER_DEFENSE) {
                UUID defender = match.specialPlayer();
                UUID challenger = match.opponent(defender);
                recordTierDefenseResult.invoke(tiersPlugin, defender, challenger, kit, winner.equals(defender));
            }
        } catch (ReflectiveOperationException ex) {
            plugin.getLogger().severe("Could not report a completed tier match to Ali-Tiers: " + ex.getMessage());
        }
    }

    public void cancelUnfinishedSpecialMatch(Match match) {
        if (tiersPlugin == null || !tiersPlugin.isEnabled()
                || match.specialType() != Match.SpecialType.TIER_DEFENSE) return;
        try {
            UUID defender = match.specialPlayer();
            cancelTierDefense.invoke(tiersPlugin, defender, match.opponent(defender), match.kit().name());
        } catch (ReflectiveOperationException ex) {
            plugin.getLogger().warning("Could not cancel an unfinished tier defense: " + ex.getMessage());
        }
    }

    private KitType parseKit(String kit) {
        try { return KitType.fromConfig(kit); }
        catch (RuntimeException ex) { return null; }
    }

    private Object invoke(Object target, String methodName) {
        try {
            Method method = target.getClass().getMethod(methodName);
            return method.invoke(target);
        } catch (ReflectiveOperationException ex) {
            plugin.getLogger().warning("Ali-Tiers event is missing method " + methodName + ": " + ex.getMessage());
            return null;
        }
    }
}
