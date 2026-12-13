package com.aether.shop.plugin;

import com.aether.kernel.AetherPlugin;
import com.aether.kernel.ModuleGraph;
import com.aether.kernel.ReloadReport;

/**
 * AetherShop — Modern Paper 26.3 / Java 25 OneBlock Dynamic Economy &amp; Shop Ecosystem.
 *
 * <p>Thin {@link AetherPlugin} microkernel entrypoint delegating module assembly to {@link ShopBootstrapModules}.
 */
public final class AetherShopPlugin extends AetherPlugin {

    @Override
    protected void installModules(ModuleGraph graph) {
        ShopBootstrapModules modules = new ShopBootstrapModules(this);
        graph.addModule("configuration", modules::startConfiguration);
        graph.addModule("storage", modules::startStorage, "configuration");
        graph.addModule("market", modules::startMarket, "storage");
        graph.addModule("commerce", modules::startCommerce, "market");
        graph.addModule("playershops", modules::startPlayerShops, "commerce");
        graph.addModule("interface", modules::startInterface, "playershops");
        graph.addModule("tasks", modules::startTasks, "interface");
    }

    public void reloadPlugin() {
        var report = reloader().reloadSync();
        if (report instanceof ReloadReport.Failure fail) {
            throw new IllegalStateException("AetherShop reload failed in module '" + fail.failedModuleId() + "': " + fail.message(), fail.cause());
        }
    }
}
