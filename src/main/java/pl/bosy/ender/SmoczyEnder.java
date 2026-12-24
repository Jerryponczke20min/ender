package pl.bosy.ender;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;

public final class SmoczyEnder extends JavaPlugin implements Listener {
    private static final int MAX = 3;

    static final class Menu implements InventoryHolder {
        final UUID owner; Inventory inv;
        Menu(UUID owner) { this.owner = owner; }
        @Override public Inventory getInventory() { return inv; }
    }

    private NamespacedKey levelKey, extraKey, itemKey;
    private final Map<UUID, Long> openedAt = new HashMap<>();   // kiedy otwarto nasze GUI
    private final Map<UUID, long[]> retries = new HashMap<>();  // {początek okna, liczba ponownych otwarć}

    @Override
    public void onEnable() {
        saveDefaultConfig();
        levelKey = new NamespacedKey(this, "poziom");
        extraKey = new NamespacedKey(this, "sloty");
        itemKey = new NamespacedKey(this, "rozszerzenie");
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers())
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof Menu m) {
                store(p, m);
                p.closeInventory();
            }
    }

    private int level(Player p) {
        return p.getPersistentDataContainer().getOrDefault(levelKey, PersistentDataType.INTEGER, 0);
    }

    // ---------- enderchest ----------

    private void open(Player p) {
        int level = level(p), size = 27 + 9 * level;
        Menu m = new Menu(p.getUniqueId());
        Component title = Component.text("Smoczy Enderchest");
        if (getConfig().getBoolean("tekstury", true)) {
            String glyph = String.valueOf((char) (0xE003 + 3 + level)); // E006..E009 = 3..6 rzędów
            title = Component.text()
                    .append(Component.text("\uE001" + glyph + "\uE002", NamedTextColor.WHITE).font(Key.key("smoczyender", "gui")))
                    .append(Component.text("Smoczy Enderchest", NamedTextColor.WHITE)).build();
        }
        m.inv = Bukkit.createInventory(m, size, title);
        // pierwsze 27 slotów to zwykły enderchest gracza, reszta jest w danych gracza
        ItemStack[] base = p.getEnderChest().getContents();
        for (int i = 0; i < 27; i++) m.inv.setItem(i, base[i]);
        byte[] data = p.getPersistentDataContainer().get(extraKey, PersistentDataType.BYTE_ARRAY);
        if (data != null) {
            ItemStack[] extra = ItemStack.deserializeItemsFromBytes(data);
            for (int i = 0; i < extra.length && 27 + i < size; i++) m.inv.setItem(27 + i, extra[i]);
        }
        p.openInventory(m.inv);
        openedAt.put(p.getUniqueId(), System.currentTimeMillis());
        p.playSound(p.getLocation(), Sound.BLOCK_ENDER_CHEST_OPEN, 1f, 1f);
    }

    private void store(Player p, Menu m) {
        ItemStack[] all = m.inv.getContents();
        for (int i = 0; i < 27; i++) p.getEnderChest().setItem(i, all[i]);
        if (all.length > 27) {
            PersistentDataContainer pdc = p.getPersistentDataContainer();
            pdc.set(extraKey, PersistentDataType.BYTE_ARRAY,
                    ItemStack.serializeItemsAsBytes(Arrays.copyOfRange(all, 27, all.length)));
        }
    }

    /** Zapis tuż po każdej zmianie, żeby awaria serwera nie duplikowała itemów. */
    private void storeLater(Inventory top) {
        if (!(top.getHolder() instanceof Menu m)) return;
        getServer().getScheduler().runTask(this, () -> {
            Player p = Bukkit.getPlayer(m.owner);
            if (p != null && p.getOpenInventory().getTopInventory().equals(m.inv)) store(p, m);
        });
    }

    @EventHandler public void onClick(InventoryClickEvent e) { storeLater(e.getView().getTopInventory()); }
    @EventHandler public void onDrag(InventoryDragEvent e) { storeLater(e.getView().getTopInventory()); }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (e.getInventory().getHolder() instanceof Menu m && e.getPlayer() instanceof Player p) {
            store(p, m);
            // gracz sam zamknął: przestajemy pilnować okna
            if (e.getReason() == InventoryCloseEvent.Reason.PLAYER) openedAt.remove(p.getUniqueId());
            p.playSound(p.getLocation(), Sound.BLOCK_ENDER_CHEST_CLOSE, 1f, 1f);
        }
    }

    /**
     * Inny plugin (albo /ec) potrafi podmienić nasze GUI na zwykły enderchest.
     * Blokujemy to i otwieramy z powrotem Smoczy Enderchest.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent e) {
        if (e.getInventory().getHolder() instanceof Menu || !(e.getPlayer() instanceof Player p)) return;
        long now = System.currentTimeMillis();
        boolean vanilla = e.getInventory().equals(p.getEnderChest());
        boolean replaced = now - openedAt.getOrDefault(p.getUniqueId(), 0L) < 1000;
        if (!vanilla && !replaced) return;

        Object holder = e.getInventory().getHolder();
        String what = e.getInventory().getType() + " / " + (holder == null ? "brak" : holder.getClass().getName());
        long[] r = retries.computeIfAbsent(p.getUniqueId(), k -> new long[2]);
        if (now - r[0] > 3000) { r[0] = now; r[1] = 0; }
        if (++r[1] > 3) { // nie walczymy w nieskończoność
            getLogger().warning("Inne GUI ciągle zastępuje Smoczy Enderchest: " + what);
            return;
        }
        getLogger().info("Zablokowano podmianę enderchesta przez: " + what);
        e.setCancelled(true);
        getServer().getScheduler().runTask(this, () -> { if (p.isOnline()) open(p); });
    }

    // ---------- item rozszerzenia ----------

    private ItemStack item(int amount) {
        ItemStack i = new ItemStack(Material.PAPER, amount);
        ItemMeta m = i.getItemMeta();
        m.displayName(text("&5&l✦ &d&lSmocze Rozszerzenie &5&l✦"));
        m.lore(List.of(text("&7Wykute ze smoczego oddechu i endu."), Component.empty(),
                text("&7Powiększa enderchest o &d9 slotów&7."), text("&7Maksymalnie &d3 &7razy."),
                Component.empty(), text("&ePPM &7- użyj")));
        m.setItemModel(new NamespacedKey("smoczyender", "rozszerzenie"));
        m.setMaxStackSize(16);
        m.getPersistentDataContainer().set(itemKey, PersistentDataType.BYTE, (byte) 1);
        i.setItemMeta(m);
        return i;
    }

    private boolean isItem(ItemStack i) {
        return i != null && i.hasItemMeta() && i.getItemMeta().getPersistentDataContainer().has(itemKey);
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        if (isItem(e.getItem())) {
            e.setCancelled(true);
            int level = level(p);
            if (level >= MAX) { p.sendMessage(text("&cMasz już maksymalne 3 rozszerzenia.")); return; }
            // zamknięcie przed zmianą rozmiaru
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof Menu) p.closeInventory();
            p.getPersistentDataContainer().set(levelKey, PersistentDataType.INTEGER, level + 1);
            e.getItem().setAmount(e.getItem().getAmount() - 1);
            p.playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 0.5f, 1.4f);
            p.sendMessage(text("&dEnderchest powiększony! &7Sloty: &f" + (36 + 9 * level) + " &7(" + (level + 1) + "/3)"));
            return;
        }
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock().getType() != Material.ENDER_CHEST) return;
        if (e.useInteractedBlock() == Event.Result.DENY) return; // np. ochrona terenu
        if (p.isSneaking() && e.getItem() != null) return;
        e.setCancelled(true);
        if (e.getHand() == EquipmentSlot.HAND) open(p);
    }

    @EventHandler
    public void onPlace(BlockPlaceEvent e) {
        if (isItem(e.getItemInHand())) e.setCancelled(true);
    }

    @EventHandler
    public void onCraft(PrepareItemCraftEvent e) {
        for (ItemStack i : e.getInventory().getMatrix())
            if (isItem(i)) { e.getInventory().setResult(null); return; }
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (a.length < 1 || !a[0].equalsIgnoreCase("enderchest")) {
            s.sendMessage(text("&cUżycie: /rozszerzenie enderchest [gracz] [ilość]"));
            return true;
        }
        Player target = a.length > 1 ? Bukkit.getPlayerExact(a[1]) : s instanceof Player p ? p : null;
        int amount = 1;
        if (a.length > 2) amount = a[2].matches("\\d{1,2}") ? Integer.parseInt(a[2]) : 0;
        if (target == null || amount < 1 || amount > 16) {
            s.sendMessage(text("&cZły gracz albo ilość (1-16)."));
            return true;
        }
        target.getInventory().addItem(item(amount)).values()
                .forEach(left -> target.getWorld().dropItem(target.getLocation(), left));
        s.sendMessage(text("&aDano rozszerzenie graczowi " + target.getName()));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String alias, String[] a) {
        return a.length == 1 ? List.of("enderchest") : a.length == 2 ? null : List.of();
    }

    private static Component text(String s) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(s).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }
}
