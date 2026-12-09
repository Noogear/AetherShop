package com.aether.shop.plugin.storage;

import com.aether.database.AetherDatabase;
import com.aether.database.DatabaseConfig;
import com.aether.database.SchemaMigration;
import com.aether.database.SchemaMigrator;
import com.aether.database.TableRepo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * Dedicated SQLite WAL database for AetherShop ({@code AetherShop/data/shop.db}).
 * Completely decoupled from {@code AetherEconomy}'s ledger writer thread to prevent lock contention.
 */
public final class ShopDatabase implements AutoCloseable {
    private final AetherDatabase db;

    public final TableRepo<ShopTables.MarketStateRow, String> marketState;
    public final TableRepo<ShopTables.MarketCandleRow, MarketCandleRowTable.Key> marketCandles;
    public final TableRepo<ShopTables.PlayerLimitRow, PlayerLimitRowTable.Key> playerLimits;
    public final TableRepo<ShopTables.CustomVarRow, CustomVarRowTable.Key> customVars;
    public final TableRepo<ShopTables.RotationRow, String> rotations;
    public final TableRepo<ShopTables.ContractRow, String> contracts;
    public final TableRepo<ShopTables.PlayerShopRow, UUID> playerShops;
    public final TableRepo<ShopTables.AuctionRow, UUID> auctions;
    public final TableRepo<ShopTables.BuyOrderRow, UUID> buyOrders;
    public final TableRepo<ShopTables.EscrowRow, UUID> escrow;

    public ShopDatabase(Path dataDir) throws Exception {
        Path dbDir = dataDir.resolve("data");
        Files.createDirectories(dbDir);
        DatabaseConfig cfg = DatabaseConfig.sqlite("shop.db", "aethershop_")
                .withSqliteForeignKeys(false);
        this.db = new AetherDatabase(dbDir, cfg, "AetherShop");
        this.db.initialize();

        SchemaMigrator.migrate(this.db, "aethershop_core", List.of(SchemaMigration.of(1, tx -> tx.ensureTables(
                MarketStateRowTable.INSTANCE,
                MarketCandleRowTable.INSTANCE,
                PlayerLimitRowTable.INSTANCE,
                CustomVarRowTable.INSTANCE,
                RotationRowTable.INSTANCE,
                ContractRowTable.INSTANCE,
                PlayerShopRowTable.INSTANCE,
                AuctionRowTable.INSTANCE,
                BuyOrderRowTable.INSTANCE,
                EscrowRowTable.INSTANCE
        ))));

        this.marketState = db.repo(MarketStateRowTable.INSTANCE);
        this.marketCandles = db.repo(MarketCandleRowTable.INSTANCE);
        this.playerLimits = db.repo(PlayerLimitRowTable.INSTANCE);
        this.customVars = db.repo(CustomVarRowTable.INSTANCE);
        this.rotations = db.repo(RotationRowTable.INSTANCE);
        this.contracts = db.repo(ContractRowTable.INSTANCE);
        this.playerShops = db.repo(PlayerShopRowTable.INSTANCE);
        this.auctions = db.repo(AuctionRowTable.INSTANCE);
        this.buyOrders = db.repo(BuyOrderRowTable.INSTANCE);
        this.escrow = db.repo(EscrowRowTable.INSTANCE);
    }

    public AetherDatabase raw() {
        return db;
    }

    @Override
    public void close() {
        db.close();
    }
}
