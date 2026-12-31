package net.voidflame.duels;

import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class DuelRequestManager {
    public enum RequestType { NORMAL, DIRECT_CHALLENGE, TIER_DEFENSE }

    public record Request(UUID sender, UUID target, KitType kit, long expiresAt,
                          RequestType type, UUID specialPlayer) {
        public Request(UUID sender, UUID target, KitType kit, long expiresAt) {
            this(sender, target, kit, expiresAt, RequestType.NORMAL, null);
        }
    }

    private final VoidFlameDuelsPlugin plugin;
    private final Map<UUID, Request> incoming = new ConcurrentHashMap<>();

    public DuelRequestManager(VoidFlameDuelsPlugin plugin) { this.plugin = plugin; }

    public boolean send(Player sender, Player target, KitType kit) {
        return send(sender, target, kit, RequestType.NORMAL, null);
    }

    public boolean send(Player sender, Player target, KitType kit, RequestType type, UUID specialPlayer) {
        if (sender == null || target == null || kit == null || type == null || sender.equals(target)
                || !sender.isOnline() || !target.isOnline()) return false;
        if (!plugin.queueManager().isKitEnabled(kit)
                || !plugin.playerSettings().duelRequests(sender)
                || !plugin.playerSettings().duelRequests(target)) return false;
        if (type == RequestType.TIER_DEFENSE && specialPlayer == null) return false;
        UUID senderId = sender.getUniqueId();
        UUID targetId = target.getUniqueId();
        if (unavailable(senderId) || unavailable(targetId)) return false;
        if (plugin.partyManager().partyOf(senderId) != null || plugin.partyManager().partyOf(targetId) != null) return false;
        long ttl = Math.max(1L, Math.min(3600L,
                plugin.getConfig().getLong("settings.request-expiry-seconds", 60L)));
        long now = System.currentTimeMillis();
        Request request = new Request(senderId, targetId, kit, now + ttl * 1000L, type, specialPlayer);
        incoming.compute(targetId, (id, existing) ->
                existing == null || existing.expiresAt() <= now ? request : existing);
        return incoming.get(targetId) == request;
    }

    private boolean unavailable(UUID id) {
        return plugin.matchManager().isInMatch(id)
                || plugin.matchManager().isDisconnected(id)
                || plugin.queueManager().isQueued(id)
                || plugin.kitEditorManager().isEditing(id)
                || plugin.spectatorManager().isSpectating(id)
                || plugin.ffaManager().isInFfa(id);
    }

    public Request get(Player target) {
        Request request = incoming.get(target.getUniqueId());
        if (request == null) return null;
        if (request.expiresAt() <= System.currentTimeMillis()) {
            if (incoming.remove(target.getUniqueId(), request)) cancelSpecial(request);
            return null;
        }
        Player sender = plugin.getServer().getPlayer(request.sender());
        if (sender == null || !sender.isOnline()) {
            if (incoming.remove(target.getUniqueId(), request)) cancelSpecial(request);
            return null;
        }
        return request;
    }

    public Request getFrom(Player target, Player sender) {
        Request request = get(target);
        return request != null && request.sender().equals(sender.getUniqueId()) ? request : null;
    }

    public void remove(Player target) { incoming.remove(target.getUniqueId()); }

    public void removePlayer(UUID playerId) {
        if (playerId == null) return;
        incoming.entrySet().removeIf(entry -> {
            Request request = entry.getValue();
            boolean remove = entry.getKey().equals(playerId) || request.sender().equals(playerId);
            if (remove) cancelSpecial(request);
            return remove;
        });
    }

    public void expireStale() {
        long now = System.currentTimeMillis();
        incoming.entrySet().removeIf(entry -> {
            Request request = entry.getValue();
            boolean expired = request.expiresAt() <= now;
            if (expired) cancelSpecial(request);
            return expired;
        });
    }

    private void cancelSpecial(Request request) {
        if (plugin.tierIntegration() != null) plugin.tierIntegration().cancelRequest(request);
    }

    public void clear() {
        incoming.values().forEach(this::cancelSpecial);
        incoming.clear();
    }
}
