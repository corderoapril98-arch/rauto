package dev.rtotem;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class RTotem extends JavaPlugin implements Listener {

    private final Set<UUID> frozen = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> popTick = new HashMap<>();
    private final Map<UUID, Deque<Long>> flagTimes = new HashMap<>();
    private final HttpClient http = HttpClient.newHttpClient();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("rTotem enabled.");
    }

    // ------------------------------------------------------------------
    // Detection
    // ------------------------------------------------------------------

    /** Record the tick a player popped a totem. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPop(EntityResurrectEvent e) {
        if (e.getEntity() instanceof Player p) {
            popTick.put(p.getUniqueId(), Bukkit.getCurrentTick());
        }
    }

    /** F key (swap hands) */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent e) {
        if (isTotem(e.getOffHandItem())) check(e.getPlayer());
    }

    /** Inventory clicks that put a totem in the offhand slot. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (frozen.contains(p.getUniqueId())) {
            e.setCancelled(true);
            return;
        }

        boolean hit = false;
        // Hover + F key on any slot
        if (e.getClick() == ClickType.SWAP_OFFHAND && isTotem(e.getCurrentItem())) hit = true;
        // Click directly on the offhand slot (40) holding a totem on the cursor
        if (e.getClickedInventory() instanceof PlayerInventory && e.getSlot() == 40
                && isTotem(e.getCursor())) hit = true;
        // Number key pressed on offhand slot with totem in that hotbar slot
        if (e.getClickedInventory() instanceof PlayerInventory && e.getSlot() == 40
                && e.getClick() == ClickType.NUMBER_KEY && e.getHotbarButton() >= 0
                && isTotem(p.getInventory().getItem(e.getHotbarButton()))) hit = true;

        if (hit) check(p);
    }

    private boolean isTotem(ItemStack item) {
        return item != null && item.getType() == Material.TOTEM_OF_UNDYING;
    }

    private void check(Player p) {
        if (p.hasPermission("rtotem.bypass") || frozen.contains(p.getUniqueId())) return;
        Integer popped = popTick.get(p.getUniqueId());
        if (popped == null) return;

        int delta = Bukkit.getCurrentTick() - popped;
        int max = getConfig().getInt("detection.max-ticks", 3);
        if (delta < 0 || delta > max) return;

        popTick.remove(p.getUniqueId());

        // Count flags inside the time window
        long now = System.currentTimeMillis();
        long window = getConfig().getLong("detection.window-seconds", 60) * 1000L;
        Deque<Long> times = flagTimes.computeIfAbsent(p.getUniqueId(), k -> new ArrayDeque<>());
        times.addLast(now);
        while (!times.isEmpty() && now - times.peekFirst() > window) times.pollFirst();

        int required = getConfig().getInt("detection.flags-required", 2);
        if (times.size() >= required) {
            int flags = times.size();
            times.clear();
            punish(p, delta, flags);
        }
    }

    // ------------------------------------------------------------------
    // Freeze / punish
    // ------------------------------------------------------------------

    private void punish(Player p, int ticks, int flags) {
        freeze(p);

        String name = p.getName();
        FileConfiguration c = getConfig();

        if (c.getBoolean("announce.broadcast", true)) {
            Bukkit.broadcastMessage(msg("broadcast").replace("%player%", name));
        }

        String alert = msg("staff-alert")
                .replace("%player%", name)
                .replace("%ticks%", String.valueOf(ticks))
                .replace("%flags%", String.valueOf(flags));
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("rtotem.alerts")) staff.sendMessage(alert);
        }
        getLogger().info(ChatColor.stripColor(alert));

        sendWebhook("**" + name + "** re-equipped a totem in " + ticks + " ticks (flags: " + flags
                + ") and was frozen. Join **" + c.getString("discord.vc-name", "VC1") + "** for SS.");
    }

    public void freeze(Player p) {
        frozen.add(p.getUniqueId());
        FileConfiguration c = getConfig();

        String eff = c.getString("freeze.effect", "BLINDNESS").toUpperCase();
        PotionEffectType type = switch (eff) {
            case "DARKNESS" -> PotionEffectType.DARKNESS;
            case "BLINDNESS" -> PotionEffectType.BLINDNESS;
            default -> null;
        };
        if (type != null) {
            p.addPotionEffect(new PotionEffect(type, Integer.MAX_VALUE, 0, false, false, false));
        }

        String vc = c.getString("discord.vc-name", "VC1");
        String invite = c.getString("discord.invite", "");
        p.sendTitle(msgRaw("frozen-title"), msgRaw("frozen-subtitle").replace("%vc%", vc), 5, 100, 20);
        p.sendMessage(msg("frozen-chat").replace("%vc%", vc).replace("%invite%", invite));

        int mins = c.getInt("freeze.auto-unfreeze-minutes", 0);
        if (mins > 0) {
            UUID id = p.getUniqueId();
            Bukkit.getScheduler().runTaskLater(this, () -> {
                Player t = Bukkit.getPlayer(id);
                if (t != null && frozen.contains(id)) unfreeze(t);
            }, mins * 60L * 20L);
        }
    }

    public void unfreeze(Player p) {
        frozen.remove(p.getUniqueId());
        p.removePotionEffect(PotionEffectType.BLINDNESS);
        p.removePotionEffect(PotionEffectType.DARKNESS);
        p.sendMessage(msg("unfrozen"));
    }

    // ------------------------------------------------------------------
    // Quit while frozen -> auto /report
    // ------------------------------------------------------------------

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        popTick.remove(p.getUniqueId());
        flagTimes.remove(p.getUniqueId());

        if (!frozen.remove(p.getUniqueId())) return;

        String name = p.getName();
        List<String> cmds = getConfig().getStringList("on-quit.commands");
        for (String cmd : cmds) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("%player%", name));
        }

        String alert = msg("quit-alert").replace("%player%", name);
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("rtotem.alerts")) staff.sendMessage(alert);
        }
        sendWebhook("**" + name + "** left while frozen for SS - auto reported.");
    }

    // ------------------------------------------------------------------
    // Freeze enforcement
    // ------------------------------------------------------------------

    private boolean isFrozen(Player p) {
        return frozen.contains(p.getUniqueId());
    }

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!isFrozen(e.getPlayer())) return;
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to == null) return;
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
            // Allow looking around, block position changes
            e.setTo(new Location(from.getWorld(), from.getX(), from.getY(), from.getZ(),
                    to.getYaw(), to.getPitch()));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent e) {
        if (isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent e) {
        if (isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDamaged(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && isFrozen(p)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p && isFrozen(p)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        if (!isFrozen(p) || p.hasPermission("rtotem.admin")) return;
        e.setCancelled(true);
        p.sendMessage(msg("frozen-chat")
                .replace("%vc%", getConfig().getString("discord.vc-name", "VC1"))
                .replace("%invite%", getConfig().getString("discord.invite", "")));
    }

    // ------------------------------------------------------------------
    // /rtotem command
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (!s.hasPermission("rtotem.admin")) {
            s.sendMessage(msg("no-permission"));
            return true;
        }
        if (a.length == 0) {
            s.sendMessage(msg("").trim() + ChatColor.GRAY + "/rtotem <reload|freeze|unfreeze> [player]");
            return true;
        }
        switch (a[0].toLowerCase()) {
            case "reload" -> {
                reloadConfig();
                s.sendMessage(msg("reloaded"));
            }
            case "freeze", "unfreeze" -> {
                if (a.length < 2) {
                    s.sendMessage(ChatColor.RED + "Usage: /rtotem " + a[0] + " <player>");
                    return true;
                }
                Player t = Bukkit.getPlayerExact(a[1]);
                if (t == null) {
                    s.sendMessage(msg("not-found"));
                    return true;
                }
                if (a[0].equalsIgnoreCase("freeze")) freeze(t);
                else unfreeze(t);
                s.sendMessage(ChatColor.GREEN + "Done: " + a[0] + " " + t.getName());
            }
            default -> s.sendMessage(ChatColor.RED + "Unknown subcommand.");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String alias, String[] a) {
        if (a.length == 1) return List.of("reload", "freeze", "unfreeze");
        return null; // default: online player names
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private String msgRaw(String key) {
        return ChatColor.translateAlternateColorCodes('&', getConfig().getString("messages." + key, ""));
    }

    private String msg(String key) {
        return ChatColor.translateAlternateColorCodes('&', getConfig().getString("messages.prefix", ""))
                + msgRaw(key);
    }

    private void sendWebhook(String content) {
        String url = getConfig().getString("discord.webhook-url", "");
        if (url == null || url.isBlank()) return;
        String json = "{\"content\":\"" + content.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build();
                http.send(req, HttpResponse.BodyHandlers.discarding());
            } catch (Exception ex) {
                getLogger().warning("Webhook failed: " + ex.getMessage());
            }
        });
    }
}
