package com.example.chestlock;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class ChestLockPlugin extends JavaPlugin implements Listener, CommandExecutor {

    private static final String BYPASS_PERMISSION = "chestlock.bypass";

    /** Maps "world:x:y:z" to the lock on that block. Both halves of a double chest share one Lock. */
    private final Map<String, Lock> locks = new HashMap<>();
    private File dataFile;

    static final class Lock {
        final UUID owner;
        final Set<UUID> trusted = new HashSet<>();

        Lock(UUID owner) {
            this.owner = owner;
        }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onEnable() {
        dataFile = new File(getDataFolder(), "locks.yml");
        loadLocks();
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("lock").setExecutor(this);
        getCommand("unlock").setExecutor(this);
        getLogger().info("ChestLock enabled with " + locks.size() + " locked blocks.");
    }

    @Override
    public void onDisable() {
        saveLocks();
    }

    // ---------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            msg(sender, "Only players can use this command.", NamedTextColor.RED);
            return true;
        }

        Block target = player.getTargetBlockExact(5);
        if (target == null || !isLockable(target.getType())) {
            msg(player, "Look at a chest, trapped chest or barrel first.", NamedTextColor.RED);
            return true;
        }

        Lock lock = locks.get(key(target));

        if (command.getName().equalsIgnoreCase("unlock")) {
            handleUnlock(player, lock);
        } else {
            handleLock(player, target, lock, args);
        }
        return true;
    }

    private void handleLock(Player player, Block target, Lock existing, String[] args) {
        // /lock: lock the container
        if (args.length == 0) {
            if (existing != null) {
                msg(player, "This container is already locked.", NamedTextColor.RED);
                return;
            }
            Lock lock = new Lock(player.getUniqueId());
            for (Block block : lockBlocks(target)) {
                if (!locks.containsKey(key(block))) {
                    locks.put(key(block), lock);
                }
            }
            saveLocks();
            msg(player, "Locked. Only you and trusted players can open it.", NamedTextColor.GREEN);
            return;
        }

        // /lock trust|untrust <player>
        if (existing == null) {
            msg(player, "This container isn't locked.", NamedTextColor.RED);
            return;
        }
        if (!canManage(player, existing)) {
            msg(player, "You don't own this lock.", NamedTextColor.RED);
            return;
        }
        if (args.length != 2 || !(args[0].equalsIgnoreCase("trust") || args[0].equalsIgnoreCase("untrust"))) {
            msg(player, "Usage: /lock  |  /lock trust <player>  |  /lock untrust <player>", NamedTextColor.YELLOW);
            return;
        }

        Player other = Bukkit.getPlayerExact(args[1]);
        if (other == null) {
            msg(player, "That player must be online.", NamedTextColor.RED);
            return;
        }

        if (args[0].equalsIgnoreCase("trust")) {
            existing.trusted.add(other.getUniqueId());
            msg(player, other.getName() + " can now open this container.", NamedTextColor.GREEN);
        } else {
            existing.trusted.remove(other.getUniqueId());
            msg(player, other.getName() + " can no longer open this container.", NamedTextColor.GREEN);
        }
        saveLocks();
    }

    private void handleUnlock(Player player, Lock lock) {
        if (lock == null) {
            msg(player, "This container isn't locked.", NamedTextColor.RED);
            return;
        }
        if (!canManage(player, lock)) {
            msg(player, "You don't own this lock.", NamedTextColor.RED);
            return;
        }
        removeLock(lock);
        saveLocks();
        msg(player, "Unlocked.", NamedTextColor.GREEN);
    }

    // ---------------------------------------------------------------- protection

    /** Right-clicking a locked container (opening it, or using it as a placement surface) */
    @EventHandler
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Block block = event.getClickedBlock();
        if (block == null) {
            return;
        }
        Lock lock = locks.get(key(block));
        if (lock == null) {
            return;
        }
        Player player = event.getPlayer();
        if (!canAccess(player, lock)) {
            event.setCancelled(true);
            msg(player, "This container is locked.", NamedTextColor.RED);
        }
    }

    /** Breaking a locked container: only the owner (or a bypass holder) may do it. */
    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        Lock lock = locks.get(key(block));
        if (lock == null) {
            return;
        }
        Player player = event.getPlayer();
        if (!canManage(player, lock)) {
            event.setCancelled(true);
            msg(player, "You can't break someone else's locked container.", NamedTextColor.RED);
            return;
        }
        removeLock(lock);
        saveLocks();
    }

    /** Explosions don't destroy locked containers. */
    @EventHandler
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(block -> locks.containsKey(key(block)));
    }

    @EventHandler
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(block -> locks.containsKey(key(block)));
    }

    /**
     * Hoppers and droppers can take items out of a locked chest or barrel only when the
     * destination is locked by the same owner. Inserting into locked containers, and
     * transfers between unlocked containers, are unaffected.
     */
    @EventHandler
    public void onItemMove(InventoryMoveItemEvent event) {
        if (!isStorage(event.getSource())) {
            return;
        }
        Lock sourceLock = lockAt(event.getSource());
        if (sourceLock == null) {
            return;
        }
        Lock destLock = lockAt(event.getDestination());
        if (destLock == null || !destLock.owner.equals(sourceLock.owner)) {
            event.setCancelled(true);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static boolean isLockable(Material material) {
        return material == Material.CHEST
                || material == Material.TRAPPED_CHEST
                || material == Material.BARREL
                || material == Material.HOPPER
                || material == Material.DROPPER;
    }

    private Lock lockAt(Inventory inventory) {
        Location loc = inventory.getLocation();
        return loc == null ? null : locks.get(key(loc.getBlock()));
    }

    /** True if the inventory belongs to a chest, trapped chest, or barrel (not a hopper or dropper). */
    private static boolean isStorage(Inventory inventory) {
        Location loc = inventory.getLocation();
        if (loc == null) {
            return false;
        }
        Material type = loc.getBlock().getType();
        return type == Material.CHEST || type == Material.TRAPPED_CHEST || type == Material.BARREL;
    }

    /** Returns the block plus its adjacent chest half, if it's a double chest. */
    private static List<Block> lockBlocks(Block block) {
        List<Block> result = new ArrayList<>();
        result.add(block);
        if (block.getType() == Material.CHEST || block.getType() == Material.TRAPPED_CHEST) {
            for (BlockFace face : new BlockFace[]{BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST}) {
                Block neighbor = block.getRelative(face);
                if (neighbor.getType() == block.getType()) {
                    result.add(neighbor);
                    break;
                }
            }
        }
        return result;
    }

    private static String key(Block block) {
        return block.getWorld().getName() + ":" + block.getX() + ":" + block.getY() + ":" + block.getZ();
    }

    private static boolean canManage(Player player, Lock lock) {
        return lock.owner.equals(player.getUniqueId()) || player.hasPermission(BYPASS_PERMISSION);
    }

    private static boolean canAccess(Player player, Lock lock) {
        return canManage(player, lock) || lock.trusted.contains(player.getUniqueId());
    }

    private void removeLock(Lock lock) {
        locks.values().removeIf(value -> value == lock);
    }

    private static void msg(CommandSender sender, String text, NamedTextColor color) {
        sender.sendMessage(Component.text(text, color));
    }

    // ---------------------------------------------------------------- persistence

    private void saveLocks() {
        // Group block keys by Lock so each lock is written once.
        Map<Lock, List<String>> grouped = new IdentityHashMap<>();
        for (Map.Entry<String, Lock> entry : locks.entrySet()) {
            grouped.computeIfAbsent(entry.getValue(), k -> new ArrayList<>()).add(entry.getKey());
        }

        YamlConfiguration cfg = new YamlConfiguration();
        int id = 0;
        for (Map.Entry<Lock, List<String>> entry : grouped.entrySet()) {
            String path = "locks." + id++;
            Lock lock = entry.getKey();
            cfg.set(path + ".owner", lock.owner.toString());
            cfg.set(path + ".trusted", lock.trusted.stream().map(UUID::toString).toList());
            cfg.set(path + ".blocks", entry.getValue());
        }

        try {
            getDataFolder().mkdirs();
            cfg.save(dataFile);
        } catch (IOException ex) {
            getLogger().severe("Could not save locks.yml: " + ex.getMessage());
        }
    }

    private void loadLocks() {
        if (!dataFile.exists()) {
            return;
        }
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection section = cfg.getConfigurationSection("locks");
        if (section == null) {
            return;
        }
        for (String id : section.getKeys(false)) {
            String path = "locks." + id;
            Lock lock = new Lock(UUID.fromString(cfg.getString(path + ".owner")));
            for (String trusted : cfg.getStringList(path + ".trusted")) {
                lock.trusted.add(UUID.fromString(trusted));
            }
            for (String blockKey : cfg.getStringList(path + ".blocks")) {
                locks.put(blockKey, lock);
            }
        }
    }
}
