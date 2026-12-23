package ru.magmaworld.magmashulkers;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Display;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MagmaShulkers extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private final Map<Location, ActiveShulker> activeShulkers = new HashMap<>();
    private final Map<UUID, String> editingRarity = new HashMap<>();
    private final Map<UUID, Long> lastBreakTick = new HashMap<>();
    private final Random random = new Random();

    private static final double[] CHANCE_STEPS = {5.0, 10.0, 15.0, 20.0, 25.0, 30.0, 40.0, 50.0, 60.0, 75.0, 85.0, 100.0};

    private File lootFile;
    private FileConfiguration lootConfig;
    private NamespacedKey chanceKey;
    private BukkitTask spawnTask;

    private static class ActiveShulker {
        String typeKey;
        String displayName;
        int clicksLeft;
        TextDisplay hologram;
        long spawnTime;
    }

    private static class LootEntry {
        ItemStack item;
        double chance;

        LootEntry(ItemStack item, double chance) {
            this.item = item;
            this.chance = chance;
        }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        chanceKey = new NamespacedKey(this, "drop_chance");
        setupLootFile();

        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("mshulker")).setExecutor(this);
        Objects.requireNonNull(getCommand("mshulker")).setTabCompleter(this);

        startSpawnTask();

        new BukkitRunnable() {
            @Override
            public void run() {
                long despawnSec = getConfig().getLong("despawn-time", 600);
                if (despawnSec <= 0) return;

                long now = System.currentTimeMillis();
                List> toRemove = new ArrayList<>();
                for (Map.Entry<Location, ActiveShulker> entry : activeShulkers.entrySet()) {
                    if ((now - entry.getValue().spawnTime) / 1000L >= despawnSec) {
                        entry.getKey().getBlock().setType(Material.AIR);
                        if (entry.getValue().hologram != null) entry.getValue().hologram.remove();

                        if (getConfig().getBoolean("broadcast-messages", false)) {
                            String msg = getConfig().getString("messages.despawn", "")
                                    .replace("%name%", entry.getValue().displayName);
                            if (!msg.isEmpty()) Bukkit.broadcast(color(msg));
                        }
                        toRemove.add(entry);
                    }
                }
                for (Map.Entry<Location, ActiveShulker> entry : toRemove) {
                    activeShulkers.remove(entry.getKey());
                }
            }
        }.runTaskTimer(this, 200L, 200L);
    }

    private void startSpawnTask() {
        if (spawnTask != null && !spawnTask.isCancelled()) {
            spawnTask.cancel();
        }
        long intervalSeconds = Math.max(5L, getConfig().getLong("spawn-interval", 300));
        long intervalTicks = intervalSeconds * 20L;

        spawnTask = new BukkitRunnable() {
            @Override
            public void run() {
                spawnRandomShulker();
            }
        }.runTaskTimer(this, intervalTicks, intervalTicks);
    }

    @Override
    public void onDisable() {
        if (spawnTask != null) spawnTask.cancel();
        for (Map.Entry<Location, ActiveShulker> entry : activeShulkers.entrySet()) {
            entry.getKey().getBlock().setType(Material.AIR);
            if (entry.getValue().hologram != null) {
                entry.getValue().hologram.remove();
            }
        }
        activeShulkers.clear();
    }

    private void setupLootFile() {
        lootFile = new File(getDataFolder(), "loot.yml");
        if (!lootFile.exists()) {
            try {
                lootFile.getParentFile().mkdirs();
                lootFile.createNewFile();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        lootConfig = YamlConfiguration.loadConfiguration(lootFile);
    }

    private void saveLootFile() {
        try {
            lootConfig.save(lootFile);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    public void spawnRandomShulker() {
        int maxActive = getConfig().getInt("max-active", 3);
        if (activeShulkers.size() >= maxActive) return;

        List<String> locStrings = getConfig().getStringList("locations");
        if (locStrings.isEmpty()) return;

        List<Location> freeLocations = new ArrayList<>();
        for (String s : locStrings) {
            Location loc = parseLocation(s);
            if (loc != null && !activeShulkers.containsKey(loc)) {
                freeLocations.add(loc);
            }
        }
        if (freeLocations.isEmpty()) return;

        Location spawnLoc = freeLocations.get(random.nextInt(freeLocations.size()));
        String chosenType = pickRandomType();
        if (chosenType == null) return;

        spawnSpecificShulker(spawnLoc, chosenType);
    }

    public void spawnSpecificShulker(Location spawnLoc, String typeKey) {
        ConfigurationSection sec = getConfig().getConfigurationSection("types." + typeKey);
        if (sec == null) return;

        Material mat = Material.matchMaterial(sec.getString("material", "SHULKER_BOX"));
        if (mat == null) mat = Material.SHULKER_BOX;

        String name = sec.getString("name", "&eШалкер");
        int clicks = sec.getInt("clicks", 10);

        spawnLoc.getBlock().setType(mat);

        Location holoLoc = spawnLoc.clone().add(0.5, 1.35, 0.5);
        TextDisplay display = (TextDisplay) spawnLoc.getWorld().spawnEntity(holoLoc, EntityType.TEXT_DISPLAY);
        display.setBillboard(Display.Billboard.CENTER);
        display.text(color(name + "\n&7Прочность: &e" + clicks));

        ActiveShulker active = new ActiveShulker();
        active.typeKey = typeKey;
        active.displayName = name;
        active.clicksLeft = clicks;
        active.hologram = display;
        active.spawnTime = System.currentTimeMillis();

        activeShulkers.put(spawnLoc, active);
        spawnLoc.getWorld().strikeLightningEffect(spawnLoc);

        if (getConfig().getBoolean("broadcast-messages", false)) {
            String msg = getConfig().getString("messages.spawn", "")
                    .replace("%name%", name)
                    .replace("%x%", String.valueOf(spawnLoc.getBlockX()))
                    .replace("%y%", String.valueOf(spawnLoc.getBlockY()))
                    .replace("%z%", String.valueOf(spawnLoc.getBlockZ()));
            if (!msg.isEmpty()) {
                Bukkit.broadcast(color(msg));
            }
        }
    }

    private String pickRandomType() {
        ConfigurationSection types = getConfig().getConfigurationSection("types");
        if (types == null) return null;

        int totalWeight = 0;
        for (String key : types.getKeys(false)) {
            totalWeight += types.getInt(key + ".spawn-chance", 10);
        }
        if (totalWeight <= 0) return null;

        int r = random.nextInt(totalWeight);
        int current = 0;
        for (String key : types.getKeys(false)) {
            current += types.getInt(key + ".spawn-chance", 10);
            if (r < current) return key;
        }
        return null;
    }
        @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getClickedBlock() == null) return;
        Location loc = event.getClickedBlock().getLocation();
        if (!activeShulkers.containsKey(loc)) return;

        if (event.getAction() != Action.LEFT_CLICK_BLOCK) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onBreak(BlockBreakEvent event) {
        Location loc = event.getBlock().getLocation();
        ActiveShulker active = activeShulkers.get(loc);
        if (active == null) return;

        event.setDropItems(false);
        event.setCancelled(true);

        Player player = event.getPlayer();
        long nowTick = Bukkit.getCurrentTick();
        Long prevTick = lastBreakTick.get(player.getUniqueId());
        if (prevTick != null && prevTick == nowTick) {
            return;
        }
        lastBreakTick.put(player.getUniqueId(), nowTick);

        active.clicksLeft--;

        loc.getWorld().playSound(loc, Sound.BLOCK_SHULKER_BOX_CLOSE, 1.0f, 1.5f);
        loc.getWorld().spawnParticle(Particle.FLAME, loc.clone().add(0.5, 0.5, 0.5), 10, 0.3, 0.3, 0.3, 0.02);

        if (active.clicksLeft > 0) {
            active.hologram.text(color(active.displayName + "\n&7Прочность: &e" + active.clicksLeft));
        } else {
            activeShulkers.remove(loc);
            loc.getBlock().setType(Material.AIR);
            if (active.hologram != null) active.hologram.remove();

            loc.getWorld().playSound(loc, Sound.ENTITY_GENERIC_EXPLODE, 1.0f, 1.2f);
            dropLoot(loc, player, active.typeKey);

            if (getConfig().getBoolean("broadcast-messages", false)) {
                String msg = getConfig().getString("messages.opened", "")
                        .replace("%player%", player.getName())
                        .replace("%name%", active.displayName);
                if (!msg.isEmpty()) {
                    Bukkit.broadcast(color(msg));
                }
            }
        }
    }

    private void dropLoot(Location loc, Player player, String typeKey) {
        ConfigurationSection sec = getConfig().getConfigurationSection("types." + typeKey);
        if (sec == null) return;

        for (String cmdLine : sec.getStringList("commands")) {
            String[] split = cmdLine.split(";", 2);
            double chance = 100.0;
            String cmd = cmdLine;
            if (split.length == 2) {
                try {
                    chance = Double.parseDouble(split[0]);
                    cmd = split[1];
                } catch (NumberFormatException ignored) {}
            }
            if (random.nextDouble() * 100.0 <= chance) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("%player%", player.getName()));
            }
        }

        ConfigurationSection lootSec = lootConfig.getConfigurationSection(typeKey);
        if (lootSec == null) return;

        List<LootEntry> pool = new ArrayList<>();
        for (String slotKey : lootSec.getKeys(false)) {
            ItemStack item = lootSec.getItemStack(slotKey + ".item");
            double chance = lootSec.getDouble(slotKey + ".chance", 50.0);
            if (item != null && item.getType() != Material.AIR) {
                pool.add(new LootEntry(item.clone(), chance));
            }
        }

        if (pool.isEmpty()) return;

        int minDrops = sec.getInt("min-drops", 2);
        int maxDrops = sec.getInt("max-drops", 4);
        int targetCount = minDrops + random.nextInt(Math.max(1, maxDrops - minDrops + 1));

        Collections.shuffle(pool);
        List<ItemStack> toDrop = new ArrayList<>();

        for (LootEntry entry : pool) {
            if (toDrop.size() >= targetCount) break;
            if (random.nextDouble() * 100.0 <= entry.chance) {
                toDrop.add(entry.item);
            }
        }

        int safety = 0;
        while (toDrop.size() < Math.min(minDrops, pool.size()) && safety < 50) {
            LootEntry fallback = pool.get(random.nextInt(pool.size()));
            if (!toDrop.contains(fallback.item)) {
                toDrop.add(fallback.item);
            }
            safety++;
        }

        Location dropCenter = loc.clone().add(0.5, 0.7, 0.5);
        for (ItemStack dropItem : toDrop) {
            var dropped = loc.getWorld().dropItem(dropCenter, dropItem);
            dropped.setVelocity(new Vector((random.nextDouble() - 0.5) * 0.35, 0.38, (random.nextDouble() - 0.5) * 0.35));
        }
    }

    private void openLootEditor(Player player, String typeKey) {
        Inventory inv = Bukkit.createInventory(null, 54, color("&8Редактор лута: &#FF5500" + typeKey));
        ConfigurationSection lootSec = lootConfig.getConfigurationSection(typeKey);

        if (lootSec != null) {
            for (String slotKey : lootSec.getKeys(false)) {
                try {
                    int slot = Integer.parseInt(slotKey);
                    if (slot >= 0 && slot < 45) {
                        ItemStack item = lootSec.getItemStack(slotKey + ".item");
                        double chance = lootSec.getDouble(slotKey + ".chance", 50.0);
                        if (item != null && item.getType() != Material.AIR) {
                            inv.setItem(slot, applyEditorDisplay(item.clone(), chance));
                        }
                    }
                } catch (NumberFormatException ignored) {}
            }
        }

        ItemStack glass = createGuiItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 45; i < 54; i++) inv.setItem(i, glass);

        inv.setItem(47, createGuiItem(Material.BOOK, "&#FF5500Как настраивать лут:",
                "&71. &fЛКМ &7— перетащи любые предметы",
                "&7   в верхние 45 слотов.",
                "&72. &eПКМ &7по предмету — изменить шанс",
                "&7   по кругу (от 5% до 100%).",
                "&73. Закрой меню (ESC) — всё сохранится!"));

        inv.setItem(49, createGuiItem(Material.BARRIER, "&cОчистить весь лут",
                "&7Нажми, чтобы удалить все предметы",
                "&7из этой редкости."));

        inv.setItem(51, createGuiItem(Material.LIME_DYE, "&aСохранить и выйти"));

        editingRarity.put(player.getUniqueId(), typeKey);
        player.openInventory(inv);
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        UUID uuid = player.getUniqueId();
        if (!editingRarity.containsKey(uuid)) return;

        int rawSlot = event.getRawSlot();
        Inventory topInv = event.getView().getTopInventory();

        if (rawSlot >= 45 && rawSlot < 54) {
            event.setCancelled(true);
            if (rawSlot == 51) {
                player.closeInventory();
            } else if (rawSlot == 49) {
                for (int i = 0; i < 45; i++) {
                    topInv.setItem(i, null);
                }
                player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 1f, 1f);
            }
            return;
        }

        if (event.isShiftClick() || event.getClick() == ClickType.DOUBLE_CLICK) {
            if (rawSlot >= 54) {
                event.setCancelled(true);
                return;
            }
        }

        if (rawSlot >= 0 && rawSlot < 45) {
            ItemStack clicked = event.getCurrentItem();

            if (event.getClick() == ClickType.RIGHT || event.getClick() == ClickType.SHIFT_RIGHT) {
                if (clicked != null && clicked.getType() != Material.AIR) {
                    event.setCancelled(true);
                    double currentChance = getChanceFromItem(clicked);
                    double nextChance = (event.getClick() == ClickType.SHIFT_RIGHT) ? 50.0 : getNextChance(currentChance);

                    ItemStack clean = stripEditorDisplay(clicked);
                    topInv.setItem(rawSlot, applyEditorDisplay(clean, nextChance));
                    player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.3f);
                }
                return;
            }

            if (clicked != null && clicked.getType() != Material.AIR && (event.getCursor() == null || event.getCursor().getType() == Material.AIR)) {
                double savedChance = getChanceFromItem(clicked);
                ItemStack clean = stripEditorDisplay(clicked);
                var meta = clean.getItemMeta();
                if (meta != null) {
                    meta.getPersistentDataContainer().set(chanceKey, PersistentDataType.DOUBLE, savedChance);
                    clean.setItemMeta(meta);
                }
                event.setCurrentItem(clean);
            }

            if (event.getCursor() != null && event.getCursor().getType() != Material.AIR) {
                Bukkit.getScheduler().runTask(this, () -> {
                    ItemStack placed = topInv.getItem(rawSlot);
                    if (placed != null && placed.getType() != Material.AIR) {
                        double chance = getChanceFromItem(placed);
                        topInv.setItem(rawSlot, applyEditorDisplay(stripEditorDisplay(placed), chance));
                    }
                });
            }
        }
    }
        @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!editingRarity.containsKey(player.getUniqueId())) return;

        for (int slot : event.getRawSlots()) {
            if (slot >= 45 && slot < 54) {
                event.setCancelled(true);
                return;
            }
        }

        Inventory topInv = event.getView().getTopInventory();
        Bukkit.getScheduler().runTask(this, () -> {
            for (int slot : event.getRawSlots()) {
                if (slot >= 0 && slot < 45) {
                    ItemStack item = topInv.getItem(slot);
                    if (item != null && item.getType() != Material.AIR) {
                        double chance = getChanceFromItem(item);
                        topInv.setItem(slot, applyEditorDisplay(stripEditorDisplay(item), chance));
                    }
                }
            }
        });
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        UUID uuid = player.getUniqueId();

        if (editingRarity.containsKey(uuid)) {
            String typeKey = editingRarity.remove(uuid);
            saveEditorInventory(event.getView().getTopInventory(), typeKey);
            player.sendMessage(color("&aЛут и шансы для редкости &#FF5500" + typeKey + " &aуспешно сохранены!"));
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1f);
        }
    }

    private double getNextChance(double current) {
        for (double step : CHANCE_STEPS) {
            if (step > current + 0.01) {
                return step;
            }
        }
        return CHANCE_STEPS[0];
    }

    private void saveEditorInventory(Inventory inv, String typeKey) {
        lootConfig.set(typeKey, null);
        for (int i = 0; i < 45; i++) {
            ItemStack item = inv.getItem(i);
            if (item != null && item.getType() != Material.AIR) {
                double chance = getChanceFromItem(item);
                ItemStack cleanItem = stripEditorDisplay(item);
                lootConfig.set(typeKey + "." + i + ".item", cleanItem);
                lootConfig.set(typeKey + "." + i + ".chance", chance);
            }
        }
        saveLootFile();
    }

    private ItemStack applyEditorDisplay(ItemStack item, double chance) {
        var meta = item.getItemMeta();
        if (meta == null) return item;

        meta.getPersistentDataContainer().set(chanceKey, PersistentDataType.DOUBLE, chance);
        List<Component> lore = meta.hasLore() && meta.lore() != null ? new ArrayList<>(meta.lore()) : new ArrayList<>();
        lore.add(color("&8&m-----------------------"));
        lore.add(color("&7Шанс выпадения: &e" + chance + "%"));
        lore.add(color("&eПКМ &7— изменить шанс"));
        meta.lore(lore);
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack stripEditorDisplay(ItemStack item) {
        ItemStack copy = item.clone();
        var meta = copy.getItemMeta();
        if (meta == null) return copy;

        boolean hadMarker = meta.getPersistentDataContainer().has(chanceKey, PersistentDataType.DOUBLE);
        meta.getPersistentDataContainer().remove(chanceKey);

        if (hadMarker && meta.hasLore() && meta.lore() != null) {
            List<Component> lore = new ArrayList<>(meta.lore());
            if (lore.size() >= 3) {
                lore.subList(lore.size() - 3, lore.size()).clear();
            }
            meta.lore(lore.isEmpty() ? null : lore);
        }
        copy.setItemMeta(meta);
        return copy;
    }

    private double getChanceFromItem(ItemStack item) {
        var meta = item.getItemMeta();
        if (meta == null) return 50.0;
        return meta.getPersistentDataContainer().getOrDefault(chanceKey, PersistentDataType.DOUBLE, 50.0);
    }

    private ItemStack createGuiItem(Material mat, String name, String... loreLines) {
        ItemStack item = new ItemStack(mat);
        var meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(color(name));
            if (loreLines.length != 0) {
                List<Component> lore = new ArrayList<>();
                for (String line : loreLines) lore.add(color(line));
                meta.lore(lore);
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String... args) {
        if (!(sender instanceof Player player)) return true;

        if (args.length == 0) {
            player.sendMessage(color("&#FF5500/mshulker edit [редкость] &7- открыть GUI настройки лута и шансов"));
            player.sendMessage(color("&#FF5500/mshulker addpoint &7- добавить точку спавна под ногами"));
            player.sendMessage(color("&#FF5500/mshulker settime [секунды] &7- задать интервал появления шалкеров"));
            player.sendMessage(color("&#FF5500/mshulker forcespawn [редкость] &7- заспавнить шалкер сейчас"));
            player.sendMessage(color("&#FF5500/mshulker reload &7- перезагрузить конфиг и таймер спавна"));
            return true;
        }

        if (args[0].equalsIgnoreCase("edit")) {
            if (args.length < 2) {
                player.sendMessage(color("&cУкажи редкость! Например: /mshulker edit common"));
                return true;
            }
            String rarity = args[1].toLowerCase();
            if (!getConfig().contains("types." + rarity)) {
                player.sendMessage(color("&cРедкость &e" + rarity + " &cне найдена в config.yml!"));
                return true;
            }
            openLootEditor(player, rarity);

        } else if (args[0].equalsIgnoreCase("addpoint")) {
            Location loc = player.getLocation().getBlock().getLocation();
            String serialized = loc.getWorld().getName() + "," + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ();
            List<String> list = getConfig().getStringList("locations");
            list.add(serialized);
            getConfig().set("locations", list);
            saveConfig();
            player.sendMessage(color("&aТочка спавна добавлена: &e" + serialized));

        } else if (args[0].equalsIgnoreCase("settime")) {
            if (args.length < 2) {
                player.sendMessage(color("&cУкажи время в секундах! Например: &e/mshulker settime 300"));
                return true;
            }
            try {
                long seconds = Long.parseLong(args[1]);
                if (seconds < 5) {
                    player.sendMessage(color("&cМинимальное время — 5 секунд!"));
                    return true;
                }
                getConfig().set("spawn-interval", seconds);
                saveConfig();
                startSpawnTask();
                player.sendMessage(color("&aИнтервал спавна шалкеров изменён на &e" + seconds + " сек."));
            } catch (NumberFormatException e) {
                player.sendMessage(color("&cУкажи корректное число секунд! Например: &e/mshulker settime 300"));
            }

        } else if (args[0].equalsIgnoreCase("forcespawn")) {
            if (args.length >= 2 && getConfig().contains("types." + args[1].toLowerCase())) {
                spawnSpecificShulker(player.getLocation().getBlock().getLocation(), args[1].toLowerCase());
            } else {
                spawnRandomShulker();
            }
            player.sendMessage(color("&aШалкер заспавнен!"));

        } else if (args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            setupLootFile();
            startSpawnTask();
            long sec = getConfig().getLong("spawn-interval", 300);
            player.sendMessage(color("&aКонфиги перезагружены! Новый интервал спавна: &e" + sec + " сек."));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String... args) {
        if (args.length == 1) {
            return Arrays.asList("edit", "addpoint", "settime", "forcespawn", "reload");
        }
        if (args.length == 2) {
            if (args[0].equalsIgnoreCase("edit") || args[0].equalsIgnoreCase("forcespawn")) {
                ConfigurationSection sec = getConfig().getConfigurationSection("types");
                if (sec != null) return new ArrayList<>(sec.getKeys(false));
            }
            if (args[0].equalsIgnoreCase("settime")) {
                return Arrays.asList("60", "300", "600", "1800", "3600");
            }
        }
        return Collections.emptyList();
    }

    private Location parseLocation(String s) {
        String[] parts = s.split(",");
        if (parts.length != 4) return null;
        World w = Bukkit.getWorld(parts[0]);
        if (w == null) return null;
        try {
            return new Location(w, Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Component color(String text) {
        Pattern hexPattern = Pattern.compile("&#([A-Fa-f0-9]{6})");
        Matcher matcher = hexPattern.matcher(text);
        StringBuilder buffer = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(buffer, "&x&" + matcher.group(1).charAt(0) + "&" + matcher.group(1).charAt(1)
                    + "&" + matcher.group(1).charAt(2) + "&" + matcher.group(1).charAt(3)
                    + "&" + matcher.group(1).charAt(4) + "&" + matcher.group(1).charAt(5));
        }
        matcher.appendTail(buffer);
        return LegacyComponentSerializer.legacyAmpersand().deserialize(buffer.toString());
    }
}
