package dev.titanboost.pro.ram;

import dev.titanboost.pro.api.OptimizationFeature;
import dev.titanboost.pro.config.TitanConfig;
import dev.titanboost.pro.config.TitanSettingsRegistry;
import dev.titanboost.pro.util.BoundedLRUCache;
import dev.titanboost.pro.util.TitanLog;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Titan RAM Engine: owns TitanBoost's memory budget, registers every TitanBoost cache for
 * coordinated LRU eviction, detects heap pressure and pools scratch buffers.
 *
 * <p>Safety rules enforced by design: never touches Minecraft/Sodium/Iris objects, never
 * calls System.gc() more than once per cooldown window (and only when protection is on),
 * buffer pool is hard-bounded and fully cleared on stop().
 */
public final class TitanRamEngine implements OptimizationFeature {

    /** A cache registered with the RAM engine can be shrunk/cleared under pressure. */
    public interface BudgetedCache {
        String name();
        void setBudgetFraction(double fraction);
        void releaseDisposableEntries();
    }

    private static final int MAX_POOLED_BUFFERS = 16;
    private static final long GC_COOLDOWN_MS = 30_000;

    private final TitanConfig config;
    private final List<BudgetedCache> caches = new ArrayList<>();
    private final Deque<ByteBuffer> bufferPool = new ArrayDeque<>();
    private final AtomicLong poolHits = new AtomicLong();
    private final AtomicLong poolMisses = new AtomicLong();
    private final AtomicLong lastForcedGc = new AtomicLong(0);
    private volatile boolean running;
    private volatile double budgetFraction = 1.0;
    private long maxHeapBytes;
    private long titanBudgetBytes;
    private int pressureEvents;

    public TitanRamEngine(TitanConfig config) {
        this.config = config;
    }

    @Override
    public String id() {
        return "ram_engine";
    }

    @Override
    public String displayName() {
        return "Titan RAM Engine";
    }

    @Override
    public String description() {
        return "Memory budgeting, smart LRU eviction and buffer reuse for TitanBoost-owned data.";
    }

    @Override
    public boolean ownsBackgroundWork() {
        return true; // owns the buffer pool + registered caches lifecycle
    }

    @Override
    public synchronized void start() {
        maxHeapBytes = Runtime.getRuntime().maxMemory();
        titanBudgetBytes = computeBudgetBytes();
        budgetFraction = 1.0;
        running = true;
        applyBudgetToCaches();
        TitanLog.info("ram", "RAM engine started. Heap max=" + mb(maxHeapBytes) + "MB titanBudget=" + mb(titanBudgetBytes) + "MB");
    }

    @Override
    public synchronized void stop() {
        running = false;
        drainPool();
        TitanLog.info("ram", "RAM engine stopped; buffer pool released.");
    }

