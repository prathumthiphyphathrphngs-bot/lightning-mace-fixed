package th.lightningmace;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.configuration.file.YamlConfiguration;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;
import java.io.File;
import java.io.IOException;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scoreboard.Team;
import org.bukkit.util.Vector;

import java.util.*;

public class LightningMace extends JavaPlugin implements Listener {

    private NamespacedKey maceKey;
    private NamespacedKey killsKey;
    private Team glowTeam;

    private final Map<UUID, Integer> selected = new HashMap<>();
    private final Map<UUID, Long> cooldownUntil = new HashMap<>();
    private final Set<UUID> buffActive = new HashSet<>();
    private final Set<Item> glowingItems = new HashSet<>();
    private final Map<UUID, Long> noFallUntil = new HashMap<>();

    private NamespacedKey recipeKey;
    private File dataFile;
    private boolean crafted = false;
    private String craftedBy = "";

    // Post-craft ceremony: the Mace floats above the crafting table, then drops when time runs out
    private boolean pending = false;
    private long pendingEnd = 0;
    private Location pendingBase;      // crafting table block
    private int remainingSec = 0;
    private ItemDisplay floatDisplay;
    private BukkitTask floatTask;
    private BossBar bar;

    private static final PotionEffectType[] BUFFS = {
            PotionEffectType.SPEED, PotionEffectType.STRENGTH, PotionEffectType.JUMP_BOOST,
            PotionEffectType.WATER_BREATHING, PotionEffectType.FIRE_RESISTANCE
    };
    private static final int[] BUFF_LEVEL = {2, 1, 3, 0, 0};

