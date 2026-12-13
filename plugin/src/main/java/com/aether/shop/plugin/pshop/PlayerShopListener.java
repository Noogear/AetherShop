package com.aether.shop.plugin.pshop;

import com.aether.economy.MoneyMath128;
import com.aether.economy.MoneyMath128.Rounding;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.pricing.PricingEngineSPI;
import com.aether.economy.pricing.PricingEngineSPI.MarginalItem;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.economy.ledger.TxChannel;
import com.aether.config.paper.MessageBundle;
import com.aether.shop.plugin.util.ShopMath;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.ui.ShopDialogHost;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Paper 26.3 native Dialog + physical protection + chunk lifecycle listener for PlayerShops.
 *
 * <ul>
 *   <li>Shift+Left-Click container with item -> 3-second native Paper 26.3 Dialog creation with
 *       {@code DialogBody.item} preview and {@code [-10%] [市场均价] [+10%]} dynamic anchor presets;</li>
 *   <li>Click shop hologram or container -> Left-Click quick trade (1 / Shift=64), Right-Click native
 *       Dialog quantity picker with {@code [1] [16] [64] [全部]} &amp; guarded slider;</li>
 *   <li>Owner Shift+Right-Click -> Owner Management Dialog (reprice, toggle SELL/BUY, remove);</li>
 *   <li>Full grief protection: break, explosion, piston, hopper drain, and double-chest merge guard.</li>
 * </ul>
 */
public final class PlayerShopListener implements Listener {

    private static final BlockFace[] HORIZONTAL = {BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST};

    private final Plugin plugin;
    private final PlayerShopService shops;
    private final MarketService market;
    private final MessageBundle messages;
    private final ShopDialogHost dialogs;
    private final Supplier<EconomyLedgerService> ledgerSupplier;