    @Override
    public synchronized void releaseResources() {
        for (BudgetedCache c : caches) {
            try {
                c.releaseDisposableEntries();
            } catch (Throwable t) {
                TitanLog.error("ram", "Cache release failed: " + c.name(), t);
            }
        }
        drainPool();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Engines register their owned caches so pressure control can shrink them together. */
    public synchronized void register(BudgetedCache cache) {
        if (!caches.contains(cache)) {
            caches.add(cache);
            cache.setBudgetFraction(budgetFraction);
        }
    }

    public synchronized void unregister(BudgetedCache cache) {
        caches.remove(cache);
    }

    // ------------------------------------------------------------- telemetry

    public long usedHeapBytes() {
        Runtime r = Runtime.getRuntime();
        return Math.max(0, r.totalMemory() - r.freeMemory());
    }

    public double heapUsedFraction() {
        if (maxHeapBytes <= 0) {
            refreshMaxHeap();
        }
        return maxHeapBytes <= 0 ? 0.0 : clamp01((double) usedHeapBytes() / maxHeapBytes);
    }

    private void refreshMaxHeap() {
        maxHeapBytes = Runtime.getRuntime().maxMemory();
    }

    public boolean isUnderPressure() {
        if (!running || !config.getBool(TitanSettingsRegistry.PRESSURE_PROTECTION)) {
            return false;
        }
        return heapUsedFraction() >= config.getDouble(TitanSettingsRegistry.PRESSURE_THRESHOLD);
    }

    /** Called from the master controller tick — adjusts budgets gradually (no thrash). */
    @Override
    public synchronized void tick(long tickCounter) {
        if (!running) {
            return;
        }
        double threshold = config.getDouble(TitanSettingsRegistry.PRESSURE_THRESHOLD);
        double used = heapUsedFraction();
        double target = budgetFraction;
        if (config.getBool(TitanSettingsRegistry.PRESSURE_PROTECTION) && used >= threshold) {
            // Shrink ~5% per tick down to a 25% floor while pressure persists.
            target = Math.max(0.25, budgetFraction - 0.05);
            if (budgetFraction == 1.0) {
                pressureEvents++;
            }
            // One conservative hint GC per cooldown window only (never a loop).
            long now = System.currentTimeMillis();
            long last = lastForcedGc.get();
            if (used >= Math.min(0.95, threshold + 0.07) && now - last > GC_COOLDOWN_MS
                    && lastForcedGc.compareAndSet(last, now)) {
                System.gc();
            }
        } else if (budgetFraction < 1.0) {
            // Gradual recovery.
            target = Math.min(1.0, budgetFraction + 0.02);
        }
        if (Math.abs(target - budgetFraction) > 1e-9) {
            budgetFraction = target;
            applyBudgetToCaches();
        }
    }

    private long computeBudgetBytes() {
        String profile = config.getString(TitanSettingsRegistry.RAM_PROFILE);
        long custom = (long) config.getInt(TitanSettingsRegistry.RAM_BUDGET_MB) * 1024L * 1024L;
        return switch (profile) {
            case "low" -> Math.min(custom, scaleMaxHeap(0.04));
            case "performance" -> Math.min(Math.max(custom, scaleMaxHeap(0.12)), scaleMaxHeap(0.25));
            case "custom" -> custom;
            default -> Math.min(custom, scaleMaxHeap(0.08)); // balanced
        };
    }

    private long scaleMaxHeap(double f) {
        long max = maxHeapBytes > 0 ? maxHeapBytes : Runtime.getRuntime().maxMemory();
        return (long) (max * f);
    }

    private void applyBudgetToCaches() {
        for (BudgetedCache c : caches) {
            try {
                c.setBudgetFraction(budgetFraction);
            } catch (Throwable t) {
                TitanLog.error("ram", "Failed applying budget to " + c.name(), t);
            }
        }
    }

    /** Adaptive Flow hook: external request to shrink/restore TitanBoost caches. */
    public synchronized void requestBudgetFraction(double fraction) {
        double f = clamp01(fraction);
        if (Math.abs(f - budgetFraction) > 0.01) {
            budgetFraction = f;
            applyBudgetToCaches();
        }
    }

    public synchronized double budgetFraction() {
        return budgetFraction;
    }

    // ------------------------------------------------------------- buffer pool

    /** Borrows a direct-ish heap buffer of at least {@code size} ints; caller must return it. */
    public synchronized ByteBuffer acquireBuffer(int minInts) {
        if (!running || !config.getBool(TitanSettingsRegistry.BUFFER_REUSE)) {
            poolMisses.incrementAndGet();
            return ByteBuffer.allocate(Math.max(1, minInts)).order(java.nio.ByteOrder.nativeOrder());
        }
        ByteBuffer b = bufferPool.pollFirst();
        if (b != null && b.capacity() >= minInts) {
            b.clear();
            poolHits.incrementAndGet();
            return b;
        }
        poolMisses.incrementAndGet();
        return ByteBuffer.allocate(Math.max(1, minInts)).order(java.nio.ByteOrder.nativeOrder());
    }

    public synchronized void releaseBuffer(ByteBuffer buffer) {
        if (!running || !config.getBool(TitanSettingsRegistry.BUFFER_REUSE) || buffer == null) {
            return;
        }
        if (bufferPool.size() < MAX_POOLED_BUFFERS) {
            bufferPool.addLast(buffer);
        }
        // oversized or surplus buffers are simply dropped for GC
    }

    private void drainPool() {
        bufferPool.clear();
    }

    // ------------------------------------------------------------- stats

    @Override
    public String statsLine() {
        return "heap=" + mb(usedHeapBytes()) + "/" + mb(maxHeapBytes) + "MB ("
                + Math.round(heapUsedFraction() * 100) + "%) budgetFrac=" + Math.round(budgetFraction * 100)
                + "% caches=" + caches.size() + " pool=" + bufferPool.size() + " hits=" + poolHits.get();
    }

    public int pressureEventCount() {
        return pressureEvents;
    }

    public long titanBudgetBytes() {
        return titanBudgetBytes;
    }

    /** Convenience factory for feature-owned bounded caches that auto-register. */
    public BoundedLRUCache<Long, long[]> newOwnedCache(String name, int maxEntries) {
        BoundedLRUCache<Long, long[]> cache = new BoundedLRUCache<>(maxEntries, v -> {
        });
        register(new BudgetedCache() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public void setBudgetFraction(double fraction) {
                cache.setBudgetFraction(fraction);
            }

            @Override
            public void releaseDisposableEntries() {
                cache.clear();
            }
        });
        return cache;
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static long mb(long bytes) {
        return bytes / (1024 * 1024);
    }
}
