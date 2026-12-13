package dev.zm.pvprooms.listeners;

import dev.zm.pvprooms.ZMPvPRooms;
import dev.zm.pvprooms.models.Room;
import dev.zm.pvprooms.models.enums.RoomState;
import dev.zm.pvprooms.models.enums.RoomType;
import dev.zm.pvprooms.utils.CC;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;

import java.util.HashSet;
import java.util.Optional;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public class RoomListener implements Listener {

    private final ZMPvPRooms plugin;
    /**
     * Players that are being teleported by this plugin. Their teleport must not
     * be treated as a new arena entry (avoids recursion / false positives).
     */
    private final Set<UUID> internalTeleports = new HashSet<>();

    public RoomListener(ZMPvPRooms plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        Optional<Room> optionalRoom = plugin.getRoomManager().getRoomByPlayer(player);

        if (!optionalRoom.isPresent()) {
            return;
        }

        Room room = optionalRoom.get();
        if (room.getState() != RoomState.PLAYING) {
            return;
        }

        if (room.isKeepInventory()) {
            event.setKeepInventory(true);
            event.getDrops().clear();
            event.setKeepLevel(true);
            event.setDroppedExp(0);
        } else if (room.isKeepExp()) {
            event.setKeepLevel(true);
            event.setDroppedExp(0);
        }

        plugin.getMatchManager().handleDeath(player, player.getKiller(), room);
    }

    @EventHandler
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            return;
        }

        Player victim = (Player) event.getEntity();
        Player attacker = null;

        if (event.getDamager() instanceof Player) {
            attacker = (Player) event.getDamager();
        } else if (event.getDamager() instanceof Projectile) {
            Projectile projectile = (Projectile) event.getDamager();
            if (projectile.getShooter() instanceof Player) {
                attacker = (Player) projectile.getShooter();
            }
        }

        if (attacker == null || attacker.getUniqueId().equals(victim.getUniqueId())) {
            return;
        }

        Optional<Room> attackerRoom = plugin.getRoomManager().getRoomByPlayer(attacker);
        Optional<Room> victimRoom = plugin.getRoomManager().getRoomByPlayer(victim);
        if (!attackerRoom.isPresent() || !victimRoom.isPresent() || attackerRoom.get() != victimRoom.get()) {
            return;
        }

        Room room = attackerRoom.get();

        // Block ALL damage while the countdown is running or match is not yet active.
        // This covers WAITING, STARTING, and ENDING states.
        if (room.getState() != RoomState.PLAYING) {
            event.setCancelled(true);
            return;
        }

        // During PLAYING: block friendly fire (same team in NORMAL, same clan in CLAN).
        if (plugin.getMatchManager().areSameTeam(room, attacker.getUniqueId(), victim.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        plugin.getRoomManager().getRoomByPlayer(player).ifPresent(room -> {
            if (room.getSpectators().contains(player.getUniqueId())) {
                room.getSpectators().remove(player.getUniqueId());
                plugin.getMatchManager().queueReturnSpawnOnJoin(player.getUniqueId());
                return;
            }
            plugin.getMatchManager().handleQuit(player, room);
        });
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        plugin.getMatchManager().handleJoinReturnSpawn(player);
        // A player who logs in already standing inside an arena (crash, relog,
        // region change...) is not a room member. Eject them on the next tick so
        // they can never occupy the arena without going through the join flow.
        Bukkit.getScheduler().runTask(plugin, () -> ejectUnregisteredOccupant(player));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        plugin.getMatchManager().handleRespawnTeleport(event);
    }

    @EventHandler
    public void onPlayerKick(PlayerKickEvent event) {
        Player player = event.getPlayer();
        plugin.getRoomManager().getRoomByPlayer(player).ifPresent(room -> {
            if (room.getSpectators().contains(player.getUniqueId())) {
                room.getSpectators().remove(player.getUniqueId());
                plugin.getMatchManager().queueReturnSpawnOnJoin(player.getUniqueId());
                return;
            }
            plugin.getMatchManager().handleQuit(player, room);
        });
    }

    @EventHandler
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        Optional<Room> optionalRoom = plugin.getRoomManager().getRoomByPlayer(player);

        if (optionalRoom.isPresent() && optionalRoom.get().isPreventBlocks() && !player.hasPermission("zmrooms.admin")) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onBlockPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        Optional<Room> optionalRoom = plugin.getRoomManager().getRoomByPlayer(player);

        if (optionalRoom.isPresent() && optionalRoom.get().isPreventBlocks() && !player.hasPermission("zmrooms.admin")) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlayerMove(PlayerMoveEvent event) {
        Location to = event.getTo();
        if (to == null) {
            return;
        }
        Location from = event.getFrom();
        if (from.getBlockX() == to.getBlockX()
                && from.getBlockY() == to.getBlockY()
                && from.getBlockZ() == to.getBlockZ()) {
            return;
        }

        if (handleRoomTransition(event.getPlayer(), from, to)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        Location to = event.getTo();
        if (to == null) {
            return;
        }
        if (handleRoomTransition(event.getPlayer(), event.getFrom(), to)) {
            event.setCancelled(true);
        }
    }

    /**
     * Single entry point for every way a player can cross an arena border:
     * walking, knockback, teleports, ender pearls, third-party plugins...
     * Routing all of them through the same validation is what prevents players
     * from physically entering an arena without being registered as room
     * members (the "colarse" exploit).
     *
     * @return {@code true} when the transition must be cancelled
     */
    private boolean handleRoomTransition(Player player, Location from, Location to) {
        if (internalTeleports.contains(player.getUniqueId())) {
            return false;
        }

        Optional<Room> playerRoom = plugin.getRoomManager().getRoomByPlayer(player);
        if (playerRoom.isPresent()) {
            return handleRegisteredTransition(player, playerRoom.get(), to);
        }
        return handleOutsiderTransition(player, from, to);
    }

    /**
     * Movement rules for a player that already belongs to a room.
     */
    private boolean handleRegisteredTransition(Player player, Room room, Location to) {
        if (room.getSpectators().contains(player.getUniqueId())) {
            if (!isInsideArena(room, to)) {
                player.sendMessage(plugin.getConfigManager().getMessage("spectate_cannot_leave"));
                return true;
            }
            return false;
        }

        if (room.getType() == RoomType.NORMAL
                && (room.getState() == RoomState.WAITING || room.getState() == RoomState.STARTING)
                && !isInsideArena(room, to)) {
            plugin.getMatchManager().handleQuit(player, room);
            return false;
        }

        if (room.getState() == RoomState.PLAYING && !isInsideArena(room, to)) {
            player.sendMessage(plugin.getConfigManager().getMessage("cannot_leave_arena"));
            return true;
        }
        return false;
    }

    /**
     * Entry rules for a player that is not registered in any room.
     */
    private boolean handleOutsiderTransition(Player player, Location from, Location to) {
        for (Room room : plugin.getRoomManager().getRooms().values()) {
            if (!isInsideArena(room, to)) {
                continue;
            }

            boolean alreadyInside = isInsideArena(room, from);

            // Clan rooms are invite-only: walking in must never register a player.
            if (room.getType() != RoomType.NORMAL) {
                rejectRoomEntry(player, room, from, inUseMessage(), alreadyInside);
                return true;
            }

            if (!room.isEnabled() && !player.hasPermission("zmpvprooms.bypass.disabled")) {
                rejectRoomEntry(player, room, from,
                        plugin.getConfigManager().getMessage("room_disabled"), alreadyInside);
                return true;
            }

            if (room.getState() != RoomState.WAITING) {
                rejectRoomEntry(player, room, from, inUseMessage(), alreadyInside);
                return true;
            }

            if (room.isFull()) {
                rejectRoomEntry(player, room, from,
                        plugin.getConfigManager().getMessage("room_full"), alreadyInside);
                return true;
            }

            if (!player.hasPermission("zmrooms.use")) {
                rejectRoomEntry(player, room, from,
                        plugin.getConfigManager().getMessage("no_permission"), alreadyInside);
                return true;
            }

            // Unregistered ghost players are not room members. Only staff may
            // move around inside an arena in spectator mode.
            if (player.getGameMode() == GameMode.SPECTATOR
                    && !player.hasPermission("zmrooms.admin")) {
                rejectRoomEntry(player, room, from, inUseMessage(), alreadyInside);
                return true;
            }

            if (plugin.getMatchManager().joinRoom(player, room)) {
                return false;
            }

            // joinRoom validates capacity/state again atomically. If it still
            // failed, make sure a player standing inside is moved out.
            if (alreadyInside) {
                teleportOutsideArena(player, room, from);
            }
            return true;
        }
        return false;
    }

    private String inUseMessage() {
        return CC.translate(plugin.getConfigManager().getRawMessage("prefix")
                + plugin.getConfigManager().getRawMessage("arena_in_use"));
    }

    /**
     * Ejects a player who logged in already standing inside an arena while not
     * being a registered member (crash recovery, relog, region edits...).
     */
    private void ejectUnregisteredOccupant(Player player) {
        if (!player.isOnline()) {
            return;
        }
        if (plugin.getRoomManager().getRoomByPlayer(player).isPresent()) {
            return;
        }
        for (Room room : plugin.getRoomManager().getRooms().values()) {
            if (!isInsideArena(room, player.getLocation())) {
                continue;
            }
            Location destination = plugin.getReturnSpawn();
            if (destination == null || destination.getWorld() == null
                    || isInsideArena(room, destination)) {
                destination = player.getWorld().getSpawnLocation();
            }
            player.teleport(destination);
            player.sendMessage(inUseMessage());
            return;
        }
    }

    @EventHandler
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        Optional<Room> playerRoom = plugin.getRoomManager().getRoomByPlayer(player);
        if (!playerRoom.isPresent()) {
            // Portals / cross-world teleports can drop an unregistered player
            // inside an arena without firing PlayerTeleportEvent.
            Bukkit.getScheduler().runTask(plugin, () -> ejectUnregisteredOccupant(player));
            return;
        }

        Room room = playerRoom.get();
        if (room.getSpectators().contains(player.getUniqueId())) {
            room.getSpectators().remove(player.getUniqueId());
            plugin.getMatchManager().queueReturnSpawnOnJoin(player.getUniqueId());
            return;
        }

        if (room.getState() == RoomState.PLAYING) {
            plugin.getMatchManager().handleQuit(player, room);
            player.sendMessage(plugin.getConfigManager().getMessage("match_player_left_lose")
                    .replace("%player%", player.getName()));
            return;
        }

        plugin.getMatchManager().handleQuit(player, room);
    }

    @EventHandler
    public void onCommandPreprocess(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        Optional<Room> room = plugin.getRoomManager().getRoomByPlayer(player);
        if (!room.isPresent()) {
            return;
        }
        String message = event.getMessage();
        if (message == null || message.length() <= 1) {
            return;
        }
        String command = message.substring(1).toLowerCase(Locale.ROOT).trim();
        if (command.isEmpty()) {
            return;
        }

        if (command.startsWith("zmrooms ") || command.equals("zmrooms")
                || command.startsWith("zmr ") || command.equals("zmr")
                || command.startsWith("pvprooms ") || command.equals("pvprooms")) {
            return;
        }

        List<String> blocked = plugin.getConfig().getStringList("room-protection.blacklist-commands");
        for (String raw : blocked) {
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            String token = raw.toLowerCase(Locale.ROOT).trim();
            if (token.startsWith("/")) {
                token = token.substring(1);
            }
            if (command.equals(token) || command.startsWith(token + " ")) {
                event.setCancelled(true);
                player.sendMessage(plugin.getConfigManager().getMessage("room_command_blocked"));
                return;
            }
        }
    }

    @EventHandler
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player)) {
            return;
        }
        Player player = (Player) event.getPlayer();
        Optional<Room> room = plugin.getRoomManager().getRoomByPlayer(player);
        if (!room.isPresent()) {
            return;
        }
        if (plugin.getConfig().getBoolean("room-protection.allow-external-inventories", true)) {
            return;
        }
        InventoryType type = event.getInventory().getType();
        if (type == InventoryType.CRAFTING || type == InventoryType.CREATIVE || type == InventoryType.PLAYER) {
            return;
        }
        event.setCancelled(true);
        player.sendMessage(plugin.getConfigManager().getMessage("room_external_inventory_blocked"));
    }

    private boolean isInsideArena(Room room, Location location) {
        if (room == null || location == null || location.getWorld() == null) {
            return false;
        }

        // Fast path: the bounds were resolved from the WorldGuard region when the
        // room was loaded/saved. This runs on every block step, so avoid querying
        // WorldGuard unless the cache is not available.
        Location min = room.getArenaPos1();
        Location max = room.getArenaPos2();
        if (min != null && max != null && min.getWorld() != null && max.getWorld() != null) {
            return room.isInArena(location);
        }

        Optional<dev.zm.pvprooms.hooks.worldguard.WorldGuardHook.RegionBounds> bounds =
                plugin.getRoomManager().getArenaBounds(room);
        if (bounds.isPresent()) {
            dev.zm.pvprooms.hooks.worldguard.WorldGuardHook.RegionBounds region = bounds.get();
            if (!location.getWorld().getName().equalsIgnoreCase(region.getWorldName())) {
                return false;
            }
            int x = location.getBlockX();
            int y = location.getBlockY();
            int z = location.getBlockZ();

            int minX = Math.min(region.getMinX(), region.getMaxX());
            int maxX = Math.max(region.getMinX(), region.getMaxX());
            int minY = Math.min(region.getMinY(), region.getMaxY());
            int maxY = Math.max(region.getMinY(), region.getMaxY());
            int minZ = Math.min(region.getMinZ(), region.getMaxZ());
            int maxZ = Math.max(region.getMinZ(), region.getMaxZ());
            return x >= minX && x <= maxX
                    && y >= minY && y <= maxY
                    && z >= minZ && z <= maxZ;
        }

        return room.isInArena(location);
    }

    private void rejectRoomEntry(Player player, Room room, Location from, String message, boolean alreadyInside) {
        player.sendMessage(message);
        if (alreadyInside) {
            teleportOutsideArena(player, room, from);
        }
    }

    private void teleportOutsideArena(Player player, Room room, Location preferredLocation) {
        Location destination = preferredLocation;
        if (destination == null || isInsideArena(room, destination)) {
            destination = plugin.getReturnSpawn();
        }
        if (destination == null || isInsideArena(room, destination)) {
            if (preferredLocation == null || preferredLocation.getWorld() == null) {
                return;
            }
            destination = preferredLocation.getWorld().getSpawnLocation();
        }
        if (destination != null && !isInsideArena(room, destination)) {
            UUID playerId = player.getUniqueId();
            internalTeleports.add(playerId);
            try {
                player.teleport(destination);
            } finally {
                internalTeleports.remove(playerId);
            }
        }
    }
}
