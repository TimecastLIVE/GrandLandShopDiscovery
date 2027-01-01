package com.grandland.shopdiscovery;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.FurnaceExtractEvent;
import org.bukkit.event.inventory.SmithItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class GrandLandShopDiscoveryPlugin extends JavaPlugin implements Listener, TabCompleter {

    private File dataFile;
    private NamespacedKey placedBlocksKey;
    private boolean announceUnlocks;
    private final Set<Material> gatedMaterials = EnumSet.noneOf(Material.class);
    private final Map<UUID, Set<Material>> discoveredByPlayer = new HashMap<>();
    // Players whose existing pre-plugin Minecraft stats have already been migrated once
    private final Set<UUID> migratedPlayers = new HashSet<>();

    // EconomyShopGUI PreTransactionEvent reflection handles
    private Method preTxGetPlayer;
    private Method preTxGetShopItem;
    private Method preTxGetType;
    private Method shopItemGetItem;
    private boolean esguiHooked;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.dataFile = new File(getDataFolder(), "discovered.yml");
        this.placedBlocksKey = new NamespacedKey(this, "placed_gated_blocks");
        loadSettings();
        loadData();

        getServer().getPluginManager().registerEvents(this, this);
        hookEconomyShopGUI();

        if (getCommand("discovery") != null) {
            getCommand("discovery").setExecutor(this);
            getCommand("discovery").setTabCompleter(this);
        }

        // One-time retroactive migration for any players already online
        for (Player p : Bukkit.getOnlinePlayers()) {
            migrateExistingPlayerOnce(p);
        }

        getLogger().info("GrandLandShopDiscovery v" + getDescription().getVersion()
            + " enabled (Earned-Only mode, " + gatedMaterials.size() + " gated endgame items, ESGUI hook=" + esguiHooked + ").");
    }

    @Override
    public void onDisable() {
        saveData();
    }

    private void loadSettings() {
        reloadConfig();
        this.announceUnlocks = getConfig().getBoolean("announce-unlocks", true);
        gatedMaterials.clear();
        for (String name : getConfig().getStringList("gated-materials")) {
            if (name == null || name.trim().isEmpty()) continue;
            Material mat = Material.matchMaterial(name.trim().toUpperCase(Locale.ROOT));
            if (mat != null && mat != Material.AIR) {
                gatedMaterials.add(mat);
            } else {
                getLogger().warning("Unknown material in gated-materials: " + name);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void hookEconomyShopGUI() {
        try {
            Class<? extends Event> preTxClass = (Class<? extends Event>) Class.forName(
                "me.gypopo.economyshopgui.api.events.PreTransactionEvent");
            Class<?> shopItemClass = Class.forName("me.gypopo.economyshopgui.objects.ShopItem");

            this.preTxGetPlayer = preTxClass.getMethod("getPlayer");
            this.preTxGetShopItem = preTxClass.getMethod("getShopItem");
            this.preTxGetType = preTxClass.getMethod("getTransactionType");

            Method itemGetter = null;
            for (String candidate : Arrays.asList("getItemToGive", "getShopItem", "getItemStack")) {
                try {
                    Method m = shopItemClass.getMethod(candidate);
                    if (ItemStack.class.isAssignableFrom(m.getReturnType())) {
                        itemGetter = m;
                        break;
                    }
                } catch (NoSuchMethodException ignored) {
                }
            }
            this.shopItemGetItem = itemGetter;

            getServer().getPluginManager().registerEvent(
                preTxClass,
                this,
                EventPriority.HIGH,
                (listener, rawEvent) -> handlePreTransaction(rawEvent),
                this,
                true
            );
            this.esguiHooked = true;
        } catch (Throwable t) {
            this.esguiHooked = false;
            getLogger().warning("Could not hook EconomyShopGUI PreTransactionEvent: " + t.getMessage());
        }
    }

    private void handlePreTransaction(Event rawEvent) {
        if (!(rawEvent instanceof Cancellable cancellable)) return;
        try {
            Object typeObj = preTxGetType.invoke(rawEvent);
            if (typeObj == null) return;
            String typeName = typeObj.toString().toUpperCase(Locale.ROOT);
            // Only gate BUY transactions — never block SELL / SELLGUI / SELLALL!
            if (!typeName.contains("BUY")) return;

            Object playerObj = preTxGetPlayer.invoke(rawEvent);
            if (!(playerObj instanceof Player p)) return;
            if (p.hasPermission("grandlandshopdiscovery.bypass")) return;

            Object shopItemObj = preTxGetShopItem.invoke(rawEvent);
            if (shopItemObj == null || shopItemGetItem == null) return;

            Object stackObj = shopItemGetItem.invoke(shopItemObj);
            if (!(stackObj instanceof ItemStack stack)) return;

            Material mat = stack.getType();
            if (!gatedMaterials.contains(mat)) return;

            if (hasDiscovered(p, mat)) return;

            cancellable.setCancelled(true);
            p.playSound(p.getLocation(), Sound.BLOCK_CHEST_LOCKED, 0.9f, 0.8f);
            p.sendMessage(color("&8[&6Shop Discovery&8] &cYou haven't earned &e" + friendlyName(mat) + " &cin survival yet!"));
            p.sendMessage(color("&7Mine, craft, smelt, loot naturally, or defeat the mob yourself to unlock it in &e/shop &7(or buy from players on &e/flea&7)!"));
        } catch (Throwable t) {
            getLogger().warning("Error checking Shop Discovery transaction: " + t.getMessage());
        }
    }

    // -------------------- Earned-Only Discovery Tracking --------------------

    private boolean hasDiscovered(Player p, Material mat) {
        if (!gatedMaterials.contains(mat)) return true;
        migrateExistingPlayerOnce(p);
        Set<Material> set = discoveredByPlayer.get(p.getUniqueId());
        return set != null && set.contains(mat);
    }

    /**
     * Runs ONCE per player (the first time they join after ShopDiscovery is installed)
     * so existing veterans keep 100% of what they already earned before today!
     * After migration, friend drops / player chests / /flea purchases NEVER trigger unlocks.
     */
    private void migrateExistingPlayerOnce(Player p) {
        UUID id = p.getUniqueId();
        if (migratedPlayers.contains(id)) return;
        migratedPlayers.add(id);

        Set<Material> set = discoveredByPlayer.computeIfAbsent(id, k -> EnumSet.noneOf(Material.class));
        for (Material mat : gatedMaterials) {
            if (hasLegacyMinecraftStat(p, mat) || p.getInventory().contains(mat)) {
                set.add(mat);
            }
        }
        saveData();
    }

    private static boolean hasLegacyMinecraftStat(Player p, Material mat) {
        try {
            if (p.getStatistic(Statistic.PICKUP, mat) > 0) return true;
        } catch (IllegalArgumentException ignored) {
        }
        try {
            if (p.getStatistic(Statistic.CRAFT_ITEM, mat) > 0) return true;
        } catch (IllegalArgumentException ignored) {
        }
        if (mat.isBlock()) {
            try {
                if (p.getStatistic(Statistic.MINE_BLOCK, mat) > 0) return true;
            } catch (IllegalArgumentException ignored) {
            }
        }
        return false;
    }

    private void recordDiscovery(Player p, Material mat, boolean announce) {
        if (p == null || mat == null || !gatedMaterials.contains(mat)) return;
        migrateExistingPlayerOnce(p);
        Set<Material> set = discoveredByPlayer.computeIfAbsent(p.getUniqueId(), k -> EnumSet.noneOf(Material.class));
        if (set.add(mat)) {
            saveData();
            if (announce && announceUnlocks && p.isOnline()) {
                p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.6f, 1.4f);
                p.sendMessage(color("&8[&6Shop Discovery&8] &aEarned &e" + friendlyName(mat)
                    + "&a! &7Now unlocked to buy in &e/shop &8(" + countDiscovered(p) + "/" + gatedMaterials.size() + ")"));
            }
        }
    }

    private int countDiscovered(Player p) {
        Set<Material> set = discoveredByPlayer.getOrDefault(p.getUniqueId(), Collections.emptySet());
        int c = 0;
        for (Material m : gatedMaterials) {
            if (set.contains(m)) c++;
        }
        return c;
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline()) migrateExistingPlayerOnce(p);
        }, 20L);
    }

    private static int packChunkLocalPos(Block b) {
        return ((b.getY() + 2048) << 8) | ((b.getX() & 15) << 4) | (b.getZ() & 15);
    }

    private boolean isTrackablePlacedBlock(Block b) {
        if (gatedMaterials.contains(b.getType())) return true;
        for (ItemStack drop : b.getDrops()) {
            if (drop != null && gatedMaterials.contains(drop.getType())) return true;
        }
        return false;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Block b = event.getBlockPlaced();
        if (!isTrackablePlacedBlock(b)) return;
        Chunk chunk = b.getChunk();
        PersistentDataContainer pdc = chunk.getPersistentDataContainer();
        int packed = packChunkLocalPos(b);
        int[] existing = pdc.get(placedBlocksKey, PersistentDataType.INTEGER_ARRAY);
        if (existing == null || existing.length == 0) {
            pdc.set(placedBlocksKey, PersistentDataType.INTEGER_ARRAY, new int[]{ packed });
            return;
        }
        for (int v : existing) {
            if (v == packed) return;
        }
        if (existing.length >= 4096) {
            int[] trimmed = new int[4096];
            System.arraycopy(existing, existing.length - 4095, trimmed, 0, 4095);
            trimmed[4095] = packed;
            pdc.set(placedBlocksKey, PersistentDataType.INTEGER_ARRAY, trimmed);
        } else {
            int[] next = Arrays.copyOf(existing, existing.length + 1);
            next[existing.length] = packed;
            pdc.set(placedBlocksKey, PersistentDataType.INTEGER_ARRAY, next);
        }
    }

    private boolean consumePlacedBlockFlag(Block b) {
        Chunk chunk = b.getChunk();
        PersistentDataContainer pdc = chunk.getPersistentDataContainer();
        int[] existing = pdc.get(placedBlocksKey, PersistentDataType.INTEGER_ARRAY);
        if (existing == null || existing.length == 0) return false;
        int packed = packChunkLocalPos(b);
        int idx = -1;
        for (int i = 0; i < existing.length; i++) {
            if (existing[i] == packed) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return false;
        if (existing.length == 1) {
            pdc.remove(placedBlocksKey);
        } else {
            int[] next = new int[existing.length - 1];
            if (idx > 0) System.arraycopy(existing, 0, next, 0, idx);
            if (idx < existing.length - 1) System.arraycopy(existing, idx + 1, next, idx, existing.length - idx - 1);
            pdc.set(placedBlocksKey, PersistentDataType.INTEGER_ARRAY, next);
        }
        return true;
    }

    // 1. Mining / Breaking natural blocks (Ancient Debris, End Stone, Sculk, Sponge, Nether Wart, etc.)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Block b = event.getBlock();
        if (consumePlacedBlockFlag(b)) {
            return; // Player-placed block — never count toward earned discovery!
        }
        Player p = event.getPlayer();
        recordDiscovery(p, b.getType(), true);
        for (ItemStack drop : b.getDrops(p.getInventory().getItemInMainHand(), p)) {
            if (drop != null) recordDiscovery(p, drop.getType(), true);
        }
    }

    // 2. Crafting (Beacon, Netherite Ingot, Ender Eye, Conduit, Mace, Recovery Compass, Shulker Box, etc.)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCraft(CraftItemEvent event) {
        if (event.getWhoClicked() instanceof Player p && event.getCurrentItem() != null) {
            recordDiscovery(p, event.getCurrentItem().getType(), true);
        }
    }

    // 3. Smithing (Netherite gear upgrades)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSmith(SmithItemEvent event) {
        if (event.getWhoClicked() instanceof Player p && event.getCurrentItem() != null) {
            recordDiscovery(p, event.getCurrentItem().getType(), true);
        }
    }

    // 4. Smelting (Netherite Scrap, Popped Chorus Fruit, Dry Sponge, etc.)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFurnaceExtract(FurnaceExtractEvent event) {
        recordDiscovery(event.getPlayer(), event.getItemType(), true);
    }

    // 5. Mob & Boss Kills (Wither -> Nether Star, Blaze -> Blaze Rod, Shulker -> Shulker Shell, Breeze -> Breeze Rod, etc.)
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDeath(EntityDeathEvent event) {
        LivingEntity entity = event.getEntity();
        Player killer = entity.getKiller();
        if (killer == null) return;
        for (ItemStack drop : event.getDrops()) {
            if (drop != null) recordDiscovery(killer, drop.getType(), true);
        }
    }

    // 6. Natural Dungeon / Bastion / End City / Ancient City / Trial Chamber / Buried Treasure Loot Chests (NOT player chests!)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLootGenerate(LootGenerateEvent event) {
        if (!(event.getEntity() instanceof Player p)) return;
        for (ItemStack item : event.getLoot()) {
            if (item != null) recordDiscovery(p, item.getType(), true);
        }
    }

    // 7. End Ship Elytra Item Frame (Elytra spawns in an Item Frame, not a loot chest!)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onElytraFramePop(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player p)) return;
        if (!(event.getEntity() instanceof ItemFrame frame)) return;
        ItemStack inside = frame.getItem();
        if (inside != null && inside.getType() == Material.ELYTRA
            && frame.getWorld().getEnvironment() == World.Environment.THE_END) {
            recordDiscovery(p, Material.ELYTRA, true);
        }
    }

    // 8. Scooping Dragon's Breath with a Glass Bottle in The End
    @EventHandler(priority = EventPriority.MONITOR)
    public void onDragonBreathScoop(PlayerInteractEvent event) {
        Player p = event.getPlayer();
        if (p.getWorld().getEnvironment() != World.Environment.THE_END) return;
        ItemStack item = event.getItem();
        if (item == null || item.getType() != Material.GLASS_BOTTLE) return;
        boolean nearCloud = false;
        for (Entity nearby : p.getNearbyEntities(6.0, 6.0, 6.0)) {
            if (nearby instanceof AreaEffectCloud) {
                nearCloud = true;
                break;
            }
        }
        if (!nearCloud) return;
        Bukkit.getScheduler().runTask(this, () -> {
            if (p.isOnline() && p.getInventory().contains(Material.DRAGON_BREATH)) {
                recordDiscovery(p, Material.DRAGON_BREATH, true);
            }
        });
    }

    // -------------------- Commands --------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("grandlandshopdiscovery.admin")) {
                sender.sendMessage(color("&cNo permission."));
                return true;
            }
            loadSettings();
            sender.sendMessage(color("&8[&6Shop Discovery&8] &aReloaded config.yml (" + gatedMaterials.size() + " gated items)."));
            return true;
        }

        if (args.length >= 3 && args[0].equalsIgnoreCase("unlock")) {
            if (!sender.hasPermission("grandlandshopdiscovery.admin")) {
                sender.sendMessage(color("&cNo permission."));
                return true;
            }
            Player target = Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                sender.sendMessage(color("&cPlayer '" + args[1] + "' must be online."));
                return true;
            }
            if (args[2].equalsIgnoreCase("all")) {
                migrateExistingPlayerOnce(target);
                Set<Material> set = discoveredByPlayer.computeIfAbsent(target.getUniqueId(), k -> EnumSet.noneOf(Material.class));
                set.addAll(gatedMaterials);
                saveData();
                sender.sendMessage(color("&8[&6Shop Discovery&8] &aUnlocked all " + gatedMaterials.size() + " gated items for &e" + target.getName() + "&a."));
                return true;
            }
            Material mat = Material.matchMaterial(args[2].toUpperCase(Locale.ROOT));
            if (mat == null || !gatedMaterials.contains(mat)) {
                sender.sendMessage(color("&c'" + args[2] + "' is not in the gated-materials list."));
                return true;
            }
            recordDiscovery(target, mat, true);
            sender.sendMessage(color("&8[&6Shop Discovery&8] &aUnlocked &e" + friendlyName(mat) + " &afor &e" + target.getName() + "&a."));
            return true;
        }

        if (!(sender instanceof Player p)) {
            sender.sendMessage("Gated items: " + gatedMaterials.size());
            return true;
        }

        migrateExistingPlayerOnce(p);
        Set<Material> unlocked = discoveredByPlayer.getOrDefault(p.getUniqueId(), Collections.emptySet());
        List<String> unlockedNames = new ArrayList<>();
        List<String> lockedNames = new ArrayList<>();
        for (Material m : gatedMaterials) {
            if (unlocked.contains(m)) {
                unlockedNames.add(friendlyName(m));
            } else {
                lockedNames.add(friendlyName(m));
            }
        }
        Collections.sort(unlockedNames);
        Collections.sort(lockedNames);

        p.sendMessage(color("&8&m-----------------------------------------------------"));
        p.sendMessage(color("&6&lShop Discovery Codex &8— &a" + unlockedNames.size() + " / " + gatedMaterials.size() + " Earned"));
        p.sendMessage(color("&7Earn endgame items yourself (mine, craft, smelt, boss kill, or natural loot) to unlock buying them in &e/shop&7!"));
        p.sendMessage(color("&8(Friend drops, player chests & /flea purchases do not unlock /shop.)"));
        if (!unlockedNames.isEmpty()) {
            p.sendMessage(color("&aUnlocked: &f" + String.join("&7, &f", unlockedNames)));
        }
        if (!lockedNames.isEmpty()) {
            p.sendMessage(color("&cLocked: &7" + String.join(", ", lockedNames)));
        }
        p.sendMessage(color("&8&m-----------------------------------------------------"));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> opts = new ArrayList<>(Collections.singletonList("list"));
            if (sender.hasPermission("grandlandshopdiscovery.admin")) {
                opts.add("reload");
                opts.add("unlock");
            }
            String pre = args[0].toLowerCase(Locale.ROOT);
            opts.removeIf(s -> !s.startsWith(pre));
            return opts;
        }
        return Collections.emptyList();
    }

    // -------------------- Persistence & Utilities --------------------

    private void loadData() {
        discoveredByPlayer.clear();
        migratedPlayers.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(dataFile);
        for (String u : yml.getStringList("migrated-players")) {
            try {
                migratedPlayers.add(UUID.fromString(u));
            } catch (Exception ignored) {
            }
        }
        ConfigurationSection sec = yml.getConfigurationSection("players");
        if (sec == null) return;
        for (String u : sec.getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(u);
                Set<Material> set = EnumSet.noneOf(Material.class);
                for (String mName : sec.getStringList(u)) {
                    Material m = Material.matchMaterial(mName);
                    if (m != null) set.add(m);
                }
                discoveredByPlayer.put(uuid, set);
            } catch (Exception ignored) {
            }
        }
    }

    private void saveData() {
        try {
            if (!getDataFolder().exists()) getDataFolder().mkdirs();
            YamlConfiguration yml = new YamlConfiguration();
            List<String> mig = new ArrayList<>();
            for (UUID u : migratedPlayers) mig.add(u.toString());
            yml.set("migrated-players", mig);
            for (Map.Entry<UUID, Set<Material>> e : discoveredByPlayer.entrySet()) {
                List<String> names = new ArrayList<>();
                for (Material m : e.getValue()) names.add(m.name());
                Collections.sort(names);
                yml.set("players." + e.getKey(), names);
            }
            yml.save(dataFile);
        } catch (IOException e) {
            getLogger().severe("Failed to save discovered.yml: " + e.getMessage());
        }
    }

    private static String friendlyName(Material mat) {
        String[] parts = mat.name().toLowerCase(Locale.ROOT).split("_");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append(' ');
            if (!parts[i].isEmpty()) {
                sb.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
            }
        }
        return sb.toString();
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }
}
