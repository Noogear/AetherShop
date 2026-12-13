package com.aether.shop.plugin.config;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.node.ConfigDocument;
import com.aether.config.node.ConfigNode;
import com.aether.config.yaml.YamlFormat;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure {@code aether-config} ({@link YamlFormat} + {@link ConfigDocument}) YAML document wrapper
 * with configurable path separator (default {@code '.'}; ASCII US {@code 31} for EMC override keys
 * containing {@code ':'} and {@code '.'}). Zero Bukkit {@code YamlConfiguration} dependency.
 */
public final class ShopYamlDoc {
    private static final YamlFormat YAML = YamlFormat.create();

    private final Map<String, Object> root;
    private final char separator;

    private ShopYamlDoc(Map<String, Object> root, char separator) {
        this.root = root;
        this.separator = separator;
    }

    public static ShopYamlDoc empty() {
        return new ShopYamlDoc(new LinkedHashMap<>(), '.');
    }

    public static ShopYamlDoc empty(char separator) {
        return new ShopYamlDoc(new LinkedHashMap<>(), separator);
    }

    public static ShopYamlDoc load(Path file) throws IOException {
        return load(file, '.');
    }

    public static ShopYamlDoc load(Path file, char separator) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return empty(separator);
        }
        String content = Files.readString(file, StandardCharsets.UTF_8);
        return parse(file.toString(), new StringReader(content), separator);
    }

    public static ShopYamlDoc loadOrEmpty(@Nullable Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return empty();
        }
        try {
            return load(file, '.');
        } catch (IOException ignored) {
            return empty();
        }
    }

    public static ShopYamlDoc load(Reader reader, String sourceName) throws IOException {
        return parse(sourceName, reader, '.');
    }

    private static ShopYamlDoc parse(String sourceName, Reader reader, char separator) throws IOException {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        ConfigNode.MapNode parsed = YAML.parse(sourceName, reader, diag);
        if (diag.hasErrors()) {
            throw new IOException("Invalid YAML in " + sourceName + ": " + diag.entries());
        }
        Object raw = parsed.rawValue();
        return new ShopYamlDoc(raw instanceof Map<?, ?> m ? toMutableMap(m) : new LinkedHashMap<>(), separator);
    }

    public Map<String, Object> rawMap() {
        return root;
    }

    public Set<String> keys() {
        return Collections.unmodifiableSet(root.keySet());
    }

    public Set<String> leafKeys() {
        Set<String> out = new TreeSet<>();
        collectLeafKeys("", root, out);
        return out;
    }

    private void collectLeafKeys(String prefix, Map<?, ?> map, Set<String> out) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            String full = prefix.isEmpty() ? key : prefix + separator + key;
            Object val = entry.getValue();
            if (val instanceof Map<?, ?> nested) {
                collectLeafKeys(full, nested, out);
            } else {
                out.add(full);
            }
        }
    }

    public boolean contains(String path) {
        if (path == null || path.isEmpty()) return false;
        List<String> parts = splitPath(path, separator);
        Map<?, ?> cur = root;
        for (int i = 0; i < parts.size() - 1; i++) {
            Object next = cur.get(parts.get(i));
            if (!(next instanceof Map<?, ?> m)) return false;
            cur = m;
        }
        return cur.containsKey(parts.getLast());
    }

    public @Nullable Object get(String path) {
        if (path == null || path.isEmpty()) return null;
        List<String> parts = splitPath(path, separator);
        Map<?, ?> cur = root;
        for (int i = 0; i < parts.size() - 1; i++) {
            Object next = cur.get(parts.get(i));
            if (!(next instanceof Map<?, ?> m)) return null;
            cur = m;
        }
        return cur.get(parts.getLast());
    }

    @SuppressWarnings("unchecked")
    public void set(String path, @Nullable Object value) {
        Objects.requireNonNull(path, "path");
        List<String> parts = splitPath(path, separator);
        Map<String, Object> cur = root;
        for (int i = 0; i < parts.size() - 1; i++) {
            String seg = parts.get(i);
            Object next = cur.get(seg);
            if (next instanceof Map<?, ?> existing) {
                if (existing instanceof LinkedHashMap<?, ?>) {
                    cur = (Map<String, Object>) existing;
                } else {
                    Map<String, Object> mutable = toMutableMap(existing);
                    cur.put(seg, mutable);
                    cur = mutable;
                }
            } else {
                if (value == null) return;
                Map<String, Object> created = new LinkedHashMap<>();
                cur.put(seg, created);
                cur = created;
            }
        }
        String leaf = parts.getLast();
        if (value == null) {
            cur.remove(leaf);
        } else {
            cur.put(leaf, deepCopyMutable(value));
        }
    }

    @SuppressWarnings("unchecked")
    public @Nullable ShopYamlDoc section(String path) {
        Object val = get(path);
        if (val instanceof Map<?, ?> map) {
            if (map instanceof LinkedHashMap<?, ?>) {
                return new ShopYamlDoc((Map<String, Object>) map, separator);
            }
            Map<String, Object> mutable = toMutableMap(map);
            set(path, mutable);
            return new ShopYamlDoc(mutable, separator);
        }
        return null;
    }

    public ShopYamlDoc createSection(String path) {
        ShopYamlDoc existing = section(path);
        if (existing != null) return existing;
        Map<String, Object> created = new LinkedHashMap<>();
        set(path, created);
        return Objects.requireNonNull(section(path));
    }

    public boolean isString(String path) {
        return get(path) instanceof String;
    }

    public boolean isSection(String path) {
        return get(path) instanceof Map<?, ?>;
    }

    public @Nullable String getString(String path) {
        return getString(path, null);
    }

    public @Nullable String getString(String path, @Nullable String def) {
        Object val = get(path);
        if (val == null || val instanceof Map<?, ?> || val instanceof List<?>) return def;
        return String.valueOf(val);
    }

    public boolean getBoolean(String path) {
        return getBoolean(path, false);
    }

    public boolean getBoolean(String path, boolean def) {
        Object val = get(path);
        if (val instanceof Boolean b) return b;
        if (val instanceof String s) {
            if ("true".equalsIgnoreCase(s.trim())) return true;
            if ("false".equalsIgnoreCase(s.trim())) return false;
        }
        return def;
    }

    public int getInt(String path) {
        return getInt(path, 0);
    }

    public int getInt(String path, int def) {
        Object val = get(path);
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public long getLong(String path, long def) {
        Object val = get(path);
        if (val instanceof Number n) return n.longValue();
        if (val instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public double getDouble(String path) {
        return getDouble(path, 0.0);
    }

    public double getDouble(String path, double def) {
        Object val = get(path);
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public List<?> getList(String path, List<?> def) {
        Object val = get(path);
        return val instanceof List<?> list ? list : def;
    }

    public List<String> getStringList(String path) {
        Object val = get(path);
        if (!(val instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null && !(item instanceof Map<?, ?>) && !(item instanceof List<?>)) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    public List<Integer> getIntegerList(String path) {
        Object val = get(path);
        if (!(val instanceof List<?> list)) return List.of();
        List<Integer> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Number n) {
                out.add(n.intValue());
            } else if (item instanceof String s) {
                try {
                    out.add(Integer.parseInt(s.trim()));
                } catch (NumberFormatException ignored) {}
            }
        }
        return out;
    }

    public List<Map<?, ?>> getMapList(String path) {
        Object val = get(path);
        if (!(val instanceof List<?> list)) return List.of();
        List<Map<?, ?>> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                out.add(map);
            }
        }
        return out;
    }

    public String saveToString() {
        StringWriter writer = new StringWriter();
        try {
            ConfigNode node = ConfigDocument.toNode(root);
            if (node instanceof ConfigNode.MapNode mapNode) {
                YAML.write(mapNode, writer);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed serializing YAML document", ex);
        }
        return writer.toString();
    }

    public void save(Path file) throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(file, saveToString(), StandardCharsets.UTF_8);
    }

    public void saveAtomic(Path file) throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent != null ? parent : Path.of("."), "shop-yaml-", ".yml");
        try {
            Files.writeString(temporary, saveToString(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static List<String> splitPath(String path, char separator) {
        List<String> out = new ArrayList<>();
        int start = 0;
        int len = path.length();
        for (int i = 0; i < len; i++) {
            if (path.charAt(i) == separator) {
                out.add(path.substring(start, i));
                start = i + 1;
            }
        }
        out.add(path.substring(start));
        return out;
    }

    private static Map<String, Object> toMutableMap(Map<?, ?> source) {
        Map<String, Object> out = new LinkedHashMap<>(source.size());
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            out.put(String.valueOf(entry.getKey()), deepCopyMutable(entry.getValue()));
        }
        return out;
    }

    private static @Nullable Object deepCopyMutable(@Nullable Object value) {
        if (value == null) return null;
        if (value instanceof Map<?, ?> map) {
            return toMutableMap(map);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(deepCopyMutable(item));
            }
            return out;
        }
        return value;
    }
}
