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
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MagmaShulkers extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private final Map<Location, ActiveShulker> activeShulkers = new HashMap<>();
    private final Map<UUID, String> editingRarity = new HashMap<>();
    private final Map<UUID, Integer> editingSlot = new HashMap<>();
    private final Random random = new Random();

    private File lootFile;
    private FileConfiguration lootConfig;
    private NamespacedKey chanceKey;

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

        long interval = getConfig().getLong("spawn-interval", 300) * 20L;
        new BukkitRunnable() {
            @Override
            public void run() {
                spawnRandomShulker();
            }
        }.runTaskTimer(this, interval, interval);

        new BukkitRunnable() {
            @Override
            public void run() {
                long despawnSec = getConfig().getLong("despawn-time", 600);
                if (despawnSec <= 0) return;

                long now = System.currentTimeMillis();
                Iterator<Map.Entry<Location, ActiveShulker>> it = activeShulkers.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<Location, ActiveShulker> entry = it.next();
                    if ((now - entry.getValue().spawnTime) / 1000L >= despawnSec) {
                        entry.getKey().getBlock().setType(Material.AIR);
                        if (entry.getValue().hologram != null) entry.getValue().hologram.remove();

                        String msg = getConfig().getString("messages.despawn", "")
                                .replace("%name%", entry.getValue().displayName);
                        if (!msg.isEmpty()) Bukkit.broadcast(color(msg));
                        it.remove();
                    }
                }
            }
        }.runTaskTimer(this, 200L, 200L);
    }

    @Override
    public void onDisable() {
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

        String msg = getConfig().getString("messages.spawn", "")
                .replace("%name%", name)
                .replace("%x%", String.valueOf(spawnLoc.getBlockX()))
                .replace("%y%", String.valueOf(spawnLoc.getBlockY()))
                .replace("%z%", String.valueOf(spawnLoc.getBlockZ()));
        if (!msg.isEmpty()) {
            Bukkit.broadcast(color(msg));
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

        event.setCancelled(true);
        if (event.getAction() != Action.LEFT_CLICK_BLOCK) return;

        Player player = event.getPlayer();
        ActiveShulker active = activeShulkers.get(loc);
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

            String msg = getConfig().getString("messages.opened", "")
                    .replace("%player%", player.getName())
                    .replace("%name%", active.displayName);
            if (!msg.isEmpty()) {
                Bukkit.broadcast(color(msg));
            }
        }
    }

    @EventHandler
    public void onBreak(BlockBreakEvent event) {
        if (activeShulkers.containsKey(event.getBlock().getLocation())) {
            event.setCancelled(true);
        }
    }

    private boolean less(double a, double b) {
        return Double.compare(a, b) == -1;
    }

    private boolean lessOrEq(double a, double b) {
        return Double.compare(a, b) != 1;
    }

    private void dropLoot(Location loc, Player player, String typeKey) {
        var sec = getConfig().getConfigurationSection("types." + typeKey);
        if (sec == null) return;

        for (var cmdLine : sec.getStringList("commands")) {
            var split = Arrays.asList(cmdLine.split(";", 2));
            double chance = 100.0;
            var cmd = cmdLine;
            if (split.size() == 2) {
                try {
                    chance = Double.parseDouble(split.get(0));
                    cmd = split.get(1);
                } catch (NumberFormatException ignored) {}
            }
            if (lessOrEq(random.nextDouble() * 100.0, chance)) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("%player%", player.getName()));
            }
        }

        var lootSec = lootConfig.getConfigurationSection(typeKey);
        if (lootSec == null) return;

        var pool = new ArrayList();
        for (var slotKey : lootSec.getKeys(false)) {
            var item = lootSec.getItemStack(slotKey + ".item");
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
        var toDrop = new ArrayList();

        for (var obj : pool) {
            var entry = (LootEntry) obj;
            if (!less(toDrop.size(), targetCount)) break;
            if (lessOrEq(random.nextDouble() * 100.0, entry.chance)) {
                toDrop.add(entry.item);
            }
        }

        int safety = 0;
        while (less(toDrop.size(), Math.min(minDrops, pool.size())) && less(safety, 50)) {
            var fallback = (LootEntry) pool.get(random.nextInt(pool.size()));
            if (!toDrop.contains(fallback.item)) {
                toDrop.add(fallback.item);
            }
            safety++;
        }

        var dropCenter = loc.clone().add(0.5, 0.7, 0.5);
        for (var obj : toDrop) {
            var dropItem = (ItemStack) obj;
            var dropped = loc.getWorld().dropItem(dropCenter, dropItem);
            dropped.setVelocity(new Vector((random.nextDouble() - 0.5) * 0.35, 0.38, (random.nextDouble() - 0.5) * 0.35));
        }
    }

    private void openLootEditor(Player player, String typeKey) {
        var inv = Bukkit.createInventory(null, 54, color("&8Редактор лута: &#FF5500" + typeKey));
        var lootSec = lootConfig.getConfigurationSection(typeKey);

        if (lootSec != null) {
            for (var slotKey : lootSec.getKeys(false)) {
                int slot = Integer.parseInt(slotKey);
                if (!less(slot, 0) && less(slot, 45)) {
                    var item = lootSec.getItemStack(slotKey + ".item");
                    double chance = lootSec.getDouble(slotKey + ".chance", 50.0);
                    if (item != null) {
                        inv.setItem(slot, applyEditorDisplay(item.clone(), chance));
                    }
                }
            }
        }

        var glass = createGuiItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 45; less(i, 54); i++) inv.setItem(i, glass);

        inv.setItem(47, createGuiItem(Material.BOOK, "&#FF5500Как настраивать лут:",
                "&71. Перетащи любые предметы из инвентаря",
                "&7   в верхние 45 слотов.",
                "&72. Нажми &eШифт + ЛКМ &7по предмету,",
                "&7   чтобы открыть меню настройки шанса.",
                "&73. Закрой меню (ESC) — всё сохранится!"));

        inv.setItem(51, createGuiItem(Material.LIME_DYE, "&aСохранить и выйти"));

        editingRarity.put(player.getUniqueId(), typeKey);
        player.openInventory(inv);
    }

    private void openChanceEditor(Player player, String typeKey, int slot, ItemStack targetItem) {
        double currentChance = getChanceFromItem(targetItem);
        var inv = Bukkit.createInventory(null, 27, color("&8Шанс предмета: &e" + currentChance + "%"));

        inv.setItem(10, createGuiItem(Material.RED_CONCRETE, "&c-10%"));
        inv.setItem(11, createGuiItem(Material.RED_TERRACOTTA, "&c-1%"));
        inv.setItem(13, targetItem.clone());
        inv.setItem(15, createGuiItem(Material.LIME_TERRACOTTA, "&a+1%"));
        inv.setItem(16, createGuiItem(Material.LIME_CONCRETE, "&a+10%"));
        inv.setItem(22, createGuiItem(Material.ARROW, "&eВернуться к луту"));

        editingSlot.put(player.getUniqueId(), slot);
        player.openInventory(inv);
    }
      @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        var uuid = player.getUniqueId();
        if (!editingRarity.containsKey(uuid)) return;

        var typeKey = editingRarity.get(uuid);

        if (editingSlot.containsKey(uuid)) {
            event.setCancelled(true);
            int clickedSlot = event.getRawSlot();
            int targetSlot = editingSlot.get(uuid);
            var centerItem = event.getInventory().getItem(13);
            if (centerItem == null) return;

            double chance = getChanceFromItem(centerItem);

            if (clickedSlot == 10) chance = Math.max(1.0, chance - 10.0);
            else if (clickedSlot == 11) chance = Math.max(1.0, chance - 1.0);
            else if (clickedSlot == 15) chance = Math.min(100.0, chance + 1.0);
            else if (clickedSlot == 16) chance = Math.min(100.0, chance + 10.0);
            else if (clickedSlot == 22) {
                var clean = stripEditorDisplay(centerItem);
                lootConfig.set(typeKey + "." + targetSlot + ".item", clean);
                lootConfig.set(typeKey + "." + targetSlot + ".chance", chance);
                saveLootFile();

                editingSlot.remove(uuid);
                openLootEditor(player, typeKey);
                return;
            } else {
                return;
            }

            var updated = applyEditorDisplay(stripEditorDisplay(centerItem), chance);
            event.getInventory().setItem(13, updated);
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.2f);
            return;
        }

        int rawSlot = event.getRawSlot();
        if (!less(rawSlot, 45) && less(rawSlot, 54)) {
            event.setCancelled(true);
            if (rawSlot == 51) {
                player.closeInventory();
            }
            return;
        }

        if (!less(rawSlot, 0) && less(rawSlot, 45) && event.getClick() == ClickType.SHIFT_LEFT) {
            var clicked = event.getCurrentItem();
            if (clicked != null && clicked.getType() != Material.AIR) {
                event.setCancelled(true);
                saveEditorInventory(event.getInventory(), typeKey);
                openChanceEditor(player, typeKey, rawSlot, clicked);
            }
        }
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        var uuid = player.getUniqueId();

        if (editingSlot.containsKey(uuid)) return;

        if (editingRarity.containsKey(uuid)) {
            var typeKey = editingRarity.remove(uuid);
            saveEditorInventory(event.getInventory(), typeKey);
            player.sendMessage(color("&aЛут и шансы для редкости &#FF5500" + typeKey + " &aуспешно сохранены!"));
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1f);
        }
    }

    private void saveEditorInventory(Inventory inv, String typeKey) {
        lootConfig.set(typeKey, null);
        for (int i = 0; less(i, 45); i++) {
            var item = inv.getItem(i);
            if (item != null && item.getType() != Material.AIR) {
                double chance = getChanceFromItem(item);
                var cleanItem = stripEditorDisplay(item);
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
        var lore = meta.hasLore() && meta.lore() != null ? new ArrayList(meta.lore()) : new ArrayList();
        lore.add(color("&8&m-----------------------"));
        lore.add(color("&7Шанс выпадения: &e" + chance + "%"));
        lore.add(color("&eShift + ЛКМ &7— изменить шанс"));
        meta.lore(lore);
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack stripEditorDisplay(ItemStack item) {
        var copy = item.clone();
        var meta = copy.getItemMeta();
        if (meta == null) return copy;

        meta.getPersistentDataContainer().remove(chanceKey);
        if (meta.hasLore() && meta.lore() != null) {
            var lore = new ArrayList(meta.lore());
            if (!less(lore.size(), 3)) {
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
        var item = new ItemStack(mat);
        var meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(color(name));
            if (loreLines.length != 0) {
                var lore = new ArrayList();
                for (var line : loreLines) lore.add(color(line));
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
            player.sendMessage(color("&#FF5500/mshulker forcespawn [редкость] &7- заспавнить шалкер сейчас"));
            player.sendMessage(color("&#FF5500/mshulker reload &7- перезагрузить конфиг"));
            return true;
        }

        var argList = Arrays.asList(args);

        if (argList.get(0).equalsIgnoreCase("edit")) {
            if (less(argList.size(), 2)) {
                player.sendMessage(color("&cУкажи редкость! Например: /mshulker edit common"));
                return true;
            }
            var rarity = argList.get(1).toLowerCase();
            if (!getConfig().contains("types." + rarity)) {
                player.sendMessage(color("&cРедкость &e" + rarity + " &cне найдена в config.yml!"));
                return true;
            }
            openLootEditor(player, rarity);

        } else if (argList.get(0).equalsIgnoreCase("addpoint")) {
            var loc = player.getLocation().getBlock().getLocation();
            var serialized = loc.getWorld().getName() + "," + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ();
            var list = getConfig().getStringList("locations");
            list.add(serialized);
            getConfig().set("locations", list);
            saveConfig();
            player.sendMessage(color("&aТочка спавна добавлена: &e" + serialized));

        } else if (argList.get(0).equalsIgnoreCase("forcespawn")) {
            if (!less(argList.size(), 2) && getConfig().contains("types." + argList.get(1).toLowerCase())) {
                spawnSpecificShulker(player.getLocation().getBlock().getLocation(), argList.get(1).toLowerCase());
            } else {
                spawnRandomShulker();
            }
            player.sendMessage(color("&aШалкер заспавнен!"));

        } else if (argList.get(0).equalsIgnoreCase("reload")) {
            reloadConfig();
            setupLootFile();
            player.sendMessage(color("&aКонфиги перезагружены!"));
        }
        return true;
    }

    @Override
    public List onTabComplete(CommandSender sender, Command command, String alias, String... args) {
        var argList = Arrays.asList(args);
        if (argList.size() == 1) {
            return Arrays.asList("edit", "addpoint", "forcespawn", "reload");
        }
        if (argList.size() == 2 && (argList.get(0).equalsIgnoreCase("edit") || argList.get(0).equalsIgnoreCase("forcespawn"))) {
            var sec = getConfig().getConfigurationSection("types");
            if (sec != null) return new ArrayList(sec.getKeys(false));
        }
        return Collections.emptyList();
    }

    private Location parseLocation(String s) {
        var parts = Arrays.asList(s.split(","));
        if (parts.size() != 4) return null;
        var w = Bukkit.getWorld(parts.get(0));
        if (w == null) return null;
        return new Location(w, Integer.parseInt(parts.get(1)), Integer.parseInt(parts.get(2)), Integer.parseInt(parts.get(3)));
    }

    private Component color(String text) {
        var hexPattern = Pattern.compile("&#([A-Fa-f0-9]{6})");
        var matcher = hexPattern.matcher(text);
        var buffer = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(buffer, "&x&" + matcher.group(1).charAt(0) + "&" + matcher.group(1).charAt(1)
                    + "&" + matcher.group(1).charAt(2) + "&" + matcher.group(1).charAt(3)
                    + "&" + matcher.group(1).charAt(4) + "&" + matcher.group(1).charAt(5));
        }
        matcher.appendTail(buffer);
        return LegacyComponentSerializer.legacyAmpersand().deserialize(buffer.toString());
    }
              }
