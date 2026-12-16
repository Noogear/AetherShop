package com.aether.shop.plugin.tx;

import com.aether.shop.plugin.tx.ShopActionRegistry.Change;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ShopActionRegistryTest {
    @Test void parseShopVar() {
        assertEquals(new Change(true, "price", 0.25, "daily 06:00"), Change.parse(" ADD  price  0.25 daily 06:00 "));
        assertEquals(new Change(false, "price", -4, ""), Change.parse("set price -4"));
        for (String bad : new String[]{"add price", "add price NaN", "set price Infinity", "multiply price 1"}) {
            assertNull(Change.parse(bad));
        }
    }
}
