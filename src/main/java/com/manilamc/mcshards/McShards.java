package com.manilamc.mcshards;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.regions.RegionContainer;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class McShards extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private final Map<UUID, Double> balances = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastActivity = new ConcurrentHashMap<>();
    private final Set<UUID> insideAfk = ConcurrentHashMap.newKeySet();
    private final Set<UUID> rewardedAfk = ConcurrentHashMap.newKeySet();
    private File dataFile;
    private YamlConfiguration data;
    private NamespacedKey shopKey;
    private final Map<UUID, ShopDraft> pendingShopEntries = new ConcurrentHashMap<>();
    private final Map<UUID, String> pendingSlotEdits = new ConcurrentHashMap<>();
    private static final String PLACEMENT_TITLE = "§8Choose Shop Slot: ";
    private record ShopDraft(String id, Material material, double price, String command) {}

    @Override public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "balances.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
        shopKey = new NamespacedKey(this, "shop_entry");
        loadBalances();
        Objects.requireNonNull(getCommand("shards")).setExecutor(this);
        Objects.requireNonNull(getCommand("shards")).setTabCompleter(this);
        getServer().getPluginManager().registerEvents(this, this);
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) new ShardsExpansion().register();
        long interval = Math.max(1, getConfig().getLong("settings.save-interval-seconds", 60));
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::saveBalances, interval * 20, interval * 20);
        Bukkit.getScheduler().runTaskTimer(this, this::tickAfk, 20L, 20L);
        getLogger().info("McShards enabled.");
    }

    @Override public void onDisable() { saveBalances(); }

    private void loadBalances() {
        ConfigurationSection section = data.getConfigurationSection("balances");
        if (section == null) return;
        for (String key : section.getKeys(false)) try {
            balances.put(UUID.fromString(key), Math.max(0, section.getDouble(key)));
        } catch (IllegalArgumentException ignored) { getLogger().warning("Ignoring invalid balance UUID: " + key); }
    }

    private synchronized void saveBalances() {
        YamlConfiguration out = new YamlConfiguration();
        balances.forEach((uuid, amount) -> out.set("balances." + uuid, amount));
        try { out.save(dataFile); } catch (IOException ex) { getLogger().severe("Could not save balances: " + ex.getMessage()); }
    }

    public double getBalance(UUID uuid) { return balances.getOrDefault(uuid, getConfig().getDouble("settings.starting-balance", 0)); }
    private void setBalance(UUID uuid, double amount) { balances.put(uuid, Math.max(0, amount)); }
    private void addBalance(UUID uuid, double amount) { setBalance(uuid, getBalance(uuid) + amount); }
    private boolean takeBalance(UUID uuid, double amount) {
        if (amount < 0 || getBalance(uuid) < amount) return false;
        setBalance(uuid, getBalance(uuid) - amount); return true;
    }

    private String color(String text) { return ChatColor.translateAlternateColorCodes('&', text == null ? "" : text); }
    private String msg(String path) { return color(getConfig().getString("settings.messages.prefix", "") + getConfig().getString("settings.messages." + path, "")); }
    private void send(Player player, String path) { player.sendMessage(msg(path)); }
    private String format(double n) { return n == Math.floor(n) ? String.format(Locale.US, "%.0f", n) : String.format(Locale.US, "%.2f", n); }
    private boolean admin(CommandSender sender) {
        if (sender.hasPermission("mcshards.admin")) return true;
        sender.sendMessage(msg("no-permission")); return false;
    }
    private double parseAmount(String input) {
        try { double n = Double.parseDouble(input); return Double.isFinite(n) && n > 0 ? n : -1; }
        catch (NumberFormatException ex) { return -1; }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) { help(sender); return true; }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("reload")) {
            if (!admin(sender)) return true;
            reloadConfig(); sender.sendMessage(msg("reload")); return true;
        }
        if (sub.equals("balance") || sub.equals("bal")) {
            Player target = args.length > 1 && sender.hasPermission("mcshards.admin") ? Bukkit.getPlayerExact(args[1]) : (sender instanceof Player p ? p : null);
            if (target == null) { sender.sendMessage(msg("player-not-found")); return true; }
            sender.sendMessage(color(getConfig().getString("settings.messages.prefix", "") + getConfig().getString("settings.messages.balance", "").replace("%amount%", format(getBalance(target.getUniqueId())))));
            return true;
        }
        if (sub.equals("shop")) {
            if (args.length >= 2 && args[1].equalsIgnoreCase("add")) { shopAdd(sender, args); return true; }
            if (args.length >= 2 && args[1].equalsIgnoreCase("remove")) { shopRemove(sender, args); return true; }
            if (args.length >= 2 && args[1].equalsIgnoreCase("edit")) { shopEdit(sender, args); return true; }
            if (!(sender instanceof Player p)) { sender.sendMessage("Players only."); return true; }
            openShop(p); return true;
        }
        if (sub.equals("afk")) {
            if (!admin(sender)) return true;
            if (args.length == 3 && args[1].equalsIgnoreCase("setregion")) {
                getConfig().set("afk.region", args[2]); saveConfig();
                sender.sendMessage(color("&aAFK WorldGuard region set to &f" + args[2])); return true;
            }
            sender.sendMessage(color("&cUsage: /shards afk setregion <region-id>")); return true;
        }
        if (sub.equals("give") || sub.equals("take") || sub.equals("set")) {
            if (!admin(sender)) return true;
            if (args.length != 3) { sender.sendMessage(color("&cUsage: /shards " + sub + " <player> <amount>")); return true; }
            Player target = Bukkit.getPlayerExact(args[1]);
            double amount = parseAmount(args[2]);
            if (target == null) { sender.sendMessage(msg("player-not-found")); return true; }
            if (amount < 0) { sender.sendMessage(msg("invalid-amount")); return true; }
            if (sub.equals("give")) {
                addBalance(target.getUniqueId(), amount);
                target.sendMessage(color(getConfig().getString("settings.messages.prefix", "") + getConfig().getString("settings.messages.received", "").replace("%amount%", format(amount))));
                sender.sendMessage(color(getConfig().getString("settings.messages.prefix", "") + getConfig().getString("settings.messages.given", "").replace("%amount%", format(amount)).replace("%player%", target.getName())));
            } else if (sub.equals("take")) {
                if (!takeBalance(target.getUniqueId(), amount)) { sender.sendMessage(msg("insufficient")); return true; }
                sender.sendMessage(color(getConfig().getString("settings.messages.prefix", "") + getConfig().getString("settings.messages.taken", "").replace("%amount%", format(amount)).replace("%player%", target.getName())));
            } else {
                setBalance(target.getUniqueId(), amount);
                sender.sendMessage(color(getConfig().getString("settings.messages.prefix", "") + getConfig().getString("settings.messages.set", "").replace("%amount%", format(amount)).replace("%player%", target.getName())));
            }
            return true;
        }
        help(sender); return true;
    }

    private void help(CommandSender s) {
        s.sendMessage(color("&b&lMcShards &7Commands"));
        s.sendMessage(color("&f/shards balance [player] &7- View a balance"));
        s.sendMessage(color("&f/shards shop &7- Open the shards shop"));
        if (s.hasPermission("mcshards.admin")) {
            s.sendMessage(color("&f/shards give|take|set <player> <amount>"));
            s.sendMessage(color("&f/shards shop add <id> <material> <price> <command...>"));
            s.sendMessage(color("&f/shards shop remove <id>"));
            s.sendMessage(color("&f/shards shop edit <id> &7- Move an item to another slot"));
            s.sendMessage(color("&f/shards afk setregion <region-id>"));
            s.sendMessage(color("&f/shards reload"));
        }
    }

    private void shopAdd(CommandSender sender, String[] a) {
        if (!admin(sender)) return;
        if (a.length < 6) { sender.sendMessage(color("&cUsage: /shards shop add <id> <material> <price> <command...>")); return; }
        if (!(sender instanceof Player player)) { sender.sendMessage(color("&cRun this command in-game so you can choose a shop slot.")); return; }
        String id = a[2].toLowerCase(Locale.ROOT);
        if (getConfig().contains("shop.entries." + id)) { sender.sendMessage(color("&cThat shop entry ID already exists. Remove it first or use another ID.")); return; }
        Material material = Material.matchMaterial(a[3]);
        double price = parseAmount(a[4]);
        if (material == null || price < 0) { sender.sendMessage(msg("invalid-amount")); return; }
        String command = String.join(" ", Arrays.copyOfRange(a, 5, a.length));
        pendingShopEntries.put(player.getUniqueId(), new ShopDraft(id, material, price, command));
        int rows = Math.max(1, Math.min(6, getConfig().getInt("shop.rows", 3)));
        Inventory inv = Bukkit.createInventory(null, rows * 9, PLACEMENT_TITLE + id);
        ConfigurationSection entries = getConfig().getConfigurationSection("shop.entries");
        if (entries != null) for (String existingId : entries.getKeys(false)) {
            ConfigurationSection e = entries.getConfigurationSection(existingId);
            if (e == null) continue;
            Material existingMaterial = Material.matchMaterial(e.getString("material", "STONE"));
            if (existingMaterial == null || existingMaterial.isAir()) existingMaterial = Material.STONE;
            ItemStack existingItem = new ItemStack(existingMaterial, Math.max(1, Math.min(64, e.getInt("amount", 1))));
            ItemMeta meta = existingItem.getItemMeta();
            meta.setDisplayName(color(e.getString("name", existingId)));
            List<String> lore = new ArrayList<>();
            for (String line : e.getStringList("lore")) lore.add(color(line));
            lore.add(color("&7Cost: &b" + format(e.getDouble("price")) + " ✦"));
            meta.setLore(lore);
            existingItem.setItemMeta(meta);
            int slot = e.getInt("slot", -1);
            if (slot >= 0 && slot < inv.getSize()) inv.setItem(slot, existingItem);
        }
        player.sendMessage(color("&eChoose an empty slot in the shop menu for &f" + id + "&e. Click an occupied slot to cancel."));
        player.openInventory(inv);
    }

    private void shopEdit(CommandSender sender, String[] a) {
        if (!admin(sender)) return;
        if (a.length != 3) { sender.sendMessage(color("&cUsage: /shards shop edit <id>")); return; }
        if (!(sender instanceof Player player)) { sender.sendMessage(color("&cRun this command in-game.")); return; }
        String id = a[2].toLowerCase(Locale.ROOT);
        if (!getConfig().contains("shop.entries." + id)) {
            sender.sendMessage(color("&cThat shop entry does not exist."));
            return;
        }
        pendingSlotEdits.put(player.getUniqueId(), null);
        pendingSlotEdits.put(player.getUniqueId(), "");
        player.sendMessage(color("&eClick the shop item you want to move, then click an empty slot."));
        openShop(player);
    }

    private void shopRemove(CommandSender sender, String[] a) {
        if (!admin(sender)) return;
        if (a.length != 3) { sender.sendMessage(color("&cUsage: /shards shop remove <id>")); return; }
        if (!getConfig().contains("shop.entries." + a[2])) { sender.sendMessage(color("&cThat shop entry does not exist.")); return; }
        getConfig().set("shop.entries." + a[2], null); saveConfig();
        sender.sendMessage(color("&aRemoved shop entry &f" + a[2] + "&a."));
    }

    private void openShop(Player player) {
        int rows = Math.max(1, Math.min(6, getConfig().getInt("shop.rows", 3)));
        Inventory inv = Bukkit.createInventory(null, rows * 9, color(getConfig().getString("shop.title", "&8Shards Shop")));
        ConfigurationSection entries = getConfig().getConfigurationSection("shop.entries");
        if (entries != null) for (String id : entries.getKeys(false)) {
            ConfigurationSection e = entries.getConfigurationSection(id); if (e == null) continue;
            Material mat = Material.matchMaterial(e.getString("material", "STONE"));
            if (mat == null || mat.isAir()) mat = Material.STONE;
            ItemStack item = new ItemStack(mat, Math.max(1, Math.min(64, e.getInt("amount", 1))));
            ItemMeta meta = item.getItemMeta();
            meta.setDisplayName(color(e.getString("name", id)));
            List<String> lore = new ArrayList<>();
            for (String line : e.getStringList("lore")) lore.add(color(line));
            lore.add(color("&7Cost: &b" + format(e.getDouble("price")) + " ✦"));
            meta.setLore(lore); meta.getPersistentDataContainer().set(shopKey, PersistentDataType.STRING, id);
            item.setItemMeta(meta);
            int slot = e.getInt("slot", 0); if (slot >= 0 && slot < inv.getSize()) inv.setItem(slot, item);
        }
        player.openInventory(inv);
    }

    @EventHandler public void onShopClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        String title = event.getView().getTitle();
        if (title.startsWith(PLACEMENT_TITLE)) {
            event.setCancelled(true);
            if (event.getClickedInventory() != event.getView().getTopInventory()) return;
            ShopDraft draft = pendingShopEntries.get(player.getUniqueId());
            if (draft == null) { player.closeInventory(); return; }
            int slot = event.getSlot();
            if (event.getCurrentItem() != null) {
                player.sendMessage(color("&cThat slot is occupied. Choose an empty slot, or close the menu to cancel."));
                return;
            }
            String path = "shop.entries." + draft.id();
            getConfig().set(path + ".slot", slot);
            getConfig().set(path + ".material", draft.material().name());
            getConfig().set(path + ".amount", 1);
            getConfig().set(path + ".name", "&b" + draft.id());
            getConfig().set(path + ".lore", List.of("&7Price: &b" + format(draft.price()) + " shards"));
            getConfig().set(path + ".price", draft.price());
            getConfig().set(path + ".commands", List.of(draft.command()));
            saveConfig();
            pendingShopEntries.remove(player.getUniqueId());
            player.closeInventory();
            player.sendMessage(color("&aAdded shop item &f" + draft.id() + " &ato slot &f" + slot + "&a."));
            return;
        }
        if (!title.equals(color(getConfig().getString("shop.title", "&8Shards Shop")))) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        UUID playerId = player.getUniqueId();
        if (pendingSlotEdits.containsKey(playerId)) {
            ItemStack clicked = event.getCurrentItem();
            String clickedId = clicked != null && clicked.hasItemMeta()
                    ? clicked.getItemMeta().getPersistentDataContainer().get(shopKey, PersistentDataType.STRING)
                    : null;
            if (clickedId != null) {
                pendingSlotEdits.put(playerId, clickedId);
                player.sendMessage(color("&eSelected &f" + clickedId + "&e. Now click an empty slot."));
                return;
            }
            String selectedId = pendingSlotEdits.get(playerId);
            if (selectedId == null || selectedId.isEmpty()) {
                player.sendMessage(color("&cClick the shop item you want to move first."));
                return;
            }
            if (clicked != null) {
                player.sendMessage(color("&cThat slot is occupied. Choose an empty slot."));
                return;
            }
            getConfig().set("shop.entries." + selectedId + ".slot", event.getSlot());
            saveConfig();
            pendingSlotEdits.remove(playerId);
            player.sendMessage(color("&aMoved &f" + selectedId + " &ato slot &f" + event.getSlot() + "&a."));
            openShop(player);
            return;
        }
        ItemStack item = event.getCurrentItem(); if (item == null || !item.hasItemMeta()) return;
        String id = item.getItemMeta().getPersistentDataContainer().get(shopKey, PersistentDataType.STRING);
        if (id == null) return;
        ConfigurationSection e = getConfig().getConfigurationSection("shop.entries." + id); if (e == null) return;
        double price = e.getDouble("price");
        if (!takeBalance(player.getUniqueId(), price)) { send(player, "insufficient"); return; }
        for (String raw : e.getStringList("commands")) {
            String cmd = raw.replace("%player%", player.getName()).replace("%uuid%", player.getUniqueId().toString());
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.startsWith("/") ? cmd.substring(1) : cmd);
        }
        player.sendMessage(color(getConfig().getString("settings.messages.prefix", "") + getConfig().getString("settings.messages.purchase", "").replace("%item%", ChatColor.stripColor(item.getItemMeta().getDisplayName())).replace("%price%", format(price))));
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        balances.putIfAbsent(e.getPlayer().getUniqueId(), getConfig().getDouble("settings.starting-balance", 0));
        lastActivity.put(e.getPlayer().getUniqueId(), System.currentTimeMillis());
    }
    @EventHandler public void onQuit(PlayerQuitEvent e) {
        insideAfk.remove(e.getPlayer().getUniqueId()); rewardedAfk.remove(e.getPlayer().getUniqueId());
        pendingShopEntries.remove(e.getPlayer().getUniqueId());
        pendingSlotEdits.remove(e.getPlayer().getUniqueId());
        lastActivity.remove(e.getPlayer().getUniqueId());
    }
    @EventHandler public void onMove(PlayerMoveEvent e) {
        if (e.getTo() == null) return;
        if (e.getFrom().getBlockX() != e.getTo().getBlockX() || e.getFrom().getBlockY() != e.getTo().getBlockY() || e.getFrom().getBlockZ() != e.getTo().getBlockZ()) {
            lastActivity.put(e.getPlayer().getUniqueId(), System.currentTimeMillis());
            rewardedAfk.remove(e.getPlayer().getUniqueId());
        }
    }
    @EventHandler public void onInteract(PlayerInteractEvent e) { markActive(e.getPlayer()); }
    @EventHandler public void onChat(AsyncPlayerChatEvent e) { markActive(e.getPlayer()); }
    private void markActive(Player p) { lastActivity.put(p.getUniqueId(), System.currentTimeMillis()); rewardedAfk.remove(p.getUniqueId()); }

    private boolean inAfkRegion(Player p) {
        if (!getConfig().getBoolean("afk.enabled", true) || !Bukkit.getPluginManager().isPluginEnabled("WorldGuard")) return false;
        try {
            RegionContainer container = WorldGuard.getInstance().getPlatform().getRegionContainer();
            String wanted = getConfig().getString("afk.region", "shards_afk");
            return container.createQuery().getApplicableRegions(BukkitAdapter.adapt(p.getLocation())).getRegions()
                    .stream().anyMatch(region -> region.getId().equalsIgnoreCase(wanted));
        } catch (Exception ex) { return false; }
    }

    private void tickAfk() {
        if (!getConfig().getBoolean("afk.enabled", true)) return;
        long now = System.currentTimeMillis();
        long idleMs = Math.max(1, getConfig().getLong("afk.inactivity-seconds", 60)) * 1000L;
        long intervalMs = Math.max(1, getConfig().getLong("afk.reward-interval-seconds", 300)) * 1000L;
        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID id = p.getUniqueId();
            boolean in = inAfkRegion(p);
            if (in && insideAfk.add(id)) p.sendMessage(color(getConfig().getString("afk.messages.entered", "")));
            if (!in && insideAfk.remove(id)) {
                rewardedAfk.remove(id);
                p.sendMessage(color(getConfig().getString("afk.messages.left", "")));
            }
            if (!in || now - lastActivity.getOrDefault(id, now) < idleMs) continue;
            long last = rewardedAfk.contains(id) ? lastActivity.getOrDefault(id, now) : 0;
            // The first reward is granted after the configured inactivity period; subsequent rewards use the interval.
            Long lastReward = rewardTimes.get(id);
            if (lastReward == null || now - lastReward >= intervalMs) {
                double amount = getConfig().getDouble("afk.reward-amount", 5);
                addBalance(id, amount); rewardTimes.put(id, now); rewardedAfk.add(id);
                String bar = color(getConfig().getString("afk.actionbar", "&b+%amount% ✦").replace("%amount%", format(amount)));
                p.sendActionBar(bar);
                p.sendMessage(color(getConfig().getString("afk.messages.reward", "&aYou earned %amount% shards.").replace("%amount%", format(amount))));
            }
        }
    }
    private final Map<UUID, Long> rewardTimes = new ConcurrentHashMap<>();

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] a) {
        if (a.length == 1) return partial(List.of("balance", "shop", "help", "give", "take", "set", "afk", "reload"), a[0]);
        if (a.length == 2 && a[0].equalsIgnoreCase("shop")) return partial(List.of("add", "remove", "edit"), a[1]);
        if (a.length == 3 && a[0].equalsIgnoreCase("shop") && (a[1].equalsIgnoreCase("remove") || a[1].equalsIgnoreCase("edit"))) return partial(Objects.requireNonNull(getConfig().getConfigurationSection("shop.entries")).getKeys(false).stream().toList(), a[2]);
        if (a.length == 2 && a[0].equalsIgnoreCase("afk")) return partial(List.of("setregion"), a[1]);
        if (a.length == 3 && a[0].equalsIgnoreCase("shop") && a[1].equalsIgnoreCase("add")) return partial(Arrays.stream(Material.values()).filter(Material::isItem).map(m -> m.name().toLowerCase(Locale.ROOT)).toList(), a[2]);
        if ((a[0].equalsIgnoreCase("give") || a[0].equalsIgnoreCase("take") || a[0].equalsIgnoreCase("set") || a[0].equalsIgnoreCase("balance")) && a.length == 2)
            return partial(Bukkit.getOnlinePlayers().stream().map(Player::getName).toList(), a[1]);
        return Collections.emptyList();
    }
    private List<String> partial(List<String> options, String token) { return options.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith(token.toLowerCase(Locale.ROOT))).toList(); }

    private final class ShardsExpansion extends PlaceholderExpansion {
        @Override public String getIdentifier() { return "mcshards"; }
        @Override public String getAuthor() { return "ManilaMC"; }
        @Override public String getVersion() { return getPlugin(McShards.class).getDescription().getVersion(); }
        @Override public boolean persist() { return true; }
        @Override public String onRequest(org.bukkit.OfflinePlayer player, String params) {
            if (player == null) return "";
            if (params.equalsIgnoreCase("balance") || params.equalsIgnoreCase("shards")) return format(getBalance(player.getUniqueId()));
            if (params.equalsIgnoreCase("balance_formatted")) return format(getBalance(player.getUniqueId())) + " ✦";
            return null;
        }
    }
}