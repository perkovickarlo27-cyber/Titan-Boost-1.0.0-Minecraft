package dev.titanboost.pro.api;

/**
 * Contract implemented by every TitanBoost optimization subsystem.
 *
 * <p>Lifecycle guarantees made by the {@code TitanBoostMasterController}:
 * <ul>
 *   <li>{@link #start()} is only called when the feature is enabled in config AND
 *       the master switch is ON.</li>
 *   <li>{@link #stop()} is always called before {@link #releaseResources()}, and is
 *       called even if {@link #start()} failed or was never called (idempotent).</li>
 *   <li>A feature that throws inside {@link #start()} is quarantined: it is stopped,
 *       its error is logged and reported to diagnostics, and no other feature is affected.</li>
 * </ul>
 */
public interface OptimizationFeature {

    /** Stable identifier used for config keys, diagnostics and Adaptive Flow coordination. */
    String id();

    /** Human readable display name. */
    String displayName();

    /** One-line explanation shown in the Titan Control Center. */
    String description();

    /** Whether this feature owns any background work that must be cancelled on disable. */
    default boolean ownsBackgroundWork() {
        return false;
    }

    /** Starts (or restarts) the feature. Must be safe to call after {@link #stop()}. */
    void start() throws Exception;

    /** Stops all processing. After this returns, no new work may be scheduled by the feature. */
    void stop();

    /** True while the feature is actively processing. */
    boolean isRunning();

    /** Releases caches/temporary buffers owned by this feature. Called after {@link #stop()}. */
    default void releaseResources() {
    }

    /** Optional periodic tick driven by the master controller's single scheduler. */
    default void tick(long tickCounter) {
    }

    /** Snapshot of runtime stats for the overlay/diagnostics ("key=value" pairs). */
    default String statsLine() {
        return "";
    }
}
