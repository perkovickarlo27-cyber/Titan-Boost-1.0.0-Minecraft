package dev.titanboost.pro.util;

/** Immutable validated numeric range used for every numeric setting. */
public record Range(double min, double max) {

    public Range {
        if (!(min <= max)) {
            throw new IllegalArgumentException("Invalid range: " + min + " > " + max);
        }
    }

    public static Range of(double min, double max) {
        return new Range(min, max);
    }

    public int clampInt(double v) {
        return (int) Math.round(clamp(v));
    }

    public long clampLong(double v) {
        return Math.round(clamp(v));
    }

    public double clamp(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return min;
        }
        return Math.max(min, Math.min(max, v));
    }

    public boolean contains(double v) {
        return v >= min && v <= max;
    }
}
