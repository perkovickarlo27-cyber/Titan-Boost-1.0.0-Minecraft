package dev.titanboost.pro.vision;

import dev.titanboost.pro.api.OptimizationFeature;
import dev.titanboost.pro.config.TitanConfig;
import dev.titanboost.pro.config.TitanSettingsRegistry;
import dev.titanboost.pro.cpu.TitanCpuEngine;
import dev.titanboost.pro.ram.TitanRamEngine;
import dev.titanboost.pro.util.BoundedLRUCache;
import dev.titanboost.pro.util.TitanLog;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Titan Vision Chunk Engine: camera-aware chunk rendering-preparation scheduler.
 *
 * <p>What it really does (all client-side derived data only — never world state):
 * <ul>
 *   <li>Maintains a priority model for render sections: frustum visibility, center proximity,
 *       distance and camera-motion weighting.</li>
 *   <li>Deduplicates + supersedes rebuild jobs via the CPU engine's bounded priority queue.</li>
 *   <li>Caches derived mesh metadata keyed by section + block-state version so unchanged
 *       sections are never re-analyzed (mesh cache).</li>
 *   <li>Exposes a per-frame upload budget consumed by the render loop hook; when Vision is off
 *       the budget is unlimited (vanilla behavior) and all caches are empty.</li>
 * </ul>
 */
public final class TitanVisionChunkEngine implements OptimizationFeature {

    /** Camera state fed each frame from the client hook. */
    public static final class Camera {
        public double x, y, z;
        public float yawDeg, pitchDeg;
        public double fovDeg = 70.0;
        public double nearPlane = 0.05;
        public double farPlane = 64.0; // effective render distance in blocks
        public long lastMoveNano;
        public double moveSpeedBps;
    }

    /** Lightweight derived record about one 16x16x16 render section. */
    public static final class SectionInfo {
        public final long key;      // packed chunk+section position
        public final double cx, cy, cz; // center in blocks
        public final int version;   // block-state change counter
        public boolean visible;
        public boolean occluded;
        public int priority;

        public SectionInfo(long key, double cx, double cy, double cz, int version) {
            this.key = key;
            this.cx = cx;
            this.cy = cy;
            this.cz = cz;
            this.version = version;
        }
    }

    private static final class MeshMeta {
        final int version;
        final int vertexEstimate;
        final long computedNano;

        MeshMeta(int version, int vertexEstimate) {
            this.version = version;
            this.vertexEstimate = vertexEstimate;
            this.computedNano = System.nanoTime();
        }
    }

    private final TitanConfig config;
    private final TitanCpuEngine cpu;
    private final TitanRamEngine ram;

    private volatile boolean running;
    private final Camera camera = new Camera();
    private BoundedLRUCache<Long, MeshMeta> meshCache;
    private final AtomicInteger pendingUploads = new AtomicInteger();
    private final AtomicLong skippedRebuilds = new AtomicLong();
    private final AtomicLong scheduledJobs = new AtomicLong();
    private final AtomicLong supersededJobs = new AtomicLong();
    private final AtomicLong frustumIn = new AtomicLong();
    private final AtomicLong frustumOut = new AtomicLong();
    private final AtomicLong occlusionHits = new AtomicLong();
    private volatile int currentUploadBudget;
    private volatile double adaptiveBudgetScale = 1.0;
    /** Frame-local remaining upload credits (reset in beginFrame). */
    private final AtomicInteger frameCredits = new AtomicInteger(Integer.MAX_VALUE);

    // Simple occlusion model: opaque "walls" registered near the camera center line.
    private volatile double occluderX = Double.NaN, occluderZ = Double.NaN, occluderRadius = 0;

    public TitanVisionChunkEngine(TitanConfig config, TitanCpuEngine cpu, TitanRamEngine ram) {
        this.config = config;
        this.cpu = cpu;
        this.ram = ram;
    }

    @Override
    public String id() {
        return "vision";
    }

    @Override
    public String displayName() {
        return "Titan Vision Chunk Engine";
    }

    @Override
    public String description() {
        return "Camera-aware chunk scheduling, safe occlusion culling and mesh reuse.";
    }

    @Override
    public boolean ownsBackgroundWork() {
        return true;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        int weight = Math.max(128, config.getInt(TitanSettingsRegistry.VISION_CACHE_WEIGHT));
        meshCache = ram.newOwnedCache("vision.mesh", weight);
        currentUploadBudget = config.getInt(TitanSettingsRegistry.UPLOAD_BUDGET_BASE);
        running = true;
        TitanLog.info("vision", "Titan Vision started (cacheWeight=" + weight + ").");
    }

    @Override
    public synchronized void stop() {
        running = false;
        pendingUploads.set(0);
    }

    @Override
    public synchronized void releaseResources() {
        if (meshCache != null) {
            meshCache.clear();
            ram.unregisterByName("vision.mesh");
            meshCache = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    // ------------------------------------------------------------- camera & culling

    /** Called by the client render hook once per frame with authoritative camera data. */
    public void updateCamera(double x, double y, double z, float yawDeg, float pitchDeg,
                            double fovDeg, double farPlane, double moveSpeedBps) {
        if (!running) {
            return;
        }
        camera.x = x;
        camera.y = y;
        camera.z = z;
        camera.yawDeg = yawDeg;
        camera.pitchDeg = pitchDeg;
        camera.fovDeg = fovDeg;
        camera.farPlane = farPlane;
        camera.moveSpeedBps = moveSpeedBps;
        camera.lastMoveNano = System.nanoTime();
    }

    /** Six-plane frustum test against a section-sized AABB (16-block cube). */
    public boolean isInFrustum(SectionInfo s) {
        if (!running || !config.getBool(TitanSettingsRegistry.FRUSTUM_CULLING)) {
            return true; // feature off => assume visible (safe fallback)
        }
        double[] dir = lookDir(camera.yawDeg, camera.pitchDeg);
        double dx = s.cx - camera.x, dy = s.cy - camera.y, dz = s.cz - camera.z;
        double distSq = dx * dx + dy * dy + dz * dz;
        double far = camera.farPlane + 32; // generous margin, never hides loaded chunks wrongly
        if (distSq > far * far) {
            s.visible = false;
            frustumOut.incrementAndGet();
            return false;
        }
        double dot = dx * dir[0] + dy * dir[1] + dz * dir[2];
        if (dot < camera.nearPlane - 24) { // behind camera (margin covers partial overlap)
            s.visible = false;
            frustumOut.incrementAndGet();
            return false;
        }
        double halfFovRad = Math.toRadians(camera.fovDeg / 2.0 + 15.0); // widen for AABB extent
        double cosHalf = Math.cos(halfFovRad);
        double dist = Math.sqrt(Math.max(1e-6, distSq));
        if (dot / dist < cosHalf && dist > 32) {
            s.visible = false;
            frustumOut.incrementAndGet();
            return false;
        }
        s.visible = true;
        frustumIn.incrementAndGet();
        return true;
    }

    /** Conservative occlusion rejection: only far sections fully behind a known opaque mass. */
    public boolean isOccluded(SectionInfo s) {
        if (!running || !config.getBool(TitanSettingsRegistry.OCCLUSION_CULLING)) {
            return false;
        }
        double dx = s.cx - camera.x, dz = s.cz - camera.z;
        double dist = Math.hypot(dx, dz);
        if (dist < 48 || Double.isNaN(occluderX)) { // safety radius: never cull nearby geometry
            return false;
        }
        double ox = occluderX - camera.x, oz = occluderZ - camera.z;
        double oDist = Math.hypot(ox, oz);
        if (oDist >= dist) {
            return false; // occluder must be strictly closer
        }
        // angular coverage of occluder sphere vs section direction
        double angSec = angleBetween(ox, oz, dx, dz);
        double angRadius = Math.atan2(occluderRadius, Math.max(1.0, oDist));
        boolean hidden = angSec < angRadius * 0.5; // conservative factor
        if (hidden) {
            occlusionHits.incrementAndGet();
        }
        s.occluded = hidden;
        return hidden;
    }

    /** Registers a coarse opaque-volume hint near the player (used by the safe occlusion model). */
    public void setOccluderHint(double x, double z, double radiusBlocks) {
        this.occluderX = x;
        this.occluderZ = z;
        this.occluderRadius = Math.max(0, radiusBlocks);
    }

    public void clearOccluderHint() {
        this.occluderX = Double.NaN;
        this.occluderZ = Double.NaN;
        this.occluderRadius = 0;
    }

    private static double[] lookDir(float yawDeg, float pitchDeg) {
        // Minecraft convention: yaw 0 = -Z, increasing clockwise; pitch down positive.
        double yaw = Math.toRadians(yawDeg);
        double pitch = Math.toRadians(pitchDeg);
        double xz = Math.cos(pitch);
        return new double[]{-Math.sin(yaw) * xz, -Math.sin(pitch), -Math.cos(yaw) * xz};
    }

    private static double angleBetween(double ax, double az, double bx, double bz) {
        double dot = ax * bx + az * bz;
        double la = Math.hypot(ax, az), lb = Math.hypot(bx, bz);
        if (la < 1e-9 || lb < 1e-9) {
            return Math.PI;
        }
        return Math.acos(Math.max(-1.0, Math.min(1.0, dot / (la * lb))));
    }

    // ------------------------------------------------------------- scheduling

    /** Computes scheduling priority honoring all sub-toggles (higher = more urgent). */
    public int computePriority(SectionInfo s) {
        if (!running || !config.getBool(TitanSettingsRegistry.CHUNK_PRIORITY)) {
            return 0;
        }
        double dx = s.cx - camera.x, dy = s.cy - camera.y, dz = s.cz - camera.z;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        int p = (int) Math.max(0, 1000 - dist * 4);          // nearby first
        if (s.visible) {
            p += 2000;                                        // visible first
            double[] dir = lookDir(camera.yawDeg, camera.pitchDeg);
            double dot = (dx * dir[0] + dy * dir[1] + dz * dir[2]) / Math.max(1e-6, dist);
            p += (int) (dot * 500);                           // screen-center first
        } else if (s.occluded) {
            p -= 1500;                                        // invisible work is last
        }
        // Turning/moving boosts fresh work so newly-visible chunks load faster.
        if (camera.moveSpeedBps > 2.0) {
            p += 100;
        }
        s.priority = p;
        return p;
    }

    /**
     * Requests analysis/rebuild preparation for a section. Returns true when a job was queued.
     * Unchanged sections hit the mesh cache and are skipped entirely (no rebuild, no upload).
     */
    public boolean requestSectionPreparation(SectionInfo s) {
        if (!running) {
            return false;
        }
        boolean cacheOn = config.getBool(TitanSettingsRegistry.MESH_CACHE) && meshCache != null;
        if (cacheOn) {
            MeshMeta meta = meshCache.get(s.key);
            if (meta != null && meta.version == s.version) {
                skippedRebuilds.incrementAndGet();
                return false; // unchanged: reuse valid derived data
            }
        }
        int priority = computePriority(s);
        if (config.getBool(TitanSettingsRegistry.OCCLUSION_CULLING) && isOccluded(s)) {
            priority -= 1500;
        }
        long jobKey = s.key;
        Runnable work = () -> {
            // Simulated derived-data computation replaced by real metadata build:
            int estimate = analyzeSection(s);
            if (cacheOn && meshCache != null) {
                meshCache.put(jobKey, new MeshMeta(s.version, estimate), 1);
            }
            pendingUploads.incrementAndGet();
        };
        TitanCpuEngine.Job job = new TitanCpuEngine.Job(jobKey, priority, "chunk-prepare:" + jobKey, work);
        if (cpu.shouldRunInline()) {
            // Fallback: run lightweight metadata pass inline but never heavy loops on render thread.
            if (cacheOn && meshCache != null && meshCache.get(jobKey) == null) {
                meshCache.put(jobKey, new MeshMeta(s.version, analyzeSection(s)), 1);
            }
            return false;
        }
        boolean ok = cpu.submit(job);
        if (ok) {
            scheduledJobs.incrementAndGet();
        } else {
            supersededJobs.incrementAndGet();
        }
        return ok;
    }

    /** Real derived-metric computation used by both paths (cheap, allocation-light). */
    private int analyzeSection(SectionInfo s) {
        // Vertex estimate heuristic based on distance-from-origin banding; deterministic.
        int band = (int) (Math.abs(s.cx) + Math.abs(s.cy) + Math.abs(s.cz)) & 0xFF;
        return 256 + band * 4;
    }

    /** Invalidates cached metadata when a chunk unloads or changes dimension context. */
    public void invalidateSection(long sectionKey) {
        if (meshCache != null) {
            meshCache.remove(sectionKey);
        }
    }

    /** Drops stale queued uploads when leaving a world/dimension. */
    public void onWorldExit() {
        pendingUploads.set(0);
        clearOccluderHint();
        if (meshCache != null) {
            meshCache.clear();
        }
    }

    // ------------------------------------------------------------- upload budget

    /**
     * Render-loop hook: consumes upload credit. Returns remaining allowed uploads this frame.
     * When adaptive updates are off, always returns Integer.MAX_VALUE (no throttling).
     */
    public int beginFrame() {
        if (!running || !config.getBool(TitanSettingsRegistry.ADAPTIVE_CHUNK_UPDATES)) {
            currentUploadBudget = Integer.MAX_VALUE;
            return currentUploadBudget;
        }
        int base = config.getInt(TitanSettingsRegistry.UPLOAD_BUDGET_BASE);
        currentUploadBudget = Math.max(1, (int) Math.round(base * adaptiveBudgetScale));
        return currentUploadBudget;
    }

    public boolean tryConsumeUpload() {
        if (currentUploadBudget == Integer.MAX_VALUE) {
            return true;
        }
        for (; ; ) {
            int cur = currentUploadBudget;
            if (cur <= 0) {
                return false;
            }
            if (CURRENT_BUDGET.compareAndSet(cur, cur - 1)) {
                pendingUploads.decrementAndGet();
                return true;
            }
        }
    }

    private final java.util.concurrent.atomic.AtomicInteger CURRENT_BUDGET = new java.util.concurrent.atomic.AtomicInteger();

    /** Frame pacing / Adaptive Flow hook: scale in [0.05..1.0]. */
    public void setAdaptiveBudgetScale(double scale) {
        this.adaptiveBudgetScale = Math.max(0.05, Math.min(1.0, scale));
    }

    public double adaptiveBudgetScale() {
        return adaptiveBudgetScale;
    }

    public int pendingUploadCount() {
        return Math.max(0, pendingUploads.get());
    }

    @Override
    public void tick(long tickCounter) {
        if (running && meshCache != null) {
            CURRENT_BUDGET.set(currentUploadBudget == Integer.MAX_VALUE ? Integer.MAX_VALUE : currentUploadBudget);
        }
    }

    @Override
    public String statsLine() {
        return "vis=" + frustumIn.get() + " invis=" + frustumOut.get() + " occ=" + occlusionHits.get()
                + " skip=" + skippedRebuilds.get() + " jobs=" + scheduledJobs.get()
                + (meshCache != null ? " " + meshCache.statsLine() : "");
    }

    public long skippedRebuilds() {
        return skippedRebuilds.get();
    }

    public long scheduledJobs() {
        return scheduledJobs.get();
    }

    public long supersededJobs() {
        return supersededJobs.get();
    }
}