    public PlayerShopListener(
            Plugin plugin,
            PlayerShopService shops,
            MarketService market,
            MessageBundle messages,
            ShopDialogHost dialogs,
            Supplier<EconomyLedgerService> ledgerSupplier
    ) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.shops = Objects.requireNonNull(shops, "shops");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.dialogs = dialogs;
        this.market = Objects.requireNonNull(market, "market");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
    }

    /** Callback wired directly into {@link PlayerShopHologramManager}'s {@code PacketInteractionRouter}. */
    public void onHologramInteract(
            Player player,
            UUID shopId,
            boolean sneaking,
            WrapperPlayClientInteractEntity.InteractAction action
    ) {
        PlayerShopService.PlayerShop shop = shops.get(shopId);
        if (shop == null) return;
        boolean leftClick = action == WrapperPlayClientInteractEntity.InteractAction.ATTACK;
        handleShopClick(player, shop, leftClick, sneaking || player.isSneaking());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Block block = event.getClickedBlock();
        if (block == null) return;
        Player player = event.getPlayer();

        PlayerShopService.PlayerShop existing = shops.findAt(block);
        if (existing != null) {
            boolean left = event.getAction() == Action.LEFT_CLICK_BLOCK;
            boolean right = event.getAction() == Action.RIGHT_CLICK_BLOCK;
            if (!left && !right) return;
            // Owner normal right-click opens the chest directly for restocking
            if (right && !player.isSneaking() && existing.isManager(player.getUniqueId())) {
                return;
            }
            event.setCancelled(true);
            handleShopClick(player, existing, left, player.isSneaking());
            return;
        }

        // Shift + Left-Click container while holding an item -> open 3-second Dialog shop creator
        if (event.getAction() == Action.LEFT_CLICK_BLOCK && player.isSneaking()) {
            ItemStack hand = player.getInventory().getItemInMainHand();
            if (hand == null || hand.getType().isAir()) return;
            if (ShopStockContainer.resolve(block) == null) return;
            event.setCancelled(true);
            openCreateShopDialog(player, block, hand.asOne());
        }
    }

    private void handleShopClick(Player player, PlayerShopService.PlayerShop shop, boolean leftClick, boolean sneaking) {
        if (shop.isManager(player.getUniqueId()) || player.hasPermission("aethershop.admin")) {
            if (sneaking && !leftClick) {
                openManageShopDialog(player, shop);
                return;
            }
            if (shop.isManager(player.getUniqueId())) {
                messages.send(player, "pshop.owner-hint");
                return;
            }
        }
        if (leftClick) {
            int qty = sneaking ? 64 : 1;
            executeTradeOnShopRegion(player, shop, qty);
        } else {
            openTradeDialog(player, shop);
        }
    }

    // ==================== Native Paper 26.3 Dialog Workflows ====================

    private void openCreateShopDialog(Player player, Block block, ItemStack prototype) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return;
        List<CurrencySpec> payable = new ArrayList<>();
        for (CurrencySpec spec : ledger.currencies().all()) {
            if (spec.payable()) payable.add(spec);
        }
        if (payable.isEmpty()) {
            messages.send(player, "pshop.no-payable-currency");
            return;
        }

        CurrencySpec primary = payable.getFirst();
        long marketAnchorMinor = estimateMarketPriceMinor(prototype, primary);
        String defaultPrice = MoneyMath128.formatMinor(Math.max(1L, marketAnchorMinor), primary.scale());

        var currencyOpts = payable.stream().map(currency -> new com.aether.dialog.DialogRegistry.Option(
                currency.id().key(), currency.symbol() + " " + currency.displayName(), currency == primary)).toList();
        Map<String, Integer> scales = new java.util.HashMap<>();
        payable.forEach(currency -> scales.put(currency.id().key(), currency.scale()));
        dialogs.open(player, "pshop_create", Map.of("item", prototype, "reference", primary.symbol() + defaultPrice,
                "price", defaultPrice, "scales", Map.copyOf(scales), "options", new ShopDialogHost.DialogOptions(currencyOpts)), null, context -> {
                    String actionId = context.variable("row.argument");
                    var values = context.submission().values();
                    String currencyKey = String.valueOf(values.getOrDefault("currency", primary.id().key()));
                    CurrencySpec chosen = ledger.currencies().find(currencyKey).orElse(null);
                    if (chosen == null || !chosen.payable() || !Objects.equals(scales.get(currencyKey), chosen.scale())) return;
                    int mode = "BUY".equalsIgnoreCase(String.valueOf(values.get("mode")))
                            ? PlayerShopService.MODE_BUYING : PlayerShopService.MODE_SELLING;

                    long anchor = chosen.id().equals(primary.id()) ? marketAnchorMinor : estimateMarketPriceMinor(prototype, chosen);
                    long priceMinor;
                    if ("m90".equals(actionId)) {
                        priceMinor = Math.max(1L, MoneyMath128.multiplyDiv(anchor, 90L, 100L, Rounding.HALF_UP));
                    } else if ("m100".equals(actionId)) {
                        priceMinor = Math.max(1L, anchor);
                    } else if ("m110".equals(actionId)) {
                        priceMinor = Math.max(1L, MoneyMath128.multiplyDiv(anchor, 110L, 100L, Rounding.HALF_UP));
                    } else {
                        priceMinor = context.submission().require("price", Long.class);
                    }

                    final CurrencySpec finalCurrency = chosen;
                    final long finalPrice = priceMinor;
                    Bukkit.getRegionScheduler().execute(plugin, block.getLocation(), () -> {
                        var res = shops.createShop(player, block, prototype, mode, finalCurrency.id().key(), finalPrice);
                        player.getScheduler().run(plugin, _ -> {
                            if (res.success()) {
                                messages.send(player, "pshop.created", MessageBundle.unparsed("price",
                                        finalCurrency.symbol() + MoneyMath128.formatMinor(finalPrice, finalCurrency.scale())));
                            } else {
                                messages.send(player, "pshop.create-failed", MessageBundle.unparsed("code", res.code()));
                            }
                        }, null);
                    });
                }
        );
    }

    private void openTradeDialog(Player player, PlayerShopService.PlayerShop shop) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        CurrencySpec spec = ledger != null ? ledger.currencies().find(shop.currencyKey()).orElse(null) : null;
        String sym = spec != null ? spec.symbol() : "";
        int scale = spec != null ? spec.scale() : 2;
        String unitPriceStr = sym + MoneyMath128.formatMinor(shop.unitPriceMinor(), scale);
        boolean selling = shop.tradeMode() == PlayerShopService.MODE_SELLING;

        int maxSlider = selling ? (int) Math.min(Math.max(2L, shop.cachedStock()), 576L) : 576;
        dialogs.open(player, "pshop_trade", Map.of("item", shop.prototype(), "price", unitPriceStr,
                "stock", shop.cachedStock(), "maximum", maxSlider,
                "heading", dialogs.render(player, selling ? "ui-dialogs.pshop-trade.title-buy" : "ui-dialogs.pshop-trade.title-sell")),
                null, context -> {
                    String actionId = context.variable("row.argument");
                    var values = context.submission().values();
                    int qty = switch (actionId) {
                        case "q1" -> 1;
                        case "q16" -> 16;
                        case "q64" -> 64;
                        case "qall" -> selling ? (int) Math.min(Math.max(1L, shop.cachedStock()), 2304L) : 2304;
                        default -> values.get("qty") instanceof Number n ? Math.max(1, n.intValue()) : 1;
                    };
                    executeTradeOnShopRegion(player, shop, qty);
                }
        );
    }

    private void openManageShopDialog(Player player, PlayerShopService.PlayerShop shop) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        CurrencySpec spec = ledger != null ? ledger.currencies().find(shop.currencyKey()).orElse(null) : null;
        int scale = spec != null ? spec.scale() : 2;
        String currentStr = MoneyMath128.formatMinor(shop.unitPriceMinor(), scale);
        dialogs.open(player, "pshop_manage", Map.of("item", shop.prototype(), "price", currentStr, "scale", scale,
                "selling", shop.tradeMode() == PlayerShopService.MODE_SELLING, "trust_count", shop.trustedUuids().size()),
                null, context -> {
                    String actionId = context.variable("row.argument");
                    boolean admin = player.hasPermission("aethershop.admin");
                    if ("toggle".equals(actionId)) {
                        var res = shops.toggleMode(player, shop.shopId(), admin);
                        if (res.success()) messages.send(player, "pshop.mode-toggled");
                        else messages.send(player, "common.action-failed", MessageBundle.unparsed("code", res.code()));
                        return;
                    }
                    if ("trust".equals(actionId)) {
                        openTrustDialog(player, shop);
                        return;
                    }
                    if ("delete".equals(actionId)) {
                        var res = shops.deleteShop(player, shop.shopId(), admin);
                        if (res.success()) messages.send(player, "pshop.deleted");
                        else messages.send(player, "common.action-failed", MessageBundle.unparsed("code", res.code()));
                        return;
                    }
                    var res = shops.reprice(player, shop.shopId(), context.submission().require("price", Long.class), admin);
                    if (res.success()) messages.send(player, "pshop.repriced");
                    else messages.send(player, "pshop.reprice-failed", MessageBundle.unparsed("code", res.code()));
                }
        );
    }

    private void executeTradeOnShopRegion(Player player, PlayerShopService.PlayerShop shop, int qty) {
        var world = Bukkit.getWorld(shop.world());
        if (world == null) return;
        Location loc = new Location(world, shop.blockX(), shop.blockY(), shop.blockZ());
        Bukkit.getRegionScheduler().execute(plugin, loc, () -> {
            var res = shops.trade(player, shop.shopId(), qty);
            EconomyLedgerService ledger = ledgerSupplier.get();
            CurrencySpec spec = ledger != null ? ledger.currencies().find(shop.currencyKey()).orElse(null) : null;
            String sym = spec != null ? spec.symbol() : "";
            int scale = spec != null ? spec.scale() : 2;
            player.getScheduler().run(plugin, _ -> {
                if (res.success()) {
                    String total = sym + MoneyMath128.formatMinor(res.grossMinor(), scale);
                    String extra = res.escrowed() > 0
                            ? messages.raw(player, "shop.overflow-escrow").replace("{count}", String.valueOf(res.escrowed()))
                            : "";
                    messages.send(player, "pshop.trade-success",
                            MessageBundle.unparsed("qty", res.qty()),
                            MessageBundle.unparsed("total", total),
                            MessageBundle.parsed("overflow", extra));
                } else {
                    messages.send(player, "pshop.trade-failed", MessageBundle.unparsed("code", res.code()));
                }
            }, null);
        });
    }

    private long estimateMarketPriceMinor(ItemStack prototype, CurrencySpec currency) {
        var batch = market.quoteBatch(TradeSide.BUY, TxChannel.MANUAL_GUI, null, List.of(new MarginalItem(0, prototype, 1)));
        if (!batch.lines().isEmpty() && batch.lines().getFirst().netMinor() > 0L) {
            return batch.lines().getFirst().netMinor();
        }
        return MoneyMath128.fromDouble(10.0, currency.scale(), Rounding.HALF_UP);
    }

    // ==================== Physical Protection & Chunk Lifecycle ====================

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        PlayerShopService.PlayerShop shop = shops.findAt(event.getBlock());
        if (shop == null) return;
        Player p = event.getPlayer();
        boolean admin = p.hasPermission("aethershop.admin");
        if (!admin && !shop.isManager(p.getUniqueId())) {
            event.setCancelled(true);
            messages.send(p, "pshop.cannot-break-others");
            return;
        }
        if (!p.isSneaking()) {
            event.setCancelled(true);
            messages.send(p, "pshop.sneak-to-break");
            return;
        }
        shops.deleteShop(p, shop.shopId(), admin);
        messages.send(p, "pshop.broken");
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(b -> shops.findAt(b) != null);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(b -> shops.findAt(b) != null);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        for (Block b : event.getBlocks()) {
            if (shops.findAt(b) != null) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        for (Block b : event.getBlocks()) {
            if (shops.findAt(b) != null) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHopperMove(InventoryMoveItemEvent event) {
        Location srcLoc = event.getSource().getLocation();
        if (srcLoc != null) {
            PlayerShopService.PlayerShop srcShop = shops.findAt(srcLoc.getBlock());
            if (srcShop != null) {
                // Always block hopper draining out of a PlayerShop!
                event.setCancelled(true);
                return;
            }
        }
        Location dstLoc = event.getDestination().getLocation();
        if (dstLoc != null) {
            PlayerShopService.PlayerShop dstShop = shops.findAt(dstLoc.getBlock());
            if (dstShop != null && !market.config().playerShopAllowHopperInput()) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDoubleChestMerge(BlockPlaceEvent event) {
        Material m = event.getBlockPlaced().getType();
        if (m != Material.CHEST && m != Material.TRAPPED_CHEST) return;
        for (BlockFace face : HORIZONTAL) {
            Block adj = event.getBlockPlaced().getRelative(face);
            if (adj.getType() != m) continue;
            PlayerShopService.PlayerShop adjShop = shops.findAt(adj);
            if (adjShop != null && !adjShop.isManager(event.getPlayer().getUniqueId())
                    && !event.getPlayer().hasPermission("aethershop.admin")) {
                event.setCancelled(true);
                messages.send(event.getPlayer(), "pshop.no-double-chest");
                return;
            }
        }
    }

    private void openTrustDialog(Player player, PlayerShopService.PlayerShop shop) {
        String sep = dialogs.raw(player, "common.list-separator");
        var identityCache = com.aether.runtime.PlayerIdentityCache.sharedOrLocal(plugin);
        StringBuilder curNames = new StringBuilder();
        for (UUID u : shop.trustedUuids()) {
            if (!curNames.isEmpty()) curNames.append(sep);
            curNames.append(identityCache.nameOrShortUuid(u));
        }
        dialogs.open(player, "pshop_trust", Map.of("members", curNames.isEmpty()
                        ? dialogs.raw(player, "ui-dialogs.common.none") : curNames.toString()),
                () -> openManageShopDialog(player, shop), context -> {
                    String actionId = context.variable("row.argument");
                    boolean admin = player.hasPermission("aethershop.admin");
                    String name = context.submission().require("target", String.class).strip();
                    if (name.isEmpty()) return;
                    Player online = Bukkit.getPlayerExact(name);
                    UUID targetId = online != null ? online.getUniqueId() : identityCache.findUuid(name).orElseGet(() -> {
                        var cached = Bukkit.getOfflinePlayerIfCached(name);
                        return cached != null ? cached.getUniqueId() : null;
                    });
                    if (targetId == null) {
                        messages.send(player, "common.action-failed", MessageBundle.unparsed("code", "PLAYER_NOT_FOUND"));
                        return;
                    }
                    var res = "remove".equals(actionId)
                            ? shops.removeTrusted(player, shop.shopId(), targetId, admin)
                            : shops.addTrusted(player, shop.shopId(), targetId, admin);
                    if (res.success()) {
                        messages.send(player, "remove".equals(actionId) ? "pshop.trust-removed" : "pshop.trust-added",
                                MessageBundle.unparsed("player", name));
                    } else {
                        messages.send(player, "common.action-failed", MessageBundle.unparsed("code", res.code()));
                    }
                }
        );
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onContainerClose(org.bukkit.event.inventory.InventoryCloseEvent event) {
        Location loc = event.getInventory().getLocation();
        if (loc == null) return;
        Block b = loc.getBlock();
        if (shops.findAt(b) != null) {
            shops.syncLiveStock(b);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        shops.onChunkLoad(event.getWorld().getName(), event.getChunk().getX(), event.getChunk().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        // Flush live container stock before chunk unloads so offline cachedStock stays accurate!
        var world = event.getWorld();
        for (PlayerShopService.PlayerShop shop : shops.shopsInChunk(world.getName(), event.getChunk().getX(), event.getChunk().getZ())) {
            shops.syncLiveStock(world.getBlockAt(shop.blockX(), shop.blockY(), shop.blockZ()));
        }
        shops.onChunkUnload(world.getName(), event.getChunk().getX(), event.getChunk().getZ());
    }
}
