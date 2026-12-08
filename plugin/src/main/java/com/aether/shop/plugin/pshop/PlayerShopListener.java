package com.aether.shop.plugin.pshop;

import com.aether.economy.MoneyMath128;
import com.aether.economy.MoneyMath128.Rounding;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.pricing.PricingEngineSPI;
import com.aether.economy.pricing.PricingEngineSPI.MarginalItem;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.economy.ledger.TxChannel;
import com.aether.shop.plugin.util.ShopMath;
import com.aether.text.AetherText;
import com.aether.prompt.AetherDialogs;
import com.aether.prompt.DialogAdapter;
import com.aether.prompt.DialogAdapter.DialogOptions;
import com.aether.prompt.DialogAdapter.FormField;
import com.aether.prompt.DialogAdapter.NumberRangeField;
import com.aether.prompt.DialogAdapter.QuickAction;
import com.aether.prompt.DialogAdapter.SelectField;
import com.aether.prompt.DialogAdapter.SelectOption;
import com.aether.prompt.DialogAdapter.TextField;
import com.aether.shop.plugin.market.MarketService;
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
    private final Supplier<EconomyLedgerService> ledgerSupplier;

    public PlayerShopListener(
            Plugin plugin,
            PlayerShopService shops,
            MarketService market,
            Supplier<EconomyLedgerService> ledgerSupplier
    ) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.shops = Objects.requireNonNull(shops, "shops");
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
                player.sendMessage(AetherText.render("<gray>[箱子商店] <white>潜行+右键可打开商店管理面板，直接右键箱子可补货。"));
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
            player.sendMessage(AetherText.render("<red>当前没有可用于玩家交易的货币。"));
            return;
        }

        CurrencySpec primary = payable.getFirst();
        long marketAnchorMinor = estimateMarketPriceMinor(prototype, primary);
        String defaultPrice = MoneyMath128.formatMinor(Math.max(1L, marketAnchorMinor), primary.scale());

        List<SelectOption> currencyOpts = new ArrayList<>();
        for (int i = 0; i < payable.size(); i++) {
            CurrencySpec s = payable.get(i);
            currencyOpts.add(new SelectOption(s.id().key(), AetherText.render(s.symbol() + " " + s.displayName()), i == 0));
        }

        List<FormField> fields = List.of(
                new TextField("price", AetherText.render("<gold>单价 (支持 10k / 1.5万)"), defaultPrice, 32),
                new SelectField("mode", AetherText.render("<aqua>交易模式"), List.of(
                        new SelectOption("SELL", AetherText.render("<green>出售给玩家"), true),
                        new SelectOption("BUY", AetherText.render("<yellow>从玩家收购"), false)
                )),
                new SelectField("currency", AetherText.render("<gold>结算货币"), currencyOpts)
        );
        List<QuickAction> presets = List.of(
                new QuickAction("m90", AetherText.render("<green>官价 -10%")),
                new QuickAction("m100", AetherText.render("<gold>跟随官价")),
                new QuickAction("m110", AetherText.render("<yellow>官价 +10%"))
        );

        DialogOptions opts = DialogOptions.DEFAULT
                .withColumns(3)
                .withItemPreview(prototype, AetherText.render("<gray>参考官价: <gold>" + primary.symbol() + defaultPrice));

        AetherDialogs.nativeDialogs().showActionForm(
                plugin, player,
                AetherText.render("<gradient:#34d399:#38bdf8><bold>创建箱子商店</bold></gradient>"),
                AetherText.render("<gray>3 秒完成定价 · 支持点击下方官价锚点直接创建"),
                fields, presets,
                AetherText.render("<green>确认创建"),
                AetherText.render("<red>取消"),
                opts,
                (actionId, values) -> {
                    String currencyKey = String.valueOf(values.getOrDefault("currency", primary.id().key()));
                    CurrencySpec chosen = ledger.currencies().find(currencyKey).orElse(null);
                    if (chosen == null || !chosen.payable()) chosen = primary;
                    int mode = "BUY".equalsIgnoreCase(String.valueOf(values.get("mode")))
                            ? PlayerShopService.MODE_BUYING : PlayerShopService.MODE_SELLING;

                    long priceMinor;
                    if ("m90".equals(actionId)) {
                        priceMinor = Math.max(1L, MoneyMath128.multiplyDiv(marketAnchorMinor, 90L, 100L, Rounding.HALF_UP));
                    } else if ("m100".equals(actionId)) {
                        priceMinor = Math.max(1L, marketAnchorMinor);
                    } else if ("m110".equals(actionId)) {
                        priceMinor = Math.max(1L, MoneyMath128.multiplyDiv(marketAnchorMinor, 110L, 100L, Rounding.HALF_UP));
                    } else {
                        String raw = String.valueOf(values.getOrDefault("price", defaultPrice));
                        var parsed = ShopMath.parsePriceMinor(raw, chosen.scale());
                        if (parsed.isEmpty() || parsed.getAsLong() <= 0L) {
                            player.sendMessage(AetherText.render("<red>无效价格: " + raw));
                            return;
                        }
                        priceMinor = parsed.getAsLong();
                    }

                    final CurrencySpec finalCurrency = chosen;
                    final long finalPrice = priceMinor;
                    Bukkit.getRegionScheduler().execute(plugin, block.getLocation(), () -> {
                        var res = shops.createShop(player, block, prototype, mode, finalCurrency.id().key(), finalPrice);
                        player.getScheduler().run(plugin, _ -> {
                            if (res.success()) {
                                player.sendMessage(AetherText.render(
                                        "<green>✔ 商店创建成功！单价 <gold>" + finalCurrency.symbol()
                                        + MoneyMath128.formatMinor(finalPrice, finalCurrency.scale())
                                ));
                            } else {
                                player.sendMessage(AetherText.render("<red>✖ 创建失败: <gray>" + res.code()));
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
        List<FormField> fields = List.of(
                new NumberRangeField("qty", AetherText.render("<aqua>交易数量"), 1f, Math.max(2f, maxSlider), 1f, 1f)
        );
        List<QuickAction> presets = List.of(
                new QuickAction("q1", AetherText.render("<white>x1")),
                new QuickAction("q16", AetherText.render("<white>x16")),
                new QuickAction("q64", AetherText.render("<gold>x64")),
                new QuickAction("qall", AetherText.render("<green>全部"))
        );

        DialogOptions opts = DialogOptions.DEFAULT
                .withColumns(4)
                .withItemPreview(shop.prototype(), AetherText.render(
                        (selling ? "<green>出售单价: " : "<yellow>收购单价: ") + "<gold>" + unitPriceStr
                        + " <dark_gray>| <gray>当前库存: <white>" + shop.cachedStock()
                ));

        AetherDialogs.nativeDialogs().showActionForm(
                plugin, player,
                AetherText.render(selling ? "<green><bold>购买玩家商品</bold>" : "<yellow><bold>向玩家出售物品</bold>"),
                AetherText.render("<gray>选择数量或点击下方快捷按钮直接成交"),
                fields, presets,
                AetherText.render("<green>确认交易"),
                AetherText.render("<gray>关闭"),
                opts,
                (actionId, values) -> {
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
        boolean admin = player.hasPermission("aethershop.admin");

        List<FormField> fields = List.of(
                new TextField("price", AetherText.render("<gold>新单价"), currentStr, 32)
        );
        List<QuickAction> actions = List.of(
                new QuickAction("toggle", AetherText.render(
                        shop.tradeMode() == PlayerShopService.MODE_SELLING ? "<yellow>切换为收购模式" : "<green>切换为出售模式")),
                new QuickAction("trust", AetherText.render("<aqua>管理信任成员 (" + shop.trustedUuids().size() + ")")),
                new QuickAction("delete", AetherText.render("<red>拆除商店"))
        );

        AetherDialogs.nativeDialogs().showActionForm(
                plugin, player,
                AetherText.render("<aqua><bold>箱子商店管理</bold>"),
                AetherText.render("<gray>修改单价、切换收售模式、管理信任成员或拆除商店"),
                fields, actions,
                AetherText.render("<green>保存新单价"),
                AetherText.render("<gray>关闭"),
                DialogOptions.DEFAULT.withColumns(3).withItemPreview(shop.prototype(), null),
                (actionId, values) -> {
                    if ("toggle".equals(actionId)) {
                        var res = shops.toggleMode(player, shop.shopId(), admin);
                        player.sendMessage(AetherText.render(res.success() ? "<green>✔ 已切换收售模式。" : "<red>✖ 操作失败: " + res.code()));
                        return;
                    }
                    if ("trust".equals(actionId)) {
                        openTrustDialog(player, shop, admin);
                        return;
                    }
                    if ("delete".equals(actionId)) {
                        var res = shops.deleteShop(player, shop.shopId(), admin);
                        player.sendMessage(AetherText.render(res.success() ? "<yellow>✔ 已拆除箱子商店。" : "<red>✖ 操作失败: " + res.code()));
                        return;
                    }
                    String raw = String.valueOf(values.getOrDefault("price", currentStr));
                    var parsed = ShopMath.parsePriceMinor(raw, scale);
                    if (parsed.isEmpty() || parsed.getAsLong() <= 0L) {
                        player.sendMessage(AetherText.render("<red>无效价格: " + raw));
                        return;
                    }
                    var res = shops.reprice(player, shop.shopId(), parsed.getAsLong(), admin);
                    player.sendMessage(AetherText.render(res.success() ? "<green>✔ 已更新单价。" : "<red>✖ 修改失败: " + res.code()));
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
                    String extra = res.escrowed() > 0 ? " <yellow>(背包已满，" + res.escrowed() + " 个已存入 /escrow)" : "";
                    player.sendMessage(AetherText.render(
                            "<green>✔ 交易成功！数量 <white>x" + res.qty() + " <gray>| 总额 <gold>" + total + extra
                    ));
                } else {
                    player.sendMessage(AetherText.render("<red>✖ 交易失败: <gray>" + res.code()));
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
            p.sendMessage(AetherText.render("<red>你不能破坏他人的箱子商店！"));
            return;
        }
        if (!p.isSneaking()) {
            event.setCancelled(true);
            p.sendMessage(AetherText.render("<yellow>请潜行破坏以拆除该箱子商店。"));
            return;
        }
        shops.deleteShop(p, shop.shopId(), admin);
        p.sendMessage(AetherText.render("<yellow>已拆除该箱子商店。"));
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
                event.getPlayer().sendMessage(AetherText.render("<red>禁止在他人的箱子商店旁拼接大箱子！"));
                return;
            }
        }
    }

    private void openTrustDialog(Player player, PlayerShopService.PlayerShop shop, boolean admin) {
        StringBuilder curNames = new StringBuilder();
        for (UUID u : shop.trustedUuids()) {
            if (!curNames.isEmpty()) curNames.append(", ");
            var op = Bukkit.getOfflinePlayer(u);
            curNames.append(op.getName() != null ? op.getName() : u.toString().substring(0, 8));
        }
        AetherDialogs.nativeDialogs().showActionForm(
                plugin, player,
                AetherText.render("<aqua><bold>信任成员管理</bold>"),
                AetherText.render("<gray>当前信任成员: <white>" + (curNames.isEmpty() ? "无" : curNames)),
                List.of(new TextField("target", AetherText.render("<gold>玩家名称"), "", 32)),
                List.of(new QuickAction("remove", AetherText.render("<red>移除该成员"))),
                AetherText.render("<green>添加信任成员"),
                AetherText.render("<gray>返回"),
                DialogOptions.DEFAULT.withColumns(1),
                (actionId, values) -> {
                    String name = String.valueOf(values.getOrDefault("target", "")).trim();
                    if (name.isEmpty()) return;
                    Player online = Bukkit.getPlayerExact(name);
                    UUID targetId = online != null ? online.getUniqueId() : Bukkit.getOfflinePlayer(name).getUniqueId();
                    var res = "remove".equals(actionId)
                            ? shops.removeTrusted(player, shop.shopId(), targetId, admin)
                            : shops.addTrusted(player, shop.shopId(), targetId, admin);
                    player.sendMessage(AetherText.render(res.success()
                            ? ("remove".equals(actionId) ? "<yellow>✔ 已移除信任成员 " + name : "<green>✔ 已添加信任成员 " + name)
                            : "<red>✖ 操作失败: " + res.code()));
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