    @Override
    public void onEnable() {
        saveDefaultConfig();
        maceKey = new NamespacedKey(this, "lightning_mace");
        killsKey = new NamespacedKey(this, "lm_kills");
        recipeKey = new NamespacedKey(this, "lightning_mace");
        loadData();

        Scoreboard_setup();
        registerRecipe();
        getServer().getPluginManager().registerEvents(this, this);
        if (pending) {
            if (System.currentTimeMillis() >= pendingEnd) finishCeremony();
            else startCeremony();
        }

        // Electric sparks around the dropped item + clean up items that no longer exist
        new BukkitRunnable() {
            @Override public void run() {
                Iterator<Item> it = glowingItems.iterator();
                while (it.hasNext()) {
                    Item item = it.next();
                    if (!item.isValid()) {
                        glowTeam.removeEntry(item.getUniqueId().toString());
                        it.remove();
                        continue;
                    }
                    item.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, item.getLocation().add(0, 0.3, 0),
                            2, 0.15, 0.15, 0.15, 0.02);
                }
            }
        }.runTaskTimer(this, 5, 5);
    }

    @Override
    public void onDisable() {
        for (Item item : glowingItems) glowTeam.removeEntry(item.getUniqueId().toString());
        glowingItems.clear();
        stopCeremonyVisuals();
        Bukkit.removeRecipe(recipeKey);
    }

    private void Scoreboard_setup() {
        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        glowTeam = sb.getTeam("lm_yellow");
        if (glowTeam == null) glowTeam = sb.registerNewTeam("lm_yellow");
        glowTeam.color(NamedTextColor.YELLOW);
    }

    // ---------- Item & Recipe ----------

    public ItemStack createMace() {
        ItemStack item = new ItemStack(Material.MACE);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Lightning Mace", NamedTextColor.YELLOW, TextDecoration.BOLD)
                .decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                Component.text("Shift + Right-click = Switch skill", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Right-click = Use skill", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
        meta.setEnchantmentGlintOverride(true);
        meta.setRarity(ItemRarity.EPIC);
        meta.getPersistentDataContainer().set(maceKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isLightningMace(ItemStack item) {
        if (item == null || item.getType() != Material.MACE || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(maceKey, PersistentDataType.BYTE);
    }

    private void registerRecipe() {
        NamespacedKey key = recipeKey;
        ShapedRecipe r = new ShapedRecipe(key, createMace());
        r.shape("ASN", "DMG", "BER");
        r.setIngredient('A', Material.GOLDEN_APPLE);
        r.setIngredient('S', Material.NETHER_STAR);
        r.setIngredient('N', Material.NETHERITE_INGOT);
        r.setIngredient('D', Material.DIAMOND);
        r.setIngredient('M', Material.MACE);
        r.setIngredient('G', Material.GOLD_INGOT);
        r.setIngredient('B', Material.BREEZE_ROD);
        r.setIngredient('E', Material.EMERALD);
        r.setIngredient('R', Material.BLAZE_ROD);
        Bukkit.removeRecipe(key);
        Bukkit.addRecipe(r);
    }

    // ---------- Server-wide single craft ----------

    private void loadData() {
        dataFile = new File(getDataFolder(), "data.yml");
        if (!dataFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        crafted = y.getBoolean("crafted", false);
        craftedBy = y.getString("crafted-by", "");
        pending = y.getBoolean("pending", false);
        if (pending) {
            World w = Bukkit.getWorld(y.getString("pending-world", ""));
            if (w == null) pending = false;
            else {
                pendingEnd = y.getLong("pending-end");
                pendingBase = new Location(w, y.getInt("pending-x"), y.getInt("pending-y"), y.getInt("pending-z"));
            }
        }
    }

    private void saveData() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("crafted", crafted);
        y.set("crafted-by", craftedBy);
        y.set("pending", pending);
        if (pending && pendingBase != null) {
            y.set("pending-end", pendingEnd);
            y.set("pending-world", pendingBase.getWorld().getName());
            y.set("pending-x", pendingBase.getBlockX());
            y.set("pending-y", pendingBase.getBlockY());
            y.set("pending-z", pendingBase.getBlockZ());
        }
        try {
            getDataFolder().mkdirs();
            y.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Cannot save data.yml: " + ex.getMessage());
        }
    }

    private boolean isOurRecipe(Recipe r) {
        return r instanceof Keyed k && k.getKey().equals(recipeKey);
    }

    @EventHandler
    public void onPrepareCraft(PrepareItemCraftEvent e) {
        if (!isOurRecipe(e.getRecipe())) return;
        if (crafted) e.getInventory().setResult(null);
    }

    @EventHandler(ignoreCancelled = true)
    public void onCraft(CraftItemEvent e) {
        if (!isOurRecipe(e.getRecipe())) return;
        e.setCancelled(true); // Don't give the Mace to the player; it floats above the table instead
        HumanEntity who = e.getWhoClicked();
        if (crafted) {
            who.sendMessage(Component.text("The Lightning Mace has already been crafted. Only one can be crafted on this server.", NamedTextColor.RED));
            return;
        }
        if (e.isShiftClick()) {
            who.sendMessage(Component.text("Please use a normal click on the result slot to craft.", NamedTextColor.RED));
            return;
        }
        CraftingInventory inv = e.getInventory();
        Location table = inv.getLocation() != null ? inv.getLocation() : who.getLocation();
        pendingBase = table.getBlock().getLocation();

        // Manually consume 1 item per slot
        ItemStack[] m = inv.getMatrix();
        for (int i = 0; i < m.length; i++) {
            ItemStack it = m[i];
            if (it == null || it.getType().isAir()) continue;
            if (it.getAmount() <= 1) m[i] = null; else it.setAmount(it.getAmount() - 1);
        }
        inv.setMatrix(m);
        inv.setResult(null);
        if (who instanceof Player pl) Bukkit.getScheduler().runTask(this, pl::updateInventory);

        crafted = true;
        craftedBy = who.getName();
        pending = true;
        pendingEnd = System.currentTimeMillis() + getConfig().getLong("ceremony.seconds", 300) * 1000L;
        saveData();
        who.closeInventory();
        Bukkit.broadcast(Component.text("⚡ " + craftedBy + " crafted the Lightning Mace! "
                + "The Mace is floating at " + locText(pendingBase) + " and will drop in "
                + getConfig().getLong("ceremony.seconds", 300) / 60 + " minute(s)", NamedTextColor.GOLD));
        startCeremony();
    }

    private String locText(Location l) {
        return l.getBlockX() + ", " + l.getBlockY() + ", " + l.getBlockZ() + " (" + l.getWorld().getName() + ")";
    }

    private Location floatLoc(double yOffset) {
        return pendingBase.clone().add(0.5, 1.6 + yOffset, 0.5);
    }

    private void startCeremony() {
        World w = pendingBase.getWorld();
        remainingSec = (int) Math.ceil((pendingEnd - System.currentTimeMillis()) / 1000.0);
        final int totalSec = Math.max(remainingSec, getConfig().getInt("ceremony.seconds", 300));

        w.getChunkAt(pendingBase).load();
        floatDisplay = w.spawn(floatLoc(0), ItemDisplay.class, d -> {
            d.setItemStack(createMace());
            d.setGlowing(true);
            d.setGlowColorOverride(Color.YELLOW);
            d.setPersistent(false);
            d.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(),
                    new Vector3f(1.6f, 1.6f, 1.6f), new AxisAngle4f()));
        });

        bar = BossBar.bossBar(Component.text(""), 1f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
        for (Player pl : Bukkit.getOnlinePlayers()) pl.showBossBar(bar);
        updateBar(totalSec);

        final Particle.DustOptions yellow = new Particle.DustOptions(Color.YELLOW, 1.4f);
        final Particle.DustOptions white = new Particle.DustOptions(Color.WHITE, 1.2f);
        floatTask = new BukkitRunnable() {
            int t = 0;
            float yaw = 0;
            @Override public void run() {
                t++;
                yaw = (yaw + 6) % 360;
                Location l = floatLoc(Math.sin(t * 0.1) * 0.15);
                l.setYaw(yaw);
                if (floatDisplay != null && floatDisplay.isValid()) floatDisplay.teleport(l);

                if (t % 3 == 0) {
                    w.spawnParticle(Particle.ELECTRIC_SPARK, l, 3, 0.4, 0.5, 0.4, 0.05);
                    w.spawnParticle(Particle.DUST, l, 2, 0.4, 0.5, 0.4, 0, yellow);
                    w.spawnParticle(Particle.DUST, l, 1, 0.4, 0.5, 0.4, 0, white);
                }
                if (t % 20 != 0) return;

                remainingSec--;
                if (remainingSec <= 0) { finishCeremony(); return; }
                updateBar(totalSec);
                if ((remainingSec % 60 == 0) || remainingSec == 30 || remainingSec <= 10 && (remainingSec <= 5 || remainingSec == 10)) {
                    String left = remainingSec >= 60 ? (remainingSec / 60) + " minute(s)" : remainingSec + " second(s)";
                    Bukkit.broadcast(Component.text("⚡ The Lightning Mace will drop at " + locText(pendingBase)
                            + " in " + left, NamedTextColor.YELLOW));
                }
            }
        }.runTaskTimer(this, 1L, 1L);
    }

    private void updateBar(int totalSec) {
        if (bar == null) return;
        int m = remainingSec / 60, sec = remainingSec % 60;
        bar.name(Component.text(String.format("⚡ Lightning Mace floating at %s — drops in %d:%02d",
                locText(pendingBase), m, sec), NamedTextColor.YELLOW));
        bar.progress(Math.max(0f, Math.min(1f, remainingSec / (float) totalSec)));
    }

    private void stopCeremonyVisuals() {
        if (floatTask != null) { floatTask.cancel(); floatTask = null; }
        if (floatDisplay != null) { floatDisplay.remove(); floatDisplay = null; }
        if (bar != null) {
            for (Player pl : Bukkit.getOnlinePlayers()) pl.hideBossBar(bar);
            bar = null;
        }
    }

    private void finishCeremony() {
        stopCeremonyVisuals();
        pending = false;
        saveData();
        World w = pendingBase.getWorld();
        Location drop = floatLoc(0);
        w.getChunkAt(drop).load();
        w.strikeLightningEffect(drop);
        w.playSound(drop, Sound.ENTITY_LIGHTNING_BOLT_THUNDER, 4f, 1f);
        Item it = w.dropItem(drop, createMace());   // ItemSpawnEvent adds the yellow glow automatically
        it.setVelocity(new Vector(0, 0.3, 0));
        it.setUnlimitedLifetime(true);
        it.setInvulnerable(true);
        Bukkit.broadcast(Component.text("⚡ The Lightning Mace has dropped at " + locText(pendingBase) + " Whoever picks it up keeps it!",
                NamedTextColor.GOLD, TextDecoration.BOLD));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (bar != null) e.getPlayer().showBossBar(bar);
    }

    // ---------- Command ----------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage("/" + label + " give [player] | reset [player] | resetcraft | status");
            return true;
        }
        if (args[0].equalsIgnoreCase("resetcraft")) {
            crafted = false;
            craftedBy = "";
            pending = false;
            stopCeremonyVisuals();
            saveData();
            sender.sendMessage("§eReset. The Lightning Mace can be crafted once more.");
            return true;
        }
        if (args[0].equalsIgnoreCase("status")) {
            sender.sendMessage(crafted ? "§eAlready crafted by " + craftedBy : "§eNobody has crafted it yet");
            return true;
        }
        Player target;
        if (args.length >= 2) target = Bukkit.getPlayer(args[1]);
        else target = sender instanceof Player p ? p : null;
        if (target == null) { sender.sendMessage("§cPlayer not found"); return true; }

        switch (args[0].toLowerCase()) {
            case "give" -> {
                target.getInventory().addItem(createMace()).values()
                        .forEach(left -> target.getWorld().dropItemNaturally(target.getLocation(), left));
                sender.sendMessage("§e" + "Gave Lightning Mace to " + target.getName());
            }
            case "reset" -> {
                target.getPersistentDataContainer().set(killsKey, PersistentDataType.INTEGER, 0);
                sender.sendMessage("§e" + "Reset kill count of " + target.getName());
            }
            default -> sender.sendMessage("/" + label + " give [player] | reset [player]");
        }
        return true;
    }

    // ---------- Dropped item glow ----------

    @EventHandler
    public void onItemSpawn(ItemSpawnEvent e) {
        Item item = e.getEntity();
        if (!isLightningMace(item.getItemStack())) return;
        item.setGlowing(true);
        glowTeam.addEntry(item.getUniqueId().toString());
        glowingItems.add(item);
    }

    @EventHandler
    public void onPickup(EntityPickupItemEvent e) {
        if (glowingItems.remove(e.getItem())) glowTeam.removeEntry(e.getItem().getUniqueId().toString());
    }

    @EventHandler
    public void onDespawn(ItemDespawnEvent e) {
        if (glowingItems.remove(e.getEntity())) glowTeam.removeEntry(e.getEntity().getUniqueId().toString());
    }

    // ---------- Skill selection / use ----------

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        if (!isLightningMace(p.getInventory().getItemInMainHand())) return;
        e.setCancelled(true);

        if (p.isSneaking()) {
            int next = selected.getOrDefault(p.getUniqueId(), 1) % 3 + 1;
            selected.put(p.getUniqueId(), next);
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.5f);
            showSkillBar(p, next);
            return;
        }
        switch (selected.getOrDefault(p.getUniqueId(), 1)) {
            case 1 -> skill1(p);
            case 2 -> skill2(p);
            default -> skill3(p);
        }
    }

    private void showSkillBar(Player p, int skill) {
        Component c = switch (skill) {
            case 1 -> Component.text("⚡ Skill 1: Sky Dash", NamedTextColor.YELLOW);
            case 2 -> Component.text("⚡ Skill 2: Thunder Zone", NamedTextColor.YELLOW);
            default -> unlocked(p)
                    ? Component.text("⚡ Skill 3: Storm Blessing", NamedTextColor.GOLD)
                    : Component.text("🔒 Skill 3: Kill players " + kills(p) + "/" + required(), NamedTextColor.RED);
        };
        p.sendActionBar(c);
    }

    private boolean onCooldown(Player p, String skillKey) {
        long now = System.currentTimeMillis();
        long until = cooldownUntil.getOrDefault(p.getUniqueId(), 0L);
        if (now < until) {
            p.sendActionBar(Component.text("Cooldown " + String.format("%.1f", (until - now) / 1000.0) + " s", NamedTextColor.RED));
            return true;
        }
        cooldownUntil.put(p.getUniqueId(), now + (long) (getConfig().getDouble("cooldown." + skillKey) * 1000));
        return false;
    }

    // ---------- Skill 1 ----------

    private void skill1(Player p) {
        if (onCooldown(p, "skill1")) return;
        // Launch upward instantly (no slow float); fall normally but take no damage
        Vector v = p.getVelocity();
        v.setY(getConfig().getDouble("skill1.launch-velocity", 1.0));
        p.setVelocity(v);
        p.setFallDistance(0);
        noFallUntil.put(p.getUniqueId(), System.currentTimeMillis()
                + getConfig().getLong("skill1.fall-protection-seconds", 6) * 1000L);
        World w = p.getWorld();
        Location l = p.getLocation();
        w.spawnParticle(Particle.ELECTRIC_SPARK, l, 60, 0.5, 0.1, 0.5, 0.4);
        w.spawnParticle(Particle.END_ROD, l, 30, 0.3, 0.1, 0.3, 0.2);
        w.strikeLightningEffect(l);
    }

    @EventHandler
    public void onFall(EntityDamageEvent e) {
        if (e.getCause() != EntityDamageEvent.DamageCause.FALL || !(e.getEntity() instanceof Player p)) return;
        Long until = noFallUntil.get(p.getUniqueId());
        if (until != null && System.currentTimeMillis() < until) e.setCancelled(true);
    }

    // ---------- Skill 2 ----------

    private void skill2(Player p) {
        if (onCooldown(p, "skill2")) return;
        final Location center = p.getLocation().clone();
        final World w = center.getWorld();
        final double radius = getConfig().getDouble("skill2.radius", 5.0);
        final int duration = getConfig().getInt("skill2.duration-ticks", 100);
        final int interval = Math.max(1, getConfig().getInt("skill2.strike-interval-ticks", 20));
        final double chance = getConfig().getDouble("skill2.strike-chance", 0.6);
        final Particle.DustOptions white = new Particle.DustOptions(Color.WHITE, 1.3f);
        final Particle.DustOptions yellow = new Particle.DustOptions(Color.YELLOW, 1.3f);

        w.playSound(center, Sound.BLOCK_BEACON_ACTIVATE, 1f, 1.5f);

        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                if (t >= duration) { cancel(); return; }
                // White circle (outer) + yellow circle (inner)
                int points = 36;
                for (int i = 0; i < points; i++) {
                    double a = 2 * Math.PI * i / points + t * 0.05;
                    double cx = Math.cos(a), cz = Math.sin(a);
                    w.spawnParticle(Particle.DUST, center.clone().add(cx * radius, 0.1, cz * radius), 1, 0, 0, 0, 0, white);
                    w.spawnParticle(Particle.DUST, center.clone().add(cx * (radius - 0.5), 0.1, cz * (radius - 0.5)), 1, 0, 0, 0, 0, yellow);
                }
                // Random, intermittent lightning
                if (t % interval == 0) {
                    for (Entity en : w.getNearbyEntities(center, radius, 6, radius)) {
                        if (!(en instanceof LivingEntity) || en instanceof ArmorStand) continue;
                        if (en.getUniqueId().equals(p.getUniqueId())) continue;
                        double dx = en.getLocation().getX() - center.getX();
                        double dz = en.getLocation().getZ() - center.getZ();
                        if (dx * dx + dz * dz > radius * radius) continue;
                        if (Math.random() < chance) w.strikeLightning(en.getLocation());
                    }
                }
                t++;
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    // ---------- Skill 3 ----------

    private void skill3(Player p) {
        if (!unlocked(p)) {
            p.sendActionBar(Component.text("🔒 Kill " + required() + " players to unlock (" + kills(p) + "/" + required() + ")", NamedTextColor.RED));
            return;
        }
        if (onCooldown(p, "skill3")) return;
        UUID id = p.getUniqueId();
        if (buffActive.remove(id)) {
            for (PotionEffectType t : BUFFS) p.removePotionEffect(t);
            p.sendActionBar(Component.text("Storm Blessing: OFF", NamedTextColor.GRAY));
            return;
        }
        buffActive.add(id);
        for (int i = 0; i < BUFFS.length; i++)
            p.addPotionEffect(new PotionEffect(BUFFS[i], PotionEffect.INFINITE_DURATION, BUFF_LEVEL[i], false, true));
        p.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, p.getLocation().add(0, 1, 0), 80, 0.5, 1, 0.5, 0.3);
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_LIGHTNING_BOLT_THUNDER, 0.6f, 2f);
        p.sendActionBar(Component.text("Storm Blessing: ON", NamedTextColor.GOLD));
    }

    // ---------- Kill tracking ----------

    private int kills(Player p) {
        return p.getPersistentDataContainer().getOrDefault(killsKey, PersistentDataType.INTEGER, 0);
    }
    private int required() { return getConfig().getInt("skill3.kills-required", 5); }
    private boolean unlocked(Player p) { return kills(p) >= required(); }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player victim = e.getEntity();
        buffActive.remove(victim.getUniqueId());

        Player killer = victim.getKiller();
        if (killer == null || killer.equals(victim)) return;
        if (!isLightningMace(killer.getInventory().getItemInMainHand())) return;

        PersistentDataContainer pdc = killer.getPersistentDataContainer();
        int before = kills(killer);
        int now = before + 1;
        pdc.set(killsKey, PersistentDataType.INTEGER, now);

        if (before < required() && now >= required()) {
            killer.showTitle(Title.title(Component.text("Skill 3 Unlocked!", NamedTextColor.GOLD, TextDecoration.BOLD),
                    Component.text("Storm Blessing is ready to use", NamedTextColor.YELLOW)));
            killer.playSound(killer.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
        } else if (now < required()) {
            killer.sendActionBar(Component.text("Lightning Mace kills: " + now + "/" + required(), NamedTextColor.YELLOW));
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        buffActive.remove(e.getPlayer().getUniqueId());
        selected.remove(e.getPlayer().getUniqueId());
        cooldownUntil.remove(e.getPlayer().getUniqueId());
        noFallUntil.remove(e.getPlayer().getUniqueId());
    }
}
