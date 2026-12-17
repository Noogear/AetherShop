package com.aether.shop.plugin;

import com.aether.kernel.AetherPlugin;
import com.aether.kernel.ReloadReport;

import java.util.List;

/**
 * AetherShop — Modern Paper 26.3 / Java 25 OneBlock Dynamic Economy &amp; Shop Ecosystem.
 *
 * <p>Thin {@link AetherPlugin} component entrypoint delegating assembly to {@link ShopBootstrapModules}.
 */
public final class AetherShopPlugin extends AetherPlugin {

    @Override
    protected List<Object> components() {
        return List.of(new ShopBootstrapModules(this));
    }

    public void reloadPlugin() {
        var report = reloader().reloadSync();
        if (report instanceof ReloadReport.Failure fail) {
            throw new IllegalStateException("AetherShop reload failed in module '" + fail.failedModuleId() + "': " + fail.message(), fail.cause());
        }
    }
}
