package dev.titanboost.pro.config;

import dev.titanboost.pro.util.TitanLog;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Persistent TitanBoost configuration.
 *
 * <p>Design goals (all verified by unit tests):
 * <ul>
 *   <li>Own dedicated file: {@code config/titanboost-pro.properties} — never touches other MC configs.</li>
 *   <li>Versioned schema with migration + automatic timestamped backup before migrating.</li>
 *   <li>Corrupted/missing values fall back to safe defaults without discarding valid ones.</li>
 *   <li>Atomic save via temp-file + move, with fallback to plain replace when unsupported.</li>
 * </ul>
 */
public final class TitanConfig {

    public static final String FILE_NAME = "titanboost-pro.properties";
    private static final String KEY_SCHEMA = "meta.schemaVersion";
    private static final String KEY_MIGRATED = "meta.migratedFrom";

    private final Path file;
    private final Map<String, Object> values = new LinkedHashMap<>();
    private final List<Consumer<String>> changeListeners = new CopyOnWriteArrayList<>();
    private int schemaVersion;

    public TitanConfig(Path file) {
        this.file = file;
        for (TitanSetting s : TitanSettingsRegistry.all().values()) {
            values.put(s.key(), s.defaultValue());
        }
        this.schemaVersion = TitanSettingsRegistry.CONFIG_SCHEMA_VERSION;
    }

    public Path file() {
        return file;
    }

    // ------------------------------------------------------------------ load/save

