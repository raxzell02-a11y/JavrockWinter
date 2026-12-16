package id.my.javrocksmp.winterhunt;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

public final class JavrockWinterHunt extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private final MiniMessage mm = MiniMessage.miniMessage();
    private NamespacedKey soulboundKey;
    private NamespacedKey ownerUuidKey;
    private NamespacedKey rewardIdKey;
    private NamespacedKey tradeKey;
    private NamespacedKey uniqueSerialKey;

    private final Map<UUID, GiftNode> activeNodes = new ConcurrentHashMap<>();
    private final Map<UUID, Long> playerCooldowns = new ConcurrentHashMap<>();
    private final Map<UUID, Long> warnCooldowns = new ConcurrentHashMap<>();

    private File dataFile;
    private YamlConfiguration dataConfig;
    private String currentDayKey;

    private static class ExchangeHolder implements InventoryHolder {
        @Override
        public Inventory getInventory() {
            return null;
        }
    }

    private static class GiftNode {
        final UUID id;
        final Location baseLocation;
        final UUID itemDisplayId;
        final UUID textDisplayId;
        final long createdAt;
        double tickPhase = 0.0;

        GiftNode(UUID id, Location baseLocation, UUID itemDisplayId, UUID textDisplayId) {
            this.id = id;
            this.baseLocation = baseLocation;
            this.itemDisplayId = itemDisplayId;
            this.textDisplayId = textDisplayId;
            this.createdAt = System.currentTimeMillis();
        }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.soulboundKey = new NamespacedKey(this, "winter_soulbound");
        this.ownerUuidKey = new NamespacedKey(this, "winter_owner");
        this.rewardIdKey = new NamespacedKey(this, "winter_reward_id");
        this.tradeKey = new NamespacedKey(this, "winter_trade_id");
        this.uniqueSerialKey = new NamespacedKey(this, "winter_unique_1of1");

        loadDataFile();
        getServer().getPluginManager().registerEvents(this, this);

        if (getCommand("winterhunt") != null) {
            getCommand("winterhunt").setExecutor(this);
            getCommand("winterhunt").setTabCompleter(this);
        }

        startAnimationAndProximityTask();
        startSpawnerTask();
        getLogger().info("JavrockWinterHunt v1.2.3 enabled with 1-of-1 Global Unique Mythic Drop & /winterhunt give!");
    }

    @Override
    public void onDisable() {
        clearAllNodes();
        saveDataFile();
    }

    private void loadDataFile() {
        this.currentDayKey = LocalDate.now().toString();
        this.dataFile = new File(getDataFolder(), "hunt-data.yml");
        if (!dataFile.exists()) {
            try {
                dataFile.getParentFile().mkdirs();
                dataFile.createNewFile();
            } catch (IOException e) {
                getLogger().warning("Could not create hunt-data.yml: " + e.getMessage());
            }
        }
        this.dataConfig = YamlConfiguration.loadConfiguration(dataFile);
    }

    private synchronized void saveDataFile() {
        if (dataConfig != null && dataFile != null) {
            try {
                dataConfig.save(dataFile);
            } catch (IOException e) {
                getLogger().warning("Could not save hunt-data.yml: " + e.getMessage());
            }
        }
    }

    private void checkDayRollover() {
        String today = LocalDate.now().toString();
        if (!today.equals(currentDayKey)) {
            currentDayKey = today;
        }
    }

    private void startSpawnerTask() {
        long intervalTicks = Math.max(10L, getConfig().getLong("settings.spawn-interval-seconds", 45)) * 20L;
        new BukkitRunnable() {
            @Override
            public void run() {
                List<String> worlds = getConfig().getStringList("settings.enabled-worlds");
                int maxPerWorld = getConfig().getInt("settings.max-active-nodes-per-world", 25);

                for (String worldName : worlds) {
                    World world = Bukkit.getWorld(worldName);
                    if (world == null || world.getPlayers().isEmpty()) continue;

                    long currentCount = activeNodes.values().stream()
                            .filter(n -> n.baseLocation.getWorld() != null && n.baseLocation.getWorld().getName().equals(worldName))
                            .count();

                    if (currentCount < maxPerWorld) {
                        attemptRandomSpawn(world);
                    }
                }
            }
        }.runTaskTimer(this, 100L, intervalTicks);
    }

    private void attemptRandomSpawn(World world) {
        List<Player> players = world.getPlayers();
        if (players.isEmpty()) return;

        Player anchor = players.get(ThreadLocalRandom.current().nextInt(players.size()));
        int minR = getConfig().getInt("settings.spawn-radius-min", 150);
        int maxR = getConfig().getInt("settings.spawn-radius-max", 4500);
        double antiCamp = getConfig().getDouble("settings.anti-camp-radius", 10.0);

        for (int attempt = 0; attempt < 8; attempt++) {
            double angle = ThreadLocalRandom.current().nextDouble(0, Math.PI * 2);
            double dist = ThreadLocalRandom.current().nextDouble(Math.min(minR, 40), Math.min(maxR, 350));
            int x = anchor.getLocation().getBlockX() + (int) (Math.cos(angle) * dist);
            int z = anchor.getLocation().getBlockZ() + (int) (Math.sin(angle) * dist);

            if (!world.getWorldBorder().isInside(new Location(world, x, 64, z))) continue;
            if (!world.isChunkGenerated(x >> 4, z >> 4)) continue;

            int y = world.getHighestBlockYAt(x, z);
            if (y <= world.getMinHeight() + 5) continue;

            Material ground = world.getBlockAt(x, y, z).getType();
            if (!ground.isSolid() || ground == Material.WATER || ground == Material.LAVA) continue;

            double hoverOffset = getConfig().getDouble("settings.hover-height-offset", 2.2);
            Location spawnLoc = new Location(world, x + 0.5, y + hoverOffset, z + 0.5);

            boolean tooCloseToPlayer = world.getPlayers().stream()
                    .anyMatch(p -> p.getLocation().distanceSquared(spawnLoc) < (antiCamp * antiCamp));
            if (tooCloseToPlayer) continue;

            spawnGiftNode(spawnLoc);
            break;
        }
    }

    public void spawnGiftNode(Location loc) {
        World world = loc.getWorld();
        if (world == null) return;

        Material resolvedMat = Material.matchMaterial(getConfig().getString("visuals.display-material", "BLUE_ICE"));
        final Material displayMat = (resolvedMat == null) ? Material.BLUE_ICE : resolvedMat;
        final float scale = (float) getConfig().getDouble("visuals.display-scale", 0.85);

        ItemDisplay itemDisplay = world.spawn(loc, ItemDisplay.class, entity -> {
            entity.setItemStack(new ItemStack(displayMat));
            entity.setBillboard(Display.Billboard.FIXED);
            entity.setGlowing(true);
            entity.setTransformation(new Transformation(
                    new Vector3f(0f, 0f, 0f),
                    new Quaternionf(),
                    new Vector3f(scale, scale, scale),
                    new Quaternionf()
            ));
        });

        String title = getConfig().getString("visuals.hologram-title", "<aqua>❄ Winter Gift Orb ❄");
        String subtitle = getConfig().getString("visuals.hologram-subtitle", "<white>Dekati untuk menjatuhkan hadiah!");
        Component holoText = mm.deserialize(title + "\n" + subtitle);

        TextDisplay textDisplay = world.spawn(loc.clone().add(0, 0.95, 0), TextDisplay.class, td -> {
            td.text(holoText);
            td.setBillboard(Display.Billboard.CENTER);
            td.setSeeThrough(false);
            td.setShadowed(true);
        });

        UUID nodeId = UUID.randomUUID();
        activeNodes.put(nodeId, new GiftNode(nodeId, loc.clone(), itemDisplay.getUniqueId(), textDisplay.getUniqueId()));
    }

    private void startAnimationAndProximityTask() {
        new BukkitRunnable() {
            @Override
            public void run() {
                long maxAgeMillis = getConfig().getLong("settings.node-lifetime-seconds", 600) * 1000L;
                double triggerRadius = getConfig().getDouble("settings.trigger-radius", 3.2);
                double triggerSq = triggerRadius * triggerRadius;
                long now = System.currentTimeMillis();

                Iterator<Map.Entry<UUID, GiftNode>> it = activeNodes.entrySet().iterator();
                while (it.hasNext()) {
                    GiftNode node = it.next().getValue();
                    World world = node.baseLocation.getWorld();
                    if (world == null || (now - node.createdAt) > maxAgeMillis) {
                        removeNodeEntities(node);
                        it.remove();
                        continue;
                    }

                    if (!world.isChunkLoaded(node.baseLocation.getBlockX() >> 4, node.baseLocation.getBlockZ() >> 4)) {
                        continue;
                    }

                    Entity itemEnt = Bukkit.getEntity(node.itemDisplayId);
                    Entity textEnt = Bukkit.getEntity(node.textDisplayId);
                    if (itemEnt == null || !itemEnt.isValid()) {
                        removeNodeEntities(node);
                        it.remove();
                        continue;
                    }

                    node.tickPhase += 0.14;
                    double bobY = Math.sin(node.tickPhase) * 0.25;
                    Location animatedLoc = node.baseLocation.clone().add(0, bobY, 0);
                    animatedLoc.setYaw((float) ((node.tickPhase * 35.0) % 360.0));
                    itemEnt.teleport(animatedLoc);

                    if (textEnt != null && textEnt.isValid()) {
                        textEnt.teleport(animatedLoc.clone().add(0, 0.95, 0));
                    }

                    if (ThreadLocalRandom.current().nextInt(3) == 0) {
                        world.spawnParticle(Particle.SNOWFLAKE, animatedLoc, 2, 0.35, 0.35, 0.35, 0.01);
                    }

                    for (Player player : world.getPlayers()) {
                        if (player.isDead() || player.getGameMode().name().equals("SPECTATOR")) continue;
                        if (player.getLocation().distanceSquared(animatedLoc) <= triggerSq) {
                            if (canPlayerClaim(player)) {
                                triggerGiftDrop(player, node);
                                removeNodeEntities(node);
                                it.remove();
                            }
                            break;
                        }
                    }
                }
            }
        }.runTaskTimer(this, 20L, 4L);
    }

    private boolean canPlayerClaim(Player player) {
        checkDayRollover();
        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();

        int minMinutes = getConfig().getInt("anti-farm-and-alt.min-playtime-minutes", 120);
        int playedTicks = player.getStatistic(Statistic.PLAY_ONE_MINUTE);
        int playedMinutes = playedTicks / (20 * 60);
        if (playedMinutes < minMinutes && !player.hasPermission("winterhunt.admin")) {
            sendThrottledMessage(player, getConfig().getString("messages.not-eligible-playtime", "")
                    .replace("%minutes%", String.valueOf(minMinutes)));
            return false;
        }

        long cooldownMillis = getConfig().getLong("anti-farm-and-alt.player-claim-cooldown-seconds", 180) * 1000L;
        Long lastClaim = playerCooldowns.get(uuid);
        if (lastClaim != null && (now - lastClaim) < cooldownMillis && !player.hasPermission("winterhunt.admin")) {
            long remSec = ((lastClaim + cooldownMillis) - now) / 1000L + 1;
            sendThrottledMessage(player, getConfig().getString("messages.cooldown-active", "")
                    .replace("%seconds%", String.valueOf(remSec)));
            return false;
        }

        int dailyLimit = getConfig().getInt("anti-farm-and-alt.daily-claim-limit", 20);
        String claimPath = "daily." + currentDayKey + ".claims." + uuid;
        int currentClaims = dataConfig.getInt(claimPath, 0);
        if (currentClaims >= dailyLimit && !player.hasPermission("winterhunt.admin")) {
            sendThrottledMessage(player, getConfig().getString("messages.daily-limit-reached", "")
                    .replace("%limit%", String.valueOf(dailyLimit)));
            return false;
        }

        InetSocketAddress addr = player.getAddress();
        if (addr != null && addr.getAddress() != null && !player.hasPermission("winterhunt.admin")) {
            String ipKey = addr.getAddress().getHostAddress().replace(".", "_").replace(":", "_");
            String ipPath = "daily." + currentDayKey + ".ips." + ipKey;
            List<String> uuidsOnIp = dataConfig.getStringList(ipPath);
            int maxPerIp = getConfig().getInt("anti-farm-and-alt.max-accounts-per-ip-daily", 2);

            if (!uuidsOnIp.contains(uuid.toString())) {
                if (uuidsOnIp.size() >= maxPerIp) {
                    sendThrottledMessage(player, getConfig().getString("messages.ip-limit-reached", ""));
                    return false;
                }
                uuidsOnIp.add(uuid.toString());
                dataConfig.set(ipPath, uuidsOnIp);
            }
        }

        playerCooldowns.put(uuid, now);
        dataConfig.set(claimPath, currentClaims + 1);
        dataConfig.set("total." + uuid + ".name", player.getName());
        dataConfig.set("total." + uuid + ".count", dataConfig.getInt("total." + uuid + ".count", 0) + 1);
        saveDataFile();
        return true;
    }

    private void sendThrottledMessage(Player player, String rawMsg) {
        if (rawMsg == null || rawMsg.isEmpty()) return;
        long now = System.currentTimeMillis();
        Long lastWarn = warnCooldowns.get(player.getUniqueId());
        if (lastWarn != null && (now - lastWarn) < 5000L) return;
        warnCooldowns.put(player.getUniqueId(), now);

        String prefix = getConfig().getString("messages.prefix", "");
        player.sendMessage(mm.deserialize(prefix + rawMsg));
    }

    private synchronized ItemStack tryRollOneOfOneUnique(Player finder) {
        ConfigurationSection uSec = getConfig().getConfigurationSection("one-of-one-unique");
        if (uSec == null || !uSec.getBoolean("enabled", true)) return null;

        // Global 1-of-1 lock: once claimed, NEVER drops again anywhere in the world
        if (dataConfig.getBoolean("unique_1of1.claimed", false)) {
            return null;
        }

        double chancePercent = uSec.getDouble("drop-chance-percent", 0.25);
        if (chancePercent <= 0.0) return null;

        double roll = ThreadLocalRandom.current().nextDouble(0.0, 100.0);
        if (roll >= chancePercent) return null;

        String today = LocalDate.now().toString();
        String rewardId = uSec.getString("reward-id", "heart_of_eternal_winter");

        // Permanently lock global state BEFORE spawning item so no race condition can ever produce a 2nd copy
        dataConfig.set("unique_1of1.claimed", true);
        dataConfig.set("unique_1of1.finder_uuid", finder.getUniqueId().toString());
        dataConfig.set("unique_1of1.finder_name", finder.getName());
        dataConfig.set("unique_1of1.date", today);
        saveDataFile();

        Material mat = Material.matchMaterial(uSec.getString("material", "END_CRYSTAL"));
        if (mat == null) mat = Material.END_CRYSTAL;

        ItemStack uniqueItem = new ItemStack(mat, 1);
        ItemMeta meta = uniqueItem.getItemMeta();
        if (meta != null) {
            String rawName = uSec.getString("name", "<gold>Heart of Eternal Winter [1/1]");
            meta.displayName(mm.deserialize(rawName));

            List<Component> lore = new ArrayList<>();
            for (String line : uSec.getStringList("lore")) {
                String parsed = line
                        .replace("%finder%", finder.getName())
                        .replace("%date%", today);
                lore.add(mm.deserialize(parsed));
            }
            meta.lore(lore);

            if (uSec.contains("custom-model-data")) {
                meta.setCustomModelData(uSec.getInt("custom-model-data"));
            }
            if (uSec.getBoolean("glow", true)) {
                meta.addEnchant(Enchantment.UNBREAKING, 1, true);
                meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
            }

            meta.getPersistentDataContainer().set(rewardIdKey, PersistentDataType.STRING, rewardId);
            meta.getPersistentDataContainer().set(uniqueSerialKey, PersistentDataType.STRING, "1-OF-1-GLOBAL");
            meta.getPersistentDataContainer().set(soulboundKey, PersistentDataType.BYTE, (byte) 1);
            meta.getPersistentDataContainer().set(ownerUuidKey, PersistentDataType.STRING, finder.getUniqueId().toString());
            uniqueItem.setItemMeta(meta);
        }

        // Server-wide announcement & dramatic audio
        for (String line : getConfig().getStringList("messages.unique-found-broadcast")) {
            Bukkit.broadcast(mm.deserialize(line.replace("%player%", finder.getName())));
        }
        for (Player online : Bukkit.getOnlinePlayers()) {
            online.playSound(online.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1.0f, 1.0f);
        }

        return uniqueItem;
    }

    private void triggerGiftDrop(Player player, GiftNode node) {
        Location dropLoc = node.baseLocation.clone();
        World world = dropLoc.getWorld();
        if (world == null) return;

        // Check 1-of-1 global mythic drop first; if not rolled/already claimed, roll regular winter item
        ItemStack reward = tryRollOneOfOneUnique(player);
        boolean isUnique = (reward != null);
        if (!isUnique) {
            reward = rollWinterReward(player);
        }

        if (reward != null) {
            Item droppedItem = world.dropItemNaturally(dropLoc, reward);
            droppedItem.setOwner(player.getUniqueId());
            droppedItem.setGlowing(true);
            droppedItem.setInvulnerable(true);
            droppedItem.setUnlimitedLifetime(isUnique);
        }

        world.spawnParticle(Particle.FIREWORK, dropLoc, isUnique ? 80 : 25, 0.5, 0.5, 0.5, 0.1);
        world.spawnParticle(Particle.SNOWFLAKE, dropLoc, isUnique ? 100 : 35, 0.7, 0.7, 0.7, 0.05);
        world.playSound(dropLoc, Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.4f);
        world.playSound(dropLoc, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1.2f, 1.2f);

        String prefix = getConfig().getString("messages.prefix", "");
        String msg = getConfig().getString("messages.gift-triggered", "");
        player.sendMessage(mm.deserialize(prefix + msg));
    }

    private ItemStack rollWinterReward(Player owner) {
        ConfigurationSection rewardsSec = getConfig().getConfigurationSection("rewards");
        if (rewardsSec == null) return null;

        List<String> keys = new ArrayList<>(rewardsSec.getKeys(false));
        if (keys.isEmpty()) return null;

        int totalWeight = 0;
        for (String key : keys) {
            totalWeight += Math.max(1, rewardsSec.getInt(key + ".chance", 10));
        }

        int roll = ThreadLocalRandom.current().nextInt(totalWeight);
        int cursor = 0;
        String chosenKey = keys.get(0);
        for (String key : keys) {
            cursor += Math.max(1, rewardsSec.getInt(key + ".chance", 10));
            if (roll < cursor) {
                chosenKey = key;
                break;
            }
        }

        return buildRewardItem(chosenKey, owner, -1);
    }

    private ItemStack buildRewardItem(String rewardKey, Player owner, int overrideAmount) {
        ConfigurationSection itemSec = getConfig().getConfigurationSection("rewards." + rewardKey);
        if (itemSec == null) return null;

        Material mat = Material.matchMaterial(itemSec.getString("material", "AMETHYST_SHARD"));
        if (mat == null) mat = Material.AMETHYST_SHARD;
        int amount = overrideAmount > 0 ? overrideAmount : Math.max(1, itemSec.getInt("amount", 1));

        ItemStack item = new ItemStack(mat, amount);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            String name = itemSec.getString("name");
            if (name != null) meta.displayName(mm.deserialize(name));

            List<String> rawLore = itemSec.getStringList("lore");
            if (!rawLore.isEmpty()) {
                List<Component> lore = new ArrayList<>();
                for (String line : rawLore) {
                    lore.add(mm.deserialize(line));
                }
                meta.lore(lore);
            }

            if (itemSec.contains("custom-model-data")) {
                meta.setCustomModelData(itemSec.getInt("custom-model-data"));
            }

            if (itemSec.getBoolean("glow", false)) {
                meta.addEnchant(Enchantment.UNBREAKING, 1, true);
                meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
            }

            meta.getPersistentDataContainer().set(rewardIdKey, PersistentDataType.STRING, rewardKey);

            if (owner != null && getConfig().getBoolean("anti-farm-and-alt.soulbound-items", true)) {
                meta.getPersistentDataContainer().set(soulboundKey, PersistentDataType.BYTE, (byte) 1);
                meta.getPersistentDataContainer().set(ownerUuidKey, PersistentDataType.STRING, owner.getUniqueId().toString());
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    // ==============================================================
    // CONFIGURABLE EXCHANGE GUI (/winterhunt shop)
    // ==============================================================
    public void openExchangeShop(Player player) {
        ConfigurationSection guiSec = getConfig().getConfigurationSection("exchange-gui");
        if (guiSec == null) return;

        int rows = Math.min(6, Math.max(1, guiSec.getInt("rows", 4)));
        String title = guiSec.getString("title", "<aqua>Winter Exchange Shop");
        Inventory inv = Bukkit.createInventory(new ExchangeHolder(), rows * 9, mm.deserialize(title));

        Material fillerMat = Material.matchMaterial(guiSec.getString("filler-material", "LIGHT_BLUE_STAINED_GLASS_PANE"));
        if (fillerMat != null && fillerMat != Material.AIR) {
            ItemStack filler = new ItemStack(fillerMat);
            ItemMeta fMeta = filler.getItemMeta();
            if (fMeta != null) {
                fMeta.displayName(mm.deserialize(guiSec.getString("filler-name", " ")));
                filler.setItemMeta(fMeta);
            }
            for (int i = 0; i < inv.getSize(); i++) {
                inv.setItem(i, filler);
            }
        }

        ConfigurationSection tradesSec = guiSec.getConfigurationSection("trades");
        if (tradesSec != null) {
            for (String key : tradesSec.getKeys(false)) {
                ConfigurationSection t = tradesSec.getConfigurationSection(key);
                if (t == null) continue;

                int slot = t.getInt("slot", 0);
                if (slot < 0 || slot >= inv.getSize()) continue;

                Material dMat = Material.matchMaterial(t.getString("display-material", "NETHER_STAR"));
                if (dMat == null) dMat = Material.NETHER_STAR;

                ItemStack icon = new ItemStack(dMat);
                ItemMeta meta = icon.getItemMeta();
                if (meta != null) {
                    meta.displayName(mm.deserialize(t.getString("display-name", key)));
                    List<Component> lore = new ArrayList<>();
                    for (String line : t.getStringList("display-lore")) {
                        lore.add(mm.deserialize(line));
                    }
                    meta.lore(lore);
                    if (t.contains("custom-model-data")) {
                        meta.setCustomModelData(t.getInt("custom-model-data"));
                    }
                    if (t.getBoolean("glow", false)) {
                        meta.addEnchant(Enchantment.UNBREAKING, 1, true);
                        meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
                    }
                    meta.getPersistentDataContainer().set(tradeKey, PersistentDataType.STRING, key);
                    icon.setItemMeta(meta);
                }
                inv.setItem(slot, icon);
            }
        }

        player.openInventory(inv);
    }

    private void processTrade(Player player, String tradeId) {
        ConfigurationSection t = getConfig().getConfigurationSection("exchange-gui.trades." + tradeId);
        if (t == null) return;

        String prefix = getConfig().getString("messages.prefix", "");
        String costRewardId = t.getString("cost-reward-id", "");
        Material costMat = Material.matchMaterial(t.getString("cost-material", "AMETHYST_SHARD"));
        int costAmount = Math.max(1, t.getInt("cost-amount", 1));

        List<ItemStack> givenItems = buildTradeGiveItems(t, player);
        if (!givenItems.isEmpty() && countEmptySlots(player) < givenItems.size()) {
            player.sendMessage(mm.deserialize(prefix + getConfig().getString("messages.exchange-inventory-full", "")));
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
            return;
        }

        int owned = countMatchingCost(player, costRewardId, costMat);
        if (owned < costAmount) {
            String reqName;
            String uniqueId = getConfig().getString("one-of-one-unique.reward-id", "heart_of_eternal_winter");
            if (uniqueId.equals(costRewardId)) {
                reqName = getConfig().getString("one-of-one-unique.name", costRewardId);
            } else if (!costRewardId.isEmpty()) {
                reqName = getConfig().getString("rewards." + costRewardId + ".name", costRewardId);
            } else {
                reqName = costMat != null ? costMat.name() : "Item";
            }
            String msg = getConfig().getString("messages.exchange-not-enough", "")
                    .replace("%amount%", String.valueOf(costAmount))
                    .replace("%required%", reqName);
            player.sendMessage(mm.deserialize(prefix + msg));
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
            return;
        }

        consumeMatchingCost(player, costRewardId, costMat, costAmount);

        for (ItemStack item : givenItems) {
            player.getInventory().addItem(item);
        }

        for (String cmd : t.getStringList("commands")) {
            String parsed = cmd.replace("%player%", player.getName());
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), parsed);
        }

        String rewardDisplayName = t.getString("display-name", tradeId);
        player.sendMessage(mm.deserialize(prefix + getConfig().getString("messages.exchange-success", "")
                .replace("%reward%", rewardDisplayName)));
        player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.3f);
    }

    private int countMatchingCost(Player player, String rewardId, Material fallbackMat) {
        int total = 0;
        for (ItemStack item : player.getInventory().getContents()) {
            if (isMatchingCostItem(item, rewardId, fallbackMat)) {
                total += item.getAmount();
            }
        }
        return total;
    }

    private void consumeMatchingCost(Player player, String rewardId, Material fallbackMat, int toRemove) {
        int remaining = toRemove;
        ItemStack[] contents = player.getInventory().getContents();
        for (int i = 0; i < contents.length && remaining > 0; i++) {
            ItemStack item = contents[i];
            if (!isMatchingCostItem(item, rewardId, fallbackMat)) continue;

            int amt = item.getAmount();
            if (amt <= remaining) {
                remaining -= amt;
                player.getInventory().setItem(i, null);
            } else {
                item.setAmount(amt - remaining);
                remaining = 0;
            }
        }
    }

    private boolean isMatchingCostItem(ItemStack item, String rewardId, Material fallbackMat) {
        if (item == null || item.getType() == Material.AIR) return false;
        if (rewardId != null && !rewardId.isEmpty()) {
            if (!item.hasItemMeta()) return false;
            String tag = item.getItemMeta().getPersistentDataContainer().get(rewardIdKey, PersistentDataType.STRING);
            return rewardId.equals(tag);
        }
        return fallbackMat != null && item.getType() == fallbackMat;
    }

    private List<ItemStack> buildTradeGiveItems(ConfigurationSection tradeSec, Player owner) {
        List<ItemStack> result = new ArrayList<>();
        List<Map<?, ?>> list = tradeSec.getMapList("give-items");
        for (Map<?, ?> raw : list) {
            String matStr = String.valueOf(raw.get("material"));
            Material mat = Material.matchMaterial(matStr);
            if (mat == null) continue;

            int amount = raw.containsKey("amount") ? Integer.parseInt(String.valueOf(raw.get("amount"))) : 1;
            ItemStack item = new ItemStack(mat, Math.max(1, amount));
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                if (raw.containsKey("name")) {
                    meta.displayName(mm.deserialize(String.valueOf(raw.get("name"))));
                }
                if (raw.get("lore") instanceof List<?> loreList) {
                    List<Component> lore = new ArrayList<>();
                    for (Object l : loreList) {
                        lore.add(mm.deserialize(String.valueOf(l)));
                    }
                    meta.lore(lore);
                }
                if (raw.containsKey("custom-model-data")) {
                    meta.setCustomModelData(Integer.parseInt(String.valueOf(raw.get("custom-model-data"))));
                }
                if (raw.get("enchants") instanceof List<?> enchList) {
                    for (Object eObj : enchList) {
                        String[] parts = String.valueOf(eObj).split(":");
                        Enchantment ench = Enchantment.getByName(parts[0].toUpperCase());
                        int lvl = parts.length > 1 ? Integer.parseInt(parts[1]) : 1;
                        if (ench != null) {
                            meta.addEnchant(ench, lvl, true);
                        }
                    }
                }
                Object glowVal = raw.get("glow");
                if (glowVal != null && Boolean.parseBoolean(String.valueOf(glowVal))) {
                    meta.addEnchant(Enchantment.UNBREAKING, 1, true);
                    meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
                }
                Object soulboundVal = raw.get("soulbound");
                if (soulboundVal != null && Boolean.parseBoolean(String.valueOf(soulboundVal))) {
                    meta.getPersistentDataContainer().set(soulboundKey, PersistentDataType.BYTE, (byte) 1);
                    meta.getPersistentDataContainer().set(ownerUuidKey, PersistentDataType.STRING, owner.getUniqueId().toString());
                }
                item.setItemMeta(meta);
            }
            result.add(item);
        }
        return result;
    }

    private int countEmptySlots(Player player) {
        int empty = 0;
        for (ItemStack item : player.getInventory().getStorageContents()) {
            if (item == null || item.getType() == Material.AIR) empty++;
        }
        return empty;
    }

    private boolean isSoulbound(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(soulboundKey, PersistentDataType.BYTE);
    }

    private String getSoulboundOwner(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(ownerUuidKey, PersistentDataType.STRING);
    }

    @EventHandler
    public void onPickupSoulbound(EntityPickupItemEvent event) {
        ItemStack stack = event.getItem().getItemStack();
        if (!isSoulbound(stack)) return;

        String ownerStr = getSoulboundOwner(stack);
        if (ownerStr != null && !event.getEntity().getUniqueId().toString().equals(ownerStr)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onDropSoulbound(PlayerDropItemEvent event) {
        if (isSoulbound(event.getItemDrop().getItemStack())) {
            event.setCancelled(true);
            String prefix = getConfig().getString("messages.prefix", "");
            String msg = getConfig().getString("messages.soulbound-blocked", "");
            event.getPlayer().sendMessage(mm.deserialize(prefix + msg));
        }
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;

        if (event.getInventory().getHolder() instanceof ExchangeHolder) {
            event.setCancelled(true);
            ItemStack clicked = event.getCurrentItem();
            if (clicked != null && clicked.hasItemMeta()) {
                String tradeId = clicked.getItemMeta().getPersistentDataContainer().get(tradeKey, PersistentDataType.STRING);
                if (tradeId != null) {
                    processTrade(player, tradeId);
                }
            }
            return;
        }

        ItemStack current = event.getCurrentItem();
        ItemStack cursor = event.getCursor();

        if (event.getClickedInventory() != null && event.getClickedInventory() != player.getInventory()) {
            if (isSoulbound(cursor)) {
                event.setCancelled(true);
                player.sendMessage(mm.deserialize(getConfig().getString("messages.prefix", "") + getConfig().getString("messages.soulbound-blocked", "")));
            }
        } else if (event.isShiftClick() && isSoulbound(current) && event.getInventory().getSize() != player.getInventory().getSize()) {
            event.setCancelled(true);
            player.sendMessage(mm.deserialize(getConfig().getString("messages.prefix", "") + getConfig().getString("messages.soulbound-blocked", "")));
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder() instanceof ExchangeHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onHopperMoveSoulbound(InventoryMoveItemEvent event) {
        if (isSoulbound(event.getItem())) {
            event.setCancelled(true);
        }
    }

    private void removeNodeEntities(GiftNode node) {
        Entity e1 = Bukkit.getEntity(node.itemDisplayId);
        if (e1 != null) e1.remove();
        Entity e2 = Bukkit.getEntity(node.textDisplayId);
        if (e2 != null) e2.remove();
    }

    private void clearAllNodes() {
        for (GiftNode node : activeNodes.values()) {
            removeNodeEntities(node);
        }
        activeNodes.clear();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String prefix = getConfig().getString("messages.prefix", "");
        if (label.equalsIgnoreCase("wintershop") || (args.length > 0 && args[0].equalsIgnoreCase("shop"))) {
            if (sender instanceof Player p) {
                openExchangeShop(p);
            }
            return true;
        }

        if (args.length > 0 && args[0].equalsIgnoreCase("unique")) {
            boolean claimed = dataConfig.getBoolean("unique_1of1.claimed", false);
            if (!claimed) {
                sender.sendMessage(mm.deserialize(prefix + "<#7AE582>ᴀʀᴛɪꜰᴀᴋ 1/1 <#FFD166>ʜᴇᴀʀᴛ ᴏꜰ ᴇᴛᴇʀɴᴀʟ ᴡɪɴᴛᴇʀ <#7AE582>ʙᴇʟᴜᴍ ᴅɪᴛᴇᴍᴜᴋᴀɴ! ᴍᴀꜱɪʜ ᴀᴅᴀ 1 ᴅɪ ᴡᴏʀʟᴅ."));
            } else {
                String finder = dataConfig.getString("unique_1of1.finder_name", "Unknown");
                String date = dataConfig.getString("unique_1of1.date", "-");
                sender.sendMessage(mm.deserialize(prefix + "<#FF6B6B>ᴀʀᴛɪꜰᴀᴋ 1/1 ꜱᴜᴅᴀʜ ᴅɪᴛᴇᴍᴜᴋᴀɴ ᴏʟᴇʜ <#FFD166>" + finder + " <#555555>(" + date + ")"));
            }
            return true;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("stats")) {
            if (sender instanceof Player p) {
                checkDayRollover();
                int today = dataConfig.getInt("daily." + currentDayKey + ".claims." + p.getUniqueId(), 0);
                int total = dataConfig.getInt("total." + p.getUniqueId() + ".count", 0);
                int limit = getConfig().getInt("anti-farm-and-alt.daily-claim-limit", 20);
                p.sendMessage(mm.deserialize(prefix + "<#AEEFFF>ʜᴀʀɪ ɪɴɪ: <#00D2FF>" + today + "/" + limit + " <#555555>| <#AEEFFF>ᴛᴏᴛᴀʟ: <#FFD166>" + total));
                p.sendMessage(mm.deserialize(prefix + "<#AEEFFF>ɢᴜɴᴀᴋᴀɴ <#FFD166>/ᴡɪɴᴛᴇʀꜱʜᴏᴘ <#AEEFFF>ᴜɴᴛᴜᴋ ᴍᴇɴᴜᴋᴀʀ ɪᴛᴇᴍ ᴡɪɴᴛᴇʀ!"));
            }
            return true;
        }

        if (!sender.hasPermission("winterhunt.admin")) {
            sender.sendMessage(mm.deserialize(prefix + "<#FF6B6B>ᴋᴀᴍᴜ ᴛɪᴅᴀᴋ ᴘᴜɴʏᴀ ɪᴢɪɴ."));
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "reload" -> {
                reloadConfig();
                sender.sendMessage(mm.deserialize(prefix + getConfig().getString("messages.admin-reloaded", "")));
            }
            case "spawn" -> {
                if (sender instanceof Player p) {
                    spawnGiftNode(p.getLocation().add(0, 2.0, 0));
                    sender.sendMessage(mm.deserialize(prefix + getConfig().getString("messages.admin-spawned", "")));
                }
            }
            case "clear" -> {
                clearAllNodes();
                sender.sendMessage(mm.deserialize(prefix + getConfig().getString("messages.admin-cleared", "")));
            }
            case "give" -> {
                if (args.length < 3) {
                    sender.sendMessage(mm.deserialize(prefix + "<#FFD166>ɢᴜɴᴀᴋᴀɴ: /winterhunt give <player> <reward_id> [jumlah]"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    sender.sendMessage(mm.deserialize(prefix + "<#FF6B6B>ᴘᴇᴍᴀɪɴ <#FFFFFF>" + args[1] + " <#FF6B6B>ᴛɪᴅᴀᴋ ᴅɪᴛᴇᴍᴜᴋᴀɴ / ᴏꜰꜰʟɪɴᴇ."));
                    return true;
                }
                String rewardId = args[2];
                int amount = 1;
                if (args.length >= 4) {
                    try {
                        amount = Math.max(1, Integer.parseInt(args[3]));
                    } catch (NumberFormatException e) {
                        sender.sendMessage(mm.deserialize(prefix + "<#FF6B6B>ᴊᴜᴍʟᴀʜ ʜᴀʀᴜꜱ ʙᴇʀᴜᴘᴀ ᴀɴɢᴋᴀ."));
                        return true;
                    }
                }
                ItemStack given = createAdminRewardItem(rewardId, target, amount);
                if (given == null) {
                    sender.sendMessage(mm.deserialize(prefix + "<#FF6B6B>ɪᴅ ɪᴛᴇᴍ <#FFD166>" + rewardId + " <#FF6B6B>ᴛɪᴅᴀᴋ ᴅɪᴛᴇᴍᴜᴋᴀɴ ᴅɪ config.yml."));
                    return true;
                }
                Map<Integer, ItemStack> leftover = target.getInventory().addItem(given);
                for (ItemStack rem : leftover.values()) {
                    target.getWorld().dropItemNaturally(target.getLocation(), rem);
                }
                sender.sendMessage(mm.deserialize(prefix + "<#7AE582>ʙᴇʀʜᴀꜱɪʟ ᴍᴇᴍʙᴇʀɪᴋᴀɴ <#FFD166>" + given.getAmount() + "x " + rewardId + " <#7AE582>ᴋᴇ <#FFFFFF>" + target.getName() + "<#7AE582>."));
                if (!sender.equals(target)) {
                    target.sendMessage(mm.deserialize(prefix + "<#7AE582>ᴋᴀᴍᴜ ᴍᴇɴᴇʀɪᴍᴀ <#FFD166>" + given.getAmount() + "x " + rewardId + " <#7AE582>ᴅᴀʀɪ ᴀᴅᴍɪɴ!"));
                }
            }
            case "resetunique" -> {
                dataConfig.set("unique_1of1.claimed", false);
                dataConfig.set("unique_1of1.finder_uuid", null);
                dataConfig.set("unique_1of1.finder_name", null);
                dataConfig.set("unique_1of1.date", null);
                saveDataFile();
                sender.sendMessage(mm.deserialize(prefix + getConfig().getString("messages.admin-unique-reset", "")));
            }
            default -> sender.sendMessage(mm.deserialize(prefix + "<#FFD166>/winterhunt <shop|stats|unique|give|spawn|clear|resetunique|reload>"));
        }
        return true;
    }

    private ItemStack createAdminRewardItem(String rewardId, Player owner, int amount) {
        ConfigurationSection uSec = getConfig().getConfigurationSection("one-of-one-unique");
        if (uSec != null && rewardId.equalsIgnoreCase(uSec.getString("reward-id", "heart_of_eternal_winter"))) {
            String today = LocalDate.now().toString();
            Material mat = Material.matchMaterial(uSec.getString("material", "END_CRYSTAL"));
            if (mat == null) mat = Material.END_CRYSTAL;

            ItemStack uniqueItem = new ItemStack(mat, 1);
            ItemMeta meta = uniqueItem.getItemMeta();
            if (meta != null) {
                meta.displayName(mm.deserialize(uSec.getString("name", "<gold>Heart of Eternal Winter [1/1]")));
                List<Component> lore = new ArrayList<>();
                for (String line : uSec.getStringList("lore")) {
                    lore.add(mm.deserialize(line
                            .replace("%finder%", owner.getName())
                            .replace("%date%", today)));
                }
                meta.lore(lore);
                if (uSec.contains("custom-model-data")) {
                    meta.setCustomModelData(uSec.getInt("custom-model-data"));
                }
                if (uSec.getBoolean("glow", true)) {
                    meta.addEnchant(Enchantment.UNBREAKING, 1, true);
                    meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
                }
                meta.getPersistentDataContainer().set(rewardIdKey, PersistentDataType.STRING, uSec.getString("reward-id", "heart_of_eternal_winter"));
                meta.getPersistentDataContainer().set(uniqueSerialKey, PersistentDataType.STRING, "1-OF-1-GLOBAL");
                meta.getPersistentDataContainer().set(soulboundKey, PersistentDataType.BYTE, (byte) 1);
                meta.getPersistentDataContainer().set(ownerUuidKey, PersistentDataType.STRING, owner.getUniqueId().toString());
                uniqueItem.setItemMeta(meta);
            }
            return uniqueItem;
        }
        return buildRewardItem(rewardId, owner, amount);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> subs = new ArrayList<>(List.of("shop", "stats", "unique"));
            if (sender.hasPermission("winterhunt.admin")) {
                subs.addAll(List.of("give", "spawn", "clear", "resetunique", "reload"));
            }
            return subs.stream().filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("give") && sender.hasPermission("winterhunt.admin")) {
            return Bukkit.getOnlinePlayers().stream()
                    .map(Player::getName)
                    .filter(n -> n.toLowerCase().startsWith(args[1].toLowerCase()))
                    .toList();
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("give") && sender.hasPermission("winterhunt.admin")) {
            List<String> ids = new ArrayList<>();
            ConfigurationSection rewardsSec = getConfig().getConfigurationSection("rewards");
            if (rewardsSec != null) {
                ids.addAll(rewardsSec.getKeys(false));
            }
            ConfigurationSection uSec = getConfig().getConfigurationSection("one-of-one-unique");
            if (uSec != null) {
                ids.add(uSec.getString("reward-id", "heart_of_eternal_winter"));
            }
            return ids.stream().filter(id -> id.toLowerCase().startsWith(args[2].toLowerCase())).toList();
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("give") && sender.hasPermission("winterhunt.admin")) {
            return List.of("1", "2", "5", "10");
        }
        return Collections.emptyList();
    }
}
