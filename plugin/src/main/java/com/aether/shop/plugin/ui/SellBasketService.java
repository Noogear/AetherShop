package com.aether.shop.plugin.ui;

import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.MarginalItem;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.gui.reactive.EphemeralStagingWidget;
import com.aether.item.InventoryOps;
import com.aether.item.ItemSignature;
import com.aether.config.paper.MessageBundle;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.tx.TransactionPipeline;
import com.aether.shop.plugin.util.ShopMath;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Drop-in Sell Basket powered by {@link EphemeralStagingWidget} + {@link WorthPacketOverlay}.
 *
 * <p>Features:
 * <ul>
 *   <li>Live marginal pricing + BuyOrder priority routing preview as items are dropped in;</li>
 *   <li>Client-side Netty Worth Lore overlay active ONLY while the basket is open;</li>
 *   <li>100% crash/disconnect/close item return (overflow -> durable SQLite {@link EscrowService}).</li>
 * </ul>
 */
public final class SellBasketService implements Listener, AutoCloseable {

    private static final int ROWS = 6;
    private static final int STAGING_SLOTS = 45;
    private static final int SLOT_FILL_INV = 45;
    private static final int SLOT_CONFIRM = 49;
    private static final int SLOT_CANCEL = 53;

    private final Plugin plugin;
    private final EphemeralStagingWidget staging;
    private final MarketService market;
    private final TransactionPipeline pipeline;
    private final @Nullable BuyOrderService buyOrders;
    private final EscrowService escrow;
    private final @Nullable WorthPacketOverlay worthOverlay;
    private final MessageBundle messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;