    /** Loads from disk if present; on any problem keeps safe defaults and records the reason. */
    public synchronized void load() {
        if (!Files.exists(file)) {
            TitanLog.info("config", "No configuration found, using safe defaults.");
            return;
        }
        try {
            Properties props = new Properties();
            try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                props.load(r);
            }
            int loadedSchema = parseIntOr(props.getProperty(KEY_SCHEMA), 1);
            if (loadedSchema < TitanSettingsRegistry.CONFIG_SCHEMA_VERSION) {
                backupFile();
                migrate(props, loadedSchema);
            }
            int restored = 0;
            for (TitanSetting s : TitanSettingsRegistry.all().values()) {
                String raw = props.getProperty(s.key());
                if (raw == null) {
                    continue; // keep default
                }
                Object coerced = coerceFromString(s, raw);
                values.put(s.key(), coerced);
                restored++;
            }
            // Detect unknown keys (future-proofing / typos) — reported, never fatal.
            List<String> unknown = new ArrayList<>();
            for (String name : props.stringPropertyNames()) {
                if (!name.startsWith("meta.") && !TitanSettingsRegistry.all().containsKey(name)
                        && !name.startsWith("profile.custom.")) {
                    unknown.add(name);
                }
            }
            TitanLog.info("config", "Loaded " + restored + " settings (schema v" + loadedSchema + ")"
                    + (unknown.isEmpty() ? "" : ", ignored unknown keys: " + unknown));
        } catch (Throwable t) {
            TitanLog.error("config", "Configuration is corrupted; falling back to safe defaults.", t);
            try {
                Files.move(file, file.resolveSibling(FILE_NAME + ".corrupt.bak"),
                        StandardCopyOption.REPLACE_EXISTING);
                TitanLog.warn("config", "Corrupt config preserved as " + FILE_NAME + ".corrupt.bak");
            } catch (IOException ioe) {
                TitanLog.warn("config", "Could not preserve corrupt config.", ioe);
            }
            resetDefaultsKeepingMaster(false);
        }
    }

    private void resetDefaultsKeepingMaster(boolean masterValue) {
        for (TitanSetting s : TitanSettingsRegistry.all().values()) {
            values.put(s.key(), s.defaultValue());
        }
        values.put(TitanSettingsRegistry.MASTER_ENABLED, masterValue);
    }

    private void migrate(Properties props, int from) {
        TitanLog.info("config", "Migrating configuration from schema v" + from + " to v"
                + TitanSettingsRegistry.CONFIG_SCHEMA_VERSION);
        props.setProperty(KEY_MIGRATED, String.valueOf(from));
        props.setProperty(KEY_SCHEMA, String.valueOf(TitanSettingsRegistry.CONFIG_SCHEMA_VERSION));
        // v2 -> v3 renamed a few keys; apply renames defensively (old files may contain them).
        rename(props, "vision.chunkScheduler", TitanSettingsRegistry.CHUNK_PRIORITY);
        rename(props, "ram.cacheManager", TitanSettingsRegistry.SMART_CACHE);
        rename(props, "pacing.enabled2", TitanSettingsRegistry.PACING_ENABLED);
    }

    private static void rename(Properties p, String oldKey, String newKey) {
        String v = p.getProperty(oldKey);
        if (v != null && p.getProperty(newKey) == null) {
            p.setProperty(newKey, v);
            p.remove(oldKey);
        }
    }

    private void backupFile() {
        try {
            Path bak = file.resolveSibling(FILE_NAME + ".bak-" + System.currentTimeMillis());
            Files.copy(file, bak, StandardCopyOption.REPLACE_EXISTING);
            TitanLog.info("config", "Backup written: " + bak.getFileName());
        } catch (IOException e) {
            TitanLog.warn("config", "Could not write pre-migration backup.", e);
        }
    }

    /** Atomic-ish durable save. */
    public synchronized void save() {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Properties props = new Properties();
            props.setProperty(KEY_SCHEMA, String.valueOf(TitanSettingsRegistry.CONFIG_SCHEMA_VERSION));
            for (Map.Entry<String, Object> e : values.entrySet()) {
                Object v = e.getValue();
                if (v instanceof Double d && TitanSettingsRegistry.get(e.getKey()) != null
                        && TitanSettingsRegistry.get(e.getKey()).type() == TitanSetting.Type.INT) {
                    props.setProperty(e.getKey(), String.valueOf(Math.round(d)));
                } else {
                    props.setProperty(e.getKey(), String.valueOf(v));
                }
            }
            for (Map.Entry<String, String> e : customProfiles.entrySet()) {
                props.setProperty("profile.custom." + e.getKey(), e.getValue());
            }
            Path tmp = file.resolveSibling(FILE_NAME + ".tmp");
            try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                props.store(w, "TitanBoost Pro configuration - managed file, edit while game is closed");
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException amns) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            TitanLog.error("config", "Failed to save configuration.", t);
        }
    }

    // ------------------------------------------------------------------ typed access

    public synchronized boolean getBool(String key) {
        Object v = values.get(key);
        return v instanceof Boolean b ? b : defaultBool(key);
    }

    public synchronized int getInt(String key) {
        Object v = values.get(key);
        return v instanceof Number n ? (int) Math.round(n.doubleValue()) : defaultInt(key);
    }

    public synchronized double getDouble(String key) {
        Object v = values.get(key);
        return v instanceof Number n ? n.doubleValue() : defaultDouble(key);
    }

    public synchronized String getString(String key) {
        Object v = values.get(key);
        return v instanceof String s ? s : defaultString(key);
    }

    private boolean defaultBool(String key) {
        TitanSetting s = TitanSettingsRegistry.get(key);
        return s != null && Boolean.TRUE.equals(s.defaultValue());
    }

    private int defaultInt(String key) {
        TitanSetting s = TitanSettingsRegistry.get(key);
        return s != null && s.defaultValue() instanceof Number n ? (int) Math.round(n.doubleValue()) : 0;
    }

    private double defaultDouble(String key) {
        TitanSetting s = TitanSettingsRegistry.get(key);
        return s != null && s.defaultValue() instanceof Number n ? n.doubleValue() : 0.0;
    }

    private String defaultString(String key) {
        TitanSetting s = TitanSettingsRegistry.get(key);
        return s != null ? String.valueOf(s.defaultValue()) : "";
    }

    /** Sets, validates/coerces, notifies listeners. Returns the effective stored value. */
    public synchronized Object set(String key, Object raw) {
        TitanSetting s = TitanSettingsRegistry.get(key);
        if (s == null) {
            throw new IllegalArgumentException("Unknown setting: " + key);
        }
        Object effective;
        if (raw instanceof String str) {
            effective = coerceFromString(s, str);
        } else if (s.validate(raw)) {
            effective = s.coerce(raw);
        } else {
            effective = s.coerce(raw); // clamps into range instead of rejecting hard
        }
        Object previous = values.get(key);
        values.put(key, effective);
        boolean changed = previous == null ? effective != null : !previous.equals(effective);
        if (changed) {
            notifyChanged(key);
        }
        return effective;
    }

    private Object coerceFromString(TitanSetting s, String raw) {
        return switch (s.type()) {
            case BOOLEAN -> "true".equalsIgnoreCase(raw.trim());
            case INT -> (double) s.range().clampInt(parseDoubleOr(raw, ((Number) s.defaultValue()).doubleValue()));
            case DOUBLE -> s.range().clamp(parseDoubleOr(raw, ((Number) s.defaultValue()).doubleValue()));
            case ENUM -> s.options().contains(raw.trim()) ? raw.trim() : s.defaultValue();
            case STRING -> raw;
        };
    }

    public synchronized Map<String, Object> snapshot() {
        return new LinkedHashMap<>(values);
    }

    public void addChangeListener(Consumer<String> listener) {
        changeListeners.add(listener);
    }

    public void removeChangeListener(Consumer<String> listener) {
        changeListeners.remove(listener);
    }

    private void notifyChanged(String key) {
        for (Consumer<String> l : changeListeners) {
            try {
                l.accept(key);
            } catch (Throwable t) {
                TitanLog.error("config", "Change listener failed for " + key, t);
            }
        }
    }

    // ------------------------------------------------------------------ reset / import / export

    public synchronized void resetAllToDefaults() {
        for (TitanSetting s : TitanSettingsRegistry.all().values()) {
            values.put(s.key(), s.defaultValue());
        }
        notifyChanged("*");
    }

    /** Exports current config as properties text (for the Export button). */
    public synchronized String exportText() {
        StringBuilder sb = new StringBuilder();
        sb.append("# TitanBoost Pro configuration export\n");
        sb.append('#').append(KEY_SCHEMA).append('=').append(TitanSettingsRegistry.CONFIG_SCHEMA_VERSION).append('\n');
        for (Map.Entry<String, Object> e : values.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        return sb.toString();
    }

    /** Imports properties text; only recognized+valid keys are applied. Returns applied count. */
    public synchronized int importText(String text) throws IOException {
        Properties props = new Properties();
        props.load(new java.io.StringReader(text));
        int applied = 0;
        for (TitanSetting s : TitanSettingsRegistry.all().values()) {
            String raw = props.getProperty(s.key());
            if (raw != null) {
                set(s.key(), raw);
                applied++;
            }
        }
        return applied;
    }

    // ------------------------------------------------------------------ custom profiles

    private final Map<String, String> customProfiles = new LinkedHashMap<>();

    public synchronized void saveCustomProfile(String name, String serializedValues) {
        String clean = name.replaceAll("[^A-Za-z0-9_\\-]", "");
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("empty profile name");
        }
        customProfiles.put(clean, serializedValues);
    }

    public synchronized String readCustomProfile(String name) {
        return customProfiles.get(name);
    }

    public synchronized List<String> listCustomProfiles() {
        return new ArrayList<>(customProfiles.keySet());
    }

    // ------------------------------------------------------------------ helpers

    private static int parseIntOr(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static double parseDoubleOr(String s, double def) {
        try {
            return Double.parseDouble(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }
}
