package dev.titanboost.pro.config;

import dev.titanboost.pro.util.Range;
import java.util.List;

/**
 * Declarative definition of a single TitanBoost setting. Every entry here is wired to real
 * application logic (feature enable flags gate subsystem lifecycle; numeric values are read
 * by the engines on every apply()). Nothing is decorative.
 */
public record TitanSetting(
        String key,
        String title,
        String description,
        String tooltip,
        Type type,
        Object defaultValue,
        Range range,          // numeric only
        List<String> options,  // enum-like only
        boolean advanced       // hidden behind "Show advanced" toggle in UI
) {

    public enum Type {
        BOOLEAN, INT, DOUBLE, STRING, ENUM
    }

    public static TitanSetting bool(String key, String title, String desc, String tip, boolean def) {
        return new TitanSetting(key, title, desc, tip, Type.BOOLEAN, def, null, null, false);
    }

    public static TitanSetting boolAdvanced(String key, String title, String desc, String tip, boolean def) {
        return new TitanSetting(key, title, desc, tip, Type.BOOLEAN, def, null, null, true);
    }

    public static TitanSetting number(String key, String title, String desc, String tip,
                                      double def, Range range, boolean advanced) {
        return new TitanSetting(key, title, desc, tip, Type.DOUBLE, def, range, null, advanced);
    }

    public static TitanSetting integer(String key, String title, String desc, String tip,
                                       int def, Range range, boolean advanced) {
        return new TitanSetting(key, title, desc, tip, Type.INT, (double) def, range, null, advanced);
    }

    public static TitanSetting choice(String key, String title, String desc, String tip,
                                      String def, List<String> options, boolean advanced) {
        if (!options.contains(def)) {
            throw new IllegalArgumentException("default not in options for " + key);
        }
        return new TitanSetting(key, title, desc, tip, Type.ENUM, def, null, List.copyOf(options), advanced);
    }

    public boolean validate(Object value) {
        return switch (type()) {
            case BOOLEAN -> value instanceof Boolean;
            case INT -> value instanceof Number n && range().contains(Math.round(n.doubleValue()))
                    && Math.abs(n.doubleValue() - Math.round(n.doubleValue())) < 1e-9;
            case DOUBLE -> value instanceof Number n && range().contains(n.doubleValue());
            case STRING -> value instanceof String;
            case ENUM -> value instanceof String s && options().contains(s);
        };
    }

    /** Coerces an arbitrary parsed value into the declared type/range, or returns default. */
    public Object coerce(Object raw) {
        try {
            switch (type()) {
                case BOOLEAN:
                    if (raw instanceof Boolean b) {
                        return b;
                    }
                    if (raw instanceof String s) {
                        if ("true".equalsIgnoreCase(s)) return true;
                        if ("false".equalsIgnoreCase(s)) return false;
                    }
                    return defaultValue;
                case INT:
                    if (raw instanceof Number n) {
                        return (double) range().clampInt(n.doubleValue());
                    }
                    if (raw instanceof String s) {
                        return (double) range().clampInt(Integer.parseInt(s.trim()));
                    }
                    return defaultValue;
                case DOUBLE:
                    if (raw instanceof Number n) {
                        return range().clamp(n.doubleValue());
                    }
                    if (raw instanceof String s) {
                        return range().clamp(Double.parseDouble(s.trim()));
                    }
                    return defaultValue;
                case ENUM:
                    if (raw instanceof String s && options().contains(s)) {
                        return s;
                    }
                    return defaultValue;
                case STRING:
                    return raw instanceof String s ? s : defaultValue;
                default:
                    return defaultValue;
            }
        } catch (Throwable t) {
            return defaultValue;
        }
    }
}
