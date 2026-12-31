package net.voidflame.duels;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;

public final class MatchManager implements Listener {
    private final VoidFlameDuelsPlugin plugin;
    private final QueueManager queues;
    private final ArenaManager arenas;
    private final KitManager kits;
    private final Map<UUID, Match> matches = new ConcurrentHashMap<>();
    private final Map<UUID, PartyMatch> partyMatches = new ConcurrentHashMap<>();
    private final Map<UUID, Match> disconnected = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerSnapshot> pendingRestores = new ConcurrentHashMap<>();
    private final Map<UUID, Long> disconnectTokens = new ConcurrentHashMap<>();
    private final java.util.Set<UUID> pendingResults = ConcurrentHashMap.newKeySet();
    private final java.util.Set<UUID> randomChallengePlayers = ConcurrentHashMap.newKeySet();

    public MatchManager(VoidFlameDuelsPlugin plugin, QueueManager queues, ArenaManager arenas, KitManager kits) {
        this.plugin = plugin;
        this.queues = queues;
        this.arenas = arenas;
        this.kits = kits;
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::matchmake, 20L, 20L);
        plugin.getServer().getScheduler().runTaskTimer(plugin, queues::expireStale, 20L, 100L);
    }

    private void matchmake() {
        for (KitType kit : KitType.values()) {
            if (!plugin.getConfig().getBoolean("settings.individual-matchmaking-enabled", true)) continue;

            while (true) {
                boolean rankedStarted = false;
                if (plugin.getConfig().getBoolean("queue.ranked.enabled", true)) {
                    UUID[] pair = queues.pollRankedPair(kit);
                    if (pair != null) {
                        Player a = Bukkit.getPlayer(pair[0]);
                        Player b = Bukkit.getPlayer(pair[1]);
                        if (a != null && b != null && a.isOnline() && b.isOnline() && startDirect(a, b, kit)) {
                            rankedStarted = true;
                        } else {
                            if (a != null && a.isOnline()) queues.requeue(pair[0], kit, true);
                            if (b != null && b.isOnline()) queues.requeue(pair[1], kit, true);
                        }
                    }
                }

                UUID[] pair = queues.pollUnrankedPair(kit);
                if (pair == null) {
                    if (!rankedStarted) break;
                    continue;
                }
                Player a = Bukkit.getPlayer(pair[0]);
                Player b = Bukkit.getPlayer(pair[1]);
                if (a == null || !a.isOnline()) {
                    if (b != null && b.isOnline()) queues.requeue(pair[1], kit, false);
                    continue;
                }
                if (b == null || !b.isOnline()) {
                    queues.requeue(pair[0], kit, false);
                    continue;
                }
                boolean firstRandom = randomChallengePlayers.remove(pair[0]);
                boolean secondRandom = randomChallengePlayers.remove(pair[1]);
                if (!startDirect(a, b, kit)) {
                    queues.requeue(pair[0], kit, false);
                    queues.requeue(pair[1], kit, false);
                    if (firstRandom) randomChallengePlayers.add(pair[0]);
                    if (secondRandom) randomChallengePlayers.add(pair[1]);
                    break;
                }
                if (firstRandom || secondRandom) {
                    Match started = matches.get(pair[0]);
                    if (started != null) started.markRandomChallenge();
                }
            }
        }
    }

    public boolean startDirect(Player a, Player b, KitType kit) {
        return startDirect(a, b, kit, Match.SpecialType.NONE, null);
    }

    public boolean startRequested(Player sender, Player target, DuelRequestManager.Request request) {
        if (request == null) return false;
        Match.SpecialType special = switch (request.type()) {
            case NORMAL -> Match.SpecialType.NONE;
            case DIRECT_CHALLENGE -> Match.SpecialType.DIRECT_CHALLENGE;
            case TIER_DEFENSE -> Match.SpecialType.TIER_DEFENSE;
        };
        return startDirect(sender, target, request.kit(), special, request.specialPlayer());
    }

    private boolean startDirect(Player a, Player b, KitType kit,
                                Match.SpecialType specialType, UUID specialPlayer) {
        if (a == null || b == null || kit == null || !queues.isKitEnabled(kit)) return false;
        if (a.equals(b) || !a.isOnline() || !b.isOnline()
                || isInMatch(a.getUniqueId()) || isInMatch(b.getUniqueId())
                || isDisconnected(a.getUniqueId()) || isDisconnected(b.getUniqueId())
                || queues.isQueued(a.getUniqueId()) || queues.isQueued(b.getUniqueId())
                || plugin.kitEditorManager().isEditing(a.getUniqueId())
                || plugin.kitEditorManager().isEditing(b.getUniqueId())
                || plugin.spectatorManager().isSpectating(a.getUniqueId())
                || plugin.spectatorManager().isSpectating(b.getUniqueId())
                || plugin.ffaManager().isInFfa(a.getUniqueId())
                || plugin.ffaManager().isInFfa(b.getUniqueId())) return false;

        Arena arena = arenas.acquire(kit);
        if (arena == null) {
            a.sendMessage(plugin.message("no-arena"));
            b.sendMessage(plugin.message("no-arena"));
            return false;
        }

        Match match = new Match(plugin, this, a.getUniqueId(), b.getUniqueId(), kit, arena,
                PlayerSnapshot.capture(a), PlayerSnapshot.capture(b));
        switch (specialType) {
            case DIRECT_CHALLENGE -> match.markDirectChallenge();
            case TIER_DEFENSE -> match.markTierDefense(specialPlayer);
            case NONE -> { }
            case RANDOM_CHALLENGE, TIER_TEST -> throw new IllegalArgumentException(
                    "This match type must use its dedicated matchmaking entry point.");
        }
        matches.put(a.getUniqueId(), match);
        matches.put(b.getUniqueId(), match);
        audit("DUEL_START", match.matchId().toString(), "players=" + a.getUniqueId() + "," + b.getUniqueId() + "|kit=" + kit + "|arena=" + arena.name());
        match.start();

        return true;
    }

    public boolean startDirectChallenge(Player challenger, Player target, KitType kit) {
        if (!startDirect(challenger, target, kit)) return false;
        Match match = matches.get(challenger.getUniqueId());
        if (match == null) return false;
        match.markDirectChallenge();
        return true;
    }

    public boolean joinRandomChallenge(Player player, KitType kit) {
        if (!queues.join(player, kit, false)) return false;
        randomChallengePlayers.add(player.getUniqueId());
        return true;
    }

    public void clearRandomChallenge(UUID playerId) {
        randomChallengePlayers.remove(playerId);
    }

    public boolean startTierTest(Player applicant, Player tester, KitType kit) {
        if (!startDirect(applicant, tester, kit)) return false;
        Match match = matches.get(applicant.getUniqueId());
        if (match == null) return false;
        match.markTierTest(applicant.getUniqueId());
        return true;
    }

    public boolean startTierDefense(Player challenger, Player defender, KitType kit) {
        if (!startDirect(challenger, defender, kit)) return false;
        Match match = matches.get(challenger.getUniqueId());
        if (match == null) return false;
        match.markTierDefense(defender.getUniqueId());
        return true;
    }

    public boolean isInMatch(UUID id) {
        return matches.containsKey(id) || partyMatches.containsKey(id) || pendingResults.contains(id);
    }

    public boolean startParty(UUID leader) {
        PartyManager.Party party = plugin.partyManager().partyOf(leader);
        if (party == null || !party.leader().equals(leader)) return false;
        LobbyItemsManager.PartyMode mode = plugin.partyManager().modeOf(leader);
        if (mode == null) return false;
        if (!plugin.getConfig().getBoolean("settings.party-matchmaking-enabled", true)) return false;
        List<Player> participants = plugin.partyManager().onlineMembers(leader).stream().toList();
        boolean busyMember = participants.stream().anyMatch(player -> {
            UUID id = player.getUniqueId();
            return isInMatch(id) || isDisconnected(id) || queues.isQueued(id)
                    || plugin.kitEditorManager().isEditing(id)
                    || plugin.spectatorManager().isSpectating(id)
                    || plugin.ffaManager().isInFfa(id);
        });
        if (busyMember) {
            Player onlineLeader = Bukkit.getPlayer(leader);
            if (onlineLeader != null) onlineLeader.sendMessage(plugin.message("party-busy"));
            return false;
        }
        int required = switch (mode) {
            case ONE_V_ONE -> 2;
            case TWO_V_TWO -> 4;
            case FFA -> Math.max(2, plugin.getConfig().getInt("settings.party-min-ffa-size", 2));
        };
        if (mode == LobbyItemsManager.PartyMode.FFA && participants.size() < required) return false;
        if (mode != LobbyItemsManager.PartyMode.FFA && participants.size() != required) return false;
        if (participants.size() < 2) return false;
        if (participants.size() > plugin.getConfig().getInt("settings.party-max-size", 8)) return false;
        KitType partyKit;
        try { partyKit = KitType.fromConfig(plugin.getConfig().getString("settings.party-default-kit", "sword")); }
        catch (RuntimeException ex) { partyKit = KitType.SWORD; }
        Arena arena = arenas.acquire(partyKit);
        if (arena == null) return false;
        PartyMatch match = new PartyMatch(plugin, this, arena, mode, partyKit, participants);
        for (Player player : participants) partyMatches.put(player.getUniqueId(), match);
        match.start();
        
        return true;
    }

    void finishParty(PartyMatch match) {
        for (UUID id : match.players()) {
            partyMatches.remove(id, match);
            plugin.combatTagManager().clear(id);
        }
        
        plugin.partyManager().clearMode(match.players());
        try {
            arenas.reset(match.arena()).whenComplete((success, error) ->
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        if (error != null || !Boolean.TRUE.equals(success)) {
                            plugin.getLogger().severe("Party arena '" + match.arena().name()
                                    + "' failed to reset and will remain unavailable."
                                    + (error == null ? "" : " Cause: " + error.getMessage()));
                        }
                    }));
        } catch (RuntimeException error) {
            plugin.getLogger().severe("Could not start reset for party arena '" + match.arena().name()
                    + "'; it must remain unavailable. Cause: " + error.getMessage());
        }
    }

    public boolean isDisconnected(UUID id) {
        return disconnected.containsKey(id);
    }

    public Match get(UUID id) {
        return matches.get(id);
    }

    public KitType lastKit(UUID id) {
        Match match = disconnected.get(id);
        return match == null ? KitType.SWORD : match.kit();
    }

    public int playersInMatches(KitType kit) {
        return (int) matches.values().stream().distinct()
                .filter(m -> m.kit() == kit)
                .count() * 2;
    }

    public int activeMatches() {
        return (int) matches.values().stream().distinct().count();
    }

    void finish(Match match, UUID winner) {
        // Keep both players out of queues until Core has committed the final
        // result so matchmaking cannot reuse stale ELO immediately after a duel.
        if (winner != null) {
            pendingResults.add(match.first());
            pendingResults.add(match.second());
        }
        PlayerSnapshot firstSnapshot = match.snapshot(match.first());
        PlayerSnapshot secondSnapshot = match.snapshot(match.second());

        matches.remove(match.first(), match);
        matches.remove(match.second(), match);
        disconnected.remove(match.first(), match);
        disconnected.remove(match.second(), match);
        disconnectTokens.remove(match.first());
        disconnectTokens.remove(match.second());
        plugin.combatTagManager().clear(match.first());
        plugin.combatTagManager().clear(match.second());

        restoreOrDefer(match.first(), firstSnapshot);
        restoreOrDefer(match.second(), secondSnapshot);

        Player a = Bukkit.getPlayer(match.first());
        Player b = Bukkit.getPlayer(match.second());
        plugin.spectatorManager().stopWatching(match);
        match.transition(MatchState.RESULT);
        if (winner != null) {
            try {
                plugin.advancedFeatures().rewardMatch(winner, "win", false);
            } catch (RuntimeException error) {
                plugin.getLogger().severe("Could not apply duel win reward for " + winner + ": " + error.getMessage());
            }
            try {
                plugin.advancedFeatures().rewardMatch(match.opponent(winner), "loss", false);
            } catch (RuntimeException error) {
                plugin.getLogger().severe("Could not apply duel loss reward for " + match.opponent(winner) + ": " + error.getMessage());
            }
        }

        match.transition(MatchState.REWARDS);
        // Stats/ELO persistence is owned by the Core service.
        match.transition(MatchState.STATS);
        if (winner != null) {
            try {
                recordExternalMatchResult(match, winner).whenComplete((ignored, error) -> {
                    if (error != null) {
                        plugin.getLogger().severe("Could not finish persistence/cache refresh for duel "
                                + match.matchId() + ": " + error.getMessage());
                    }
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (plugin.tierIntegration() != null) {
                            plugin.tierIntegration().recordCompletedMatch(match, winner);
                        }
                        pendingResults.remove(match.first());
                        pendingResults.remove(match.second());
                    });
                });
            } catch (RuntimeException error) {
                plugin.getLogger().severe("Could not record duel result for " + match.matchId() + ": " + error.getMessage());
                pendingResults.remove(match.first());
                pendingResults.remove(match.second());
            }
            try {
                plugin.advancedFeatures().saveReplay(
                        match.matchId(), match.first(), match.second(), match.arena().name(),
                        match.kit().name(), match.durationSeconds() * 1000L);
            } catch (RuntimeException error) {
                plugin.getLogger().warning("Could not save duel replay metadata for " + match.matchId() + ": " + error.getMessage());
            }
            try {
                plugin.advancedFeatures().saveReplay(match);
            } catch (RuntimeException error) {
                plugin.getLogger().warning("Could not save duel replay for " + match.matchId() + ": " + error.getMessage());
            }
        } else {
            if (plugin.tierIntegration() != null) {
                plugin.tierIntegration().cancelUnfinishedSpecialMatch(match);
            }
            audit("DUEL_CANCEL", match.matchId().toString(),
                    "reason=no-winner|kit=" + match.kit() + "|arena=" + match.arena().name());
        }
        match.transition(MatchState.REPLAY);
        match.transition(MatchState.LOG);
        // Completed results are recorded only when there is a real winner.
        match.transition(MatchState.RESET);

        // The arena remains RESETTING until its template has been restored successfully.
        // Never make a modified arena available for another match.
        try {
            arenas.reset(match.arena()).whenComplete((success, error) ->
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        if (error != null || !Boolean.TRUE.equals(success)) {
                            plugin.getLogger().severe("Arena '" + match.arena().name()
                                    + "' remains unavailable because its reset failed."
                                    + (error == null ? "" : " Cause: " + error.getMessage()));
                        }
                        // Complete the match lifecycle even when reset fails. ArenaManager
                        // keeps the failed arena reserved so it cannot be reused unsafely.
                        match.transition(MatchState.FINISHED);
                    }));
        } catch (RuntimeException error) {
            plugin.getLogger().severe("Could not start reset for arena '" + match.arena().name()
                    + "'; the arena must remain unavailable. Cause: " + error.getMessage());
            match.transition(MatchState.FINISHED);
        }

        if (winner == null) {
            String cancelled = "Match cancelled. No win or loss was recorded.";
            if (a != null) a.sendMessage(org.bukkit.ChatColor.RED + cancelled);
            if (b != null) b.sendMessage(org.bukkit.ChatColor.RED + cancelled);
        } else {
            Player w = Bukkit.getPlayer(winner);
            String winnerName = w == null
                    ? String.valueOf(Bukkit.getOfflinePlayer(winner).getName())
                    : w.getName();
            if (winnerName == null) winnerName = "Unknown";
            String message = plugin.message("match-ended")
                    .replace("<winner>", winnerName)
                    .replace("<kit>", pretty(match.kit()));
            if (a != null) a.sendMessage(message);
            if (b != null) b.sendMessage(message);
            plugin.rematches().remember(match.first(), match.second(), match.kit());
            plugin.rematches().remember(match.second(), match.first(), match.kit());

            // Only completed wins/losses show a result screen. A cancellation is not a result.
            String firstName = name(match.first());
            String secondName = name(match.second());
            long durationSeconds = match.durationSeconds();
            if (a != null && a.isOnline()) {
                String result = winner.equals(match.first()) ? "VICTORY" : "DEFEAT";
                plugin.nativeMenus().openMatchResult(a, result, secondName, pretty(match.kit()),
                        match.arena().name(), durationSeconds);
            }
            if (b != null && b.isOnline()) {
                String result = winner.equals(match.second()) ? "VICTORY" : "DEFEAT";
                plugin.nativeMenus().openMatchResult(b, result, firstName, pretty(match.kit()),
                        match.arena().name(), durationSeconds);
            }
        }

        // Restore the canonical spawn items after the match inventory is restored.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (a != null && a.isOnline() && !pendingRestores.containsKey(match.first())) {
                plugin.lobbyItemsManager().giveLobbyItems(a);
            }
            if (b != null && b.isOnline() && !pendingRestores.containsKey(match.second())) {
                plugin.lobbyItemsManager().giveLobbyItems(b);
            }
        });
    }


    private void audit(String action, String target, String metadata) {
        var logs = Bukkit.getServicesManager().getRegistration(net.voidflame.core.api.AuditLogService.class);
        if (logs != null && logs.getProvider() != null) logs.getProvider().log("SYSTEM", action, target, metadata);
    }

    private CompletableFuture<Void> recordExternalMatchResult(Match match, UUID winner) {
        var registration = Bukkit.getServicesManager().getRegistration(net.voidflame.core.api.MatchResultService.class);
        if (registration == null || registration.getProvider() == null) {
            plugin.getLogger().severe("MatchResultService is unavailable; duel result " + match.matchId() + " was not persisted.");
            return CompletableFuture.failedFuture(new IllegalStateException("Core MatchResultService is unavailable."));
        }

        UUID loser = match.opponent(winner);
        String firstName = name(match.first());
        String secondName = name(match.second());
        var auditRegistration = Bukkit.getServicesManager()
                .getRegistration(net.voidflame.core.api.AuditLogService.class);
        var auditLogs = auditRegistration == null ? null : auditRegistration.getProvider();
        var profileRegistration = Bukkit.getServicesManager()
                .getRegistration(net.voidflame.core.storage.PlayerProfileService.class);
        var profiles = profileRegistration == null ? null : profileRegistration.getProvider();

        String matchType = switch (match.specialType()) {
            case TIER_TEST -> "TIER_TEST";
            case DIRECT_CHALLENGE -> "DIRECT_CHALLENGE";
            case RANDOM_CHALLENGE -> "RANDOM_CHALLENGE";
            case TIER_DEFENSE -> "TIER_DEFENSE";
            case NONE -> "DUEL";
        };
        CompletableFuture<Void> persisted = registration.getProvider().recordAsync(
                new net.voidflame.core.api.MatchResultService.MatchResult(
                        match.matchId(),
                        match.first(),
                        match.second(),
                        winner,
                        loser,
                        match.kit().name(),
                        "DUEL",
                        match.arena().name(),
                        match.durationSeconds() * 1000L
                ));

        persisted.thenRun(() -> {
            if (auditLogs != null) {
                auditLogs.log(
                        winner.toString(),
                        "DUEL_FINISH",
                        loser.toString(),
                        "kit=" + match.kit() + "|arena=" + match.arena().name()
                                + "|duration_ms=" + (match.durationSeconds() * 1000L)
                );
            }
        });

        return persisted.thenCompose(ignored -> {
            if (profiles == null) {
                plugin.getLogger().warning("PlayerProfileService is unavailable; ranked ELO cache refresh skipped.");
                return CompletableFuture.<Void>completedFuture(null);
            }
            profiles.invalidate(match.first());
            profiles.invalidate(match.second());
            return profiles.load(match.first(), firstName).thenCombine(
                    profiles.load(match.second(), secondName),
                    (firstProfile, secondProfile) -> {
                        queues.refreshElo(match.first(), firstProfile.elo());
                        queues.refreshElo(match.second(), secondProfile.elo());
                        return (Void) null;
                    });
        }).whenComplete((ignored, error) -> {
            if (error != null) {
                plugin.getLogger().severe("Failed to persist duel result or refresh ranked ELO for "
                        + match.matchId() + ": " + error.getMessage());
            }
        });
    }

    private void restoreOrDefer(UUID id, PlayerSnapshot snapshot) {
        Player player = Bukkit.getPlayer(id);
        if (player == null || !player.isOnline()) {
            pendingRestores.put(id, snapshot);
            return;
        }
        try {
            snapshot.restore(player);
            pendingRestores.remove(id, snapshot);
        } catch (RuntimeException error) {
            pendingRestores.put(id, snapshot);
            plugin.getLogger().severe("Could not restore player state for " + id
                    + "; recovery will be retried on join: " + error.getMessage());
        }
    }

    void markDisconnected(Match match, UUID player) {
        if (match.state() == MatchState.FINISHED) return;
        if (!plugin.getConfig().getBoolean("settings.reconnect-enabled", true)) {
            match.finish(match.opponent(player));
            return;
        }

        matches.remove(player, match);
        disconnected.put(player, match);

        UUID opponentId = match.opponent(player);
        if (disconnected.containsKey(opponentId)) {
            plugin.getLogger().info("Cancelling duel " + match.matchId()
                    + " without a result because both players disconnected.");
            match.finish(null);
            return;
        }

        long token = System.nanoTime();
        disconnectTokens.put(player, token);

        Player opponent = Bukkit.getPlayer(match.opponent(player));
        if (opponent != null) {
            opponent.sendMessage(plugin.message("rejoin-available")
                    .replace("<seconds>", String.valueOf(graceSeconds()))
                    .replace("<opponent>", name(player)));
        }

        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!Long.valueOf(token).equals(disconnectTokens.get(player))) return;
            if (disconnected.remove(player, match)) {
                disconnectTokens.remove(player, token);
                match.finish(match.opponent(player));
            }
        }, graceSeconds() * 20L);

        
    }

    public boolean rejoin(Player player) {
        if (!plugin.getConfig().getBoolean("settings.reconnect-enabled", true)) return false;
        UUID id = player.getUniqueId();
        Match match = disconnected.get(id);
        if (match == null || match.state() == MatchState.FINISHED) return false;

        try {
            Location spawn = match.spawnFor(id);
            player.closeInventory();
            if (spawn == null || !player.teleport(spawn)) {
                plugin.getLogger().warning("Cancelling duel " + match.matchId() + ": reconnect teleport failed for " + id + ".");
                match.finish(null);
                return false;
            }
            player.setGameMode(GameMode.SURVIVAL);
            player.setInvulnerable(match.state() == MatchState.COUNTDOWN);
            if (!kits.apply(player, match.kit())) {
                plugin.getLogger().warning("Cancelling duel " + match.matchId() + ": reconnect kit setup failed for " + id + ".");
                match.finish(null);
                return false;
            }
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("Cancelling duel " + match.matchId() + " after reconnect setup failed: " + ex.getMessage());
            match.finish(null);
            return false;
        }

        disconnected.remove(id, match);
        disconnectTokens.remove(id);
        matches.put(id, match);
        player.sendMessage(plugin.message("rejoined"));
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        UUID loser = event.getEntity().getUniqueId();
        PartyMatch partyMatch = partyMatches.get(loser);
        if (partyMatch != null && !partyMatch.finished()) {
            partyMatch.handleDeath(event);
            return;
        }
        Match match = matches.get(loser);
        if (match == null || match.state() != MatchState.ACTIVE) return;

        event.setKeepInventory(true);
        event.getDrops().clear();
        event.setDeathMessage(null);

        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (match.state() != MatchState.FINISHED) match.finish(match.opponent(loser));
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        Match match = matches.get(player.getUniqueId());
        if (match == null || match.state() != MatchState.COUNTDOWN) return;

        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;
        if (from.getX() == to.getX() && from.getY() == to.getY() && from.getZ() == to.getZ()) return;

        event.setTo(new Location(from.getWorld(), from.getX(), from.getY(), from.getZ(), to.getYaw(), to.getPitch()));
    }

    @EventHandler
    public void onCombatCommand(PlayerCommandPreprocessEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Match match = matches.get(id);
        if (match == null || match.state() != MatchState.ACTIVE) return;
        if (!plugin.getConfig().getBoolean("combat.command-blocking-enabled", true)) return;
        String raw = event.getMessage();
        String command = raw.startsWith("/") ? raw.substring(1).split("\\s+")[0].toLowerCase(java.util.Locale.ROOT) : "";
        boolean allowed = plugin.getConfig().getStringList("combat.allowed-commands").stream()
                .map(value -> value.toLowerCase(java.util.Locale.ROOT).replace("/", ""))
                .anyMatch(command::equals);
        if (!allowed) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(plugin.getConfig().getString("combat.blocked-message", "&cCommands are disabled while fighting.")
                    .replace("&", "§"));
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        queues.leave(id);

        if (plugin.ffaManager().isInFfa(id)) {
            plugin.ffaManager().leave(event.getPlayer());
        }

        PartyMatch partyMatch = partyMatches.get(id);
        if (partyMatch != null && !partyMatch.finished()) {
            partyMatch.handleQuit(id);
        } else {
            plugin.partyManager().leave(id);
        }

        Match match = matches.get(id);
        if (match != null && match.state() != MatchState.FINISHED) {
            markDisconnected(match, id);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        PlayerSnapshot snapshot = pendingRestores.get(id);
        if (snapshot != null) {
            Player joiningPlayer = event.getPlayer();
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                if (!joiningPlayer.isOnline()) return;
                try {
                    snapshot.restore(joiningPlayer);
                    pendingRestores.remove(id, snapshot);
                    if (plugin.lobbyItemsManager() != null) {
                        plugin.lobbyItemsManager().giveLobbyItems(joiningPlayer);
                    }
                } catch (RuntimeException error) {
                    // Keep the snapshot until restoration succeeds; never discard the only
                    // recovery copy because one join-time restore attempt failed.
                    pendingRestores.put(id, snapshot);
                    plugin.getLogger().severe("Could not restore pending player state for " + id
                            + "; snapshot retained for retry: " + error.getMessage());
                }
            });
        }
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            PartyMatch partyMatch = partyMatches.get(id);
            if (partyMatch != null && partyMatch.rejoin(event.getPlayer())) {
                
                return;
            }
            
        });
    }

    private String name(UUID id) {
        String name = Bukkit.getOfflinePlayer(id).getName();
        return name == null ? "Unknown" : name;
    }

    private long graceSeconds() {
        return Math.max(1, plugin.getConfig().getLong("settings.disconnect-grace-seconds", 30));
    }

    public boolean hasPendingRestore(UUID playerId) {
        return playerId != null && pendingRestores.containsKey(playerId);
    }

    public void shutdown() {
        Map<Match, Boolean> all = new IdentityHashMap<>();
        matches.values().forEach(m -> all.put(m, Boolean.TRUE));
        disconnected.values().forEach(m -> all.put(m, Boolean.TRUE));
        all.keySet().forEach(m -> m.finish(null));
        partyMatches.values().stream().distinct().toList().forEach(m -> m.finish(null));
        matches.clear();
        disconnected.clear();
        disconnectTokens.clear();

        for (Map.Entry<UUID, PlayerSnapshot> entry : pendingRestores.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) continue;
            try {
                entry.getValue().restore(player);
                pendingRestores.remove(entry.getKey(), entry.getValue());
            } catch (RuntimeException error) {
                plugin.getLogger().severe("Could not restore pending player state during shutdown for "
                        + entry.getKey() + ": " + error.getMessage());
            }
        }
    }

    void restorePartySnapshot(UUID id, PlayerSnapshot snapshot) {
        if (id == null || snapshot == null) return;
        restoreOrDefer(id, snapshot);
    }

    void clearPartyModes(Collection<UUID> ids) { plugin.partyManager().clearMode(ids); }

    private String pretty(KitType k) {
        return k == KitType.SPEAR_MACE ? "Spear & Mace" : k.name().replace('_', ' ');
    }
}