    public SellBasketService(
            Plugin plugin,
            MarketService market,
            TransactionPipeline pipeline,
            @Nullable BuyOrderService buyOrders,
            EscrowService escrow,
            @Nullable WorthPacketOverlay worthOverlay,
            MessageBundle messages,
            Supplier<EconomyLedgerService> ledgerSupplier
    ) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.market = Objects.requireNonNull(market, "market");
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.buyOrders = buyOrders;
        this.escrow = Objects.requireNonNull(escrow, "escrow");
        this.worthOverlay = worthOverlay;
        this.messages = Objects.requireNonNull(messages, "messages");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.staging = new EphemeralStagingWidget(plugin);
        if (plugin.getServer() != null) {
            plugin.getServer().getPluginManager().registerEvents(this, plugin);
        }
    }

    public void open(Player player) {
        if (player == null || !player.isOnline()) return;
        if (worthOverlay != null) {
            worthOverlay.attachViewer(player.getUniqueId(), messages.resolveLocale(player));
        }
        staging.open(
                player,
                messages.render(player, "basket.title"),
                ROWS,
                this::isSellableItem,
                new EphemeralStagingWidget.SessionCallbacks() {
                    @Override
                    public void onStageChanged(Player p, Inventory inv, List<ItemStack> staged) {
                        renderControls(p, inv, staged);
                    }

                    @Override
                    public void onControlClick(Player p, Inventory inv, int slot, List<ItemStack> staged) {
                        if (slot == SLOT_FILL_INV) {
                            pullSellableFromInventory(p, inv);
                        } else if (slot == SLOT_CONFIRM) {
                            confirmSell(p, inv);
                        } else if (slot == SLOT_CANCEL) {
                            p.closeInventory();
                        }
                    }

                    @Override
                    public void onOverflowEscrow(UUID playerId, List<ItemStack> unreturnedItems) {
                        for (ItemStack s : unreturnedItems) {
                            if (s != null && !s.getType().isAir() && s.getAmount() > 0) {
                                escrow.depositItem(playerId, s.asOne(), s.getAmount(), "SELL_BASKET_RETURN");
                            }
                        }
                    }
                }
        );
        // staging.open() already calls player.openInventory(inv), which sends the full WINDOW_ITEMS
        // packet (container + player inventory slots) after the overlay viewer is attached. Calling
        // player.updateInventory() here would trigger a duplicate full window refresh.
    }

    private boolean isSellableItem(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) return false;
        if (market.catalog().findMatching(stack).stream().anyMatch(ShopDsl.ProductSpec::canSell)) return true;
        if (buyOrders != null && buyOrders.bestUnitPriceMinor(BuyOrderService.canonicalOrderSignature(stack)) > 0L) {
            return true;
        }
        return false;
    }

    private void pullSellableFromInventory(Player player, Inventory basket) {
        var pinv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack item = pinv.getItem(i);
            if (item == null || item.getType().isAir() || !isSellableItem(item)) continue;
            int freeSlot = findEmptyStagingSlot(basket);
            if (freeSlot < 0) break;
            basket.setItem(freeSlot, item.clone());
            pinv.setItem(i, null);
        }
        List<ItemStack> staged = new ArrayList<>();
        for (int i = 0; i < STAGING_SLOTS; i++) {
            ItemStack s = basket.getItem(i);
            if (s != null && !s.getType().isAir()) staged.add(s);
        }
        renderControls(player, basket, staged);
    }

    private static int findEmptyStagingSlot(Inventory basket) {
        for (int i = 0; i < STAGING_SLOTS; i++) {
            ItemStack s = basket.getItem(i);
            if (s == null || s.getType().isAir()) return i;
        }
        return -1;
    }

    private void confirmSell(Player player, Inventory inv) {
        List<ItemStack> drained = staging.drainAndSettle(inv);
        if (drained.isEmpty()) {
            messages.send(player, "basket.empty");
            return;
        }
        List<ItemStack> unsold = new ArrayList<>();
        TransactionPipeline.QuickSellSummary summary = pipeline.settleStagedSell(player, TxChannel.SELL_BASKET, drained, unsold);
        // Return any unsold remainders safely
        for (ItemStack rem : unsold) {
            if (rem == null || rem.getType().isAir()) continue;
            int overflow = InventoryOps.giveOrOverflow(player.getInventory(), rem.asOne(), rem.getAmount());
            if (overflow > 0) {
                escrow.depositItem(player.getUniqueId(), rem.asOne(), overflow, "SELL_BASKET_UNSOLD");
            }
        }
        detachAndRefresh(player);
        player.closeInventory();

        if (summary.soldItems() <= 0) {
            messages.send(player, "basket.nothing-sold");
            return;
        }
        StringBuilder payoutText = new StringBuilder();
        EconomyLedgerService ledger = ledgerSupplier.get();
        for (var e : summary.payouts().entrySet()) {
            if (!payoutText.isEmpty()) payoutText.append(" <dark_gray>+ ");
            CurrencySpec spec = ledger != null ? ledger.currencies().find(e.getKey().key()).orElse(null) : null;
            String sym = spec != null ? spec.symbol() : "";
            int scale = spec != null ? spec.scale() : 2;
            payoutText.append("<gold>").append(sym).append(MoneyMath128.formatMinor(e.getValue(), scale));
        }
        String boNote = summary.buyOrderItems() > 0
                ? messages.raw(player, "shop.quick-sell-bo-note").replace("{bo_count}", String.valueOf(summary.buyOrderItems()))
                : "";
        messages.send(player, "basket.settled",
                MessageBundle.unparsed("count", summary.soldItems()),
                MessageBundle.parsed("payout", payoutText.toString()),
                MessageBundle.parsed("bo_note", boNote));
    }

    private void renderControls(Player player, Inventory inv, List<ItemStack> staged) {
        ItemStack filler = makeIcon(Material.GRAY_STAINED_GLASS_PANE, Component.text(" "), List.of());
        for (int i = STAGING_SLOTS; i < ROWS * 9; i++) {
            inv.setItem(i, filler);
        }

        inv.setItem(SLOT_FILL_INV, makeIcon(
                Material.HOPPER,
                messages.render(player, "basket.fill-name"),
                List.of(messages.render(player, "basket.fill-lore-1"), messages.render(player, "basket.fill-lore-2"))
        ));

        // Live preview quote (pure, zero side effects!)
        List<Component> confirmLore = new ArrayList<>();
        if (staged.isEmpty()) {
            confirmLore.add(messages.render(player, "basket.empty-btn-lore-1"));
            confirmLore.add(messages.render(player, "basket.empty-btn-lore-2"));
            inv.setItem(SLOT_CONFIRM, makeIcon(Material.GRAY_DYE, messages.render(player, "basket.empty-btn-name"), confirmLore));
        } else {
            int totalQty = 0;
            int boQty = 0;
            Map<CurrencyId, Long> estPayouts = new LinkedHashMap<>();
            List<MarginalItem> serverBatch = new ArrayList<>();
            EconomyLedgerService ledger = ledgerSupplier.get();

            for (int i = 0; i < staged.size(); i++) {
                ItemStack s = staged.get(i);
                totalQty += s.getAmount();
                if (buyOrders != null && market.config().sellBasketPreferBuyOrders()) {
                    ItemSignature sig = BuyOrderService.canonicalOrderSignature(s);
                    long bestBo = buyOrders.bestUnitPriceMinor(sig);
                    var hint = market.worthSnapshot().get(sig);
                    long serverUnit = (hint != null && !hint.buyOrderPreferred()) ? hint.unitSellMinor() : 0L;
                    if (bestBo > serverUnit && ledger != null) {
                        CurrencySpec primary = ledger.currencies().find(market.config().defaultCurrency()).orElse(null);
                        if (primary != null) {
                            long gross = ShopMath.multiplyClamped(bestBo, s.getAmount());
                            long tax = MoneyMath128.multiplyDiv(gross, Math.round(market.config().buyOrdersMarketTaxRate() * MoneyMath128.ONE), MoneyMath128.ONE, MoneyMath128.Rounding.FLOOR);
                            estPayouts.merge(primary.id(), Math.max(0L, gross - tax), Long::sum);
                            boQty += s.getAmount();
                            continue;
                        }
                    }
                }
                serverBatch.add(new MarginalItem(i, s.asOne(), s.getAmount()));
            }
            if (!serverBatch.isEmpty()) {
                var quote = market.quoteBatch(TradeSide.SELL, TxChannel.SELL_BASKET, player.getUniqueId(), serverBatch);
                for (var line : quote.lines()) {
                    if (line.netMinor() > 0L) estPayouts.merge(line.currency(), line.netMinor(), Long::sum);
                    if (line.overflowCurrency() != null && line.overflowMinor() > 0L) {
                        estPayouts.merge(line.overflowCurrency(), line.overflowMinor(), Long::sum);
                    }
                }
            }

            confirmLore.add(messages.renderArgs(player, "basket.confirm-total", "count", totalQty));
            if (boQty > 0) {
                confirmLore.add(messages.renderArgs(player, "basket.confirm-bo-note", "count", boQty));
            }
            confirmLore.add(messages.render(player, "basket.confirm-payout-header"));
            for (var e : estPayouts.entrySet()) {
                CurrencySpec spec = ledger != null ? ledger.currencies().find(e.getKey().key()).orElse(null) : null;
                String sym = spec != null ? spec.symbol() : "";
                int scale = spec != null ? spec.scale() : 2;
                String name = spec != null ? spec.displayName() : e.getKey().key();
                confirmLore.add(messages.renderArgs(player, "basket.confirm-payout-line",
                        "amount", sym + MoneyMath128.formatMinor(e.getValue(), scale),
                        "currency", name));
            }
            confirmLore.add(Component.empty());
            confirmLore.add(messages.render(player, "basket.confirm-hint"));
            inv.setItem(SLOT_CONFIRM, makeIcon(Material.EMERALD, messages.render(player, "basket.confirm-name"), confirmLore));
        }

        inv.setItem(SLOT_CANCEL, makeIcon(
                Material.BARRIER,
                messages.render(player, "basket.cancel-name"),
                List.of(messages.render(player, "basket.cancel-lore-1"), messages.render(player, "basket.cancel-lore-2"))
        ));
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player player) {
            detachAndRefresh(player);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        if (worthOverlay != null) {
            worthOverlay.detachViewer(event.getPlayer().getUniqueId());
        }
    }

    private void detachAndRefresh(Player player) {
        if (worthOverlay != null) {
            worthOverlay.detachViewer(player.getUniqueId());
            if (player.isOnline() && plugin.isEnabled()) {
                player.getScheduler().run(plugin, _ -> {
                    if (player.isOnline()) player.updateInventory();
                }, null);
            }
        }
    }

    private static ItemStack makeIcon(Material mat, Component name, List<Component> lore) {
        ItemStack item = new ItemStack(mat);
        var meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(name.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE));
            if (!lore.isEmpty()) {
                List<Component> lines = new ArrayList<>(lore.size());
                for (Component c : lore) lines.add(c.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE));
                meta.lore(lines);
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    @Override
    public void close() {
        staging.close();
    }
}
