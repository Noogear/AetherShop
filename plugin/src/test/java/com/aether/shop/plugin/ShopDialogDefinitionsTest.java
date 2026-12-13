package com.aether.shop.plugin;

import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlDocument;
import com.aether.dialog.DialogRegistry;
import com.aether.shop.plugin.ui.ShopDialogHost;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ShopDialogDefinitionsTest {
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{[a-zA-Z0-9_.-]+\\}");

    @TempDir Path directory;
    @TempDir Path langRoot;

    @Test void packagedDialogDefinitionsCompileAsOneSnapshotWithFullTranslations() throws Exception {
        var messages = MessageBundle.loadDefault(ShopBootstrapModules.createConfigManager(), langRoot,
                name -> ShopDialogDefinitionsTest.class.getResourceAsStream("/" + name), "zh_CN",
                "lang/zh_CN.yml", "lang/en_US.yml");
        assertTrue(messages.loadedLocales().contains(Locale.SIMPLIFIED_CHINESE), "zh_CN must be seeded and loaded");
        assertTrue(messages.loadedLocales().contains(Locale.US), "en_US must be seeded and loaded");
        var registry = new DialogRegistry(messages);
        try (var ignored = registry.registerValidationStubs(
                List.of("shop:submit", "shop:cancel"),
                List.of("shop:quick-buttons"),
                List.of("shop:pricing-modes", "shop:currencies"))) {
            for (String id : ShopDialogHost.IDS) {
                String file = id + ".yml";
                try (var resource = ShopDialogDefinitionsTest.class.getResourceAsStream("/dialogs/shop/" + file)) {
                    assertNotNull(resource, file);
                    Files.copy(resource, directory.resolve(file));
                }
                registry.requireDialog(id);
            }
            var result = registry.reload(directory);
            assertFalse(result.hasErrors(), result::formatAll);
            assertFalse(result.formatAll().contains("Missing translation"), result::formatAll);
            assertEquals(21, ShopDialogHost.IDS.size());
            assertNotNull(registry.compiled("trade_quantity"));
        }
    }

    @Test void zhCnAndEnUsBundlesHaveFullKeyAndPlaceholderParity() throws Exception {
        YamlDocument zh = loadYaml("/lang/zh_CN.yml");
        YamlDocument en = loadYaml("/lang/en_US.yml");
        Set<String> zhKeys = zh.leafKeys();
        Set<String> enKeys = en.leafKeys();
        Set<String> missingInEn = new TreeSet<>(zhKeys);
        missingInEn.removeAll(enKeys);
        Set<String> extraInEn = new TreeSet<>(enKeys);
        extraInEn.removeAll(zhKeys);
        assertTrue(missingInEn.isEmpty(), "Keys missing in en_US.yml: " + missingInEn);
        assertTrue(extraInEn.isEmpty(), "Extra keys in en_US.yml: " + extraInEn);

        for (String key : zhKeys) {
            if (zh.isString(key)) {
                assertTrue(en.isString(key), "Expected string in en_US.yml for key: " + key);
                Set<String> zhPh = placeholders(zh.getString(key, ""));
                Set<String> enPh = placeholders(en.getString(key, ""));
                assertEquals(zhPh, enPh, "Placeholder mismatch for key: " + key);
            }
        }
    }

    private static YamlDocument loadYaml(String resourcePath) throws Exception {
        try (var in = ShopDialogDefinitionsTest.class.getResourceAsStream(resourcePath)) {
            assertNotNull(in, "Missing resource: " + resourcePath);
            return YamlDocument.load(new InputStreamReader(in, StandardCharsets.UTF_8), resourcePath);
        }
    }

    private static Set<String> placeholders(String text) {
        Set<String> out = new TreeSet<>();
        Matcher m = PLACEHOLDER_PATTERN.matcher(text);
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }
}
