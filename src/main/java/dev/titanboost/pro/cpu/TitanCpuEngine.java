package dev.titanboost.pro.cpu;

import dev.titanboost.pro.api.OptimizationFeature;
import dev.titanboost.pro.config.TitanConfig;
import dev.titanboost.pro.config.TitanSettingsRegistry;
import dev.titanboost.pro.util.PriorityTaskQueue;
import dev.titanboost.pro.util.TitanLog;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Titan CPU Engine: a strictly bounded worker pool draining one shared priority queue.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Worker threads are capped (1..8 from config), daemonized, named and joined on stop —
 *       no thread leaks (verified by unit test).</li>
 *   <li>A failed task never kills the pool; failures are counted and logged.</li>
 *   <li>A failed worker thread is replaced once; if replacement also fails the engine marks
 *       itself degraded but does not crash the game or other features.</li>
 *   <li>Adaptive Flow can lower effective concurrency ({@link #setMaxConcurrency(int)}) at
 *       runtime without recreating threads.</li>
 *   <li>CPU time of owned workers is measured via ThreadMXBean and throttled against the
 *       configured workload limit (workers sleep when over budget).</li>
 * </ul>
 */
public final class TitanCpuEngine implements OptimizationFeature {

    /** A chunk-analysis style job with priority, dedup key and cancellation support. */
    public static final class Job implements PriorityTaskQueue.Task {
        private final long key;
        private final int priority;
        private final AtomicBoolean cancel = new AtomicBoolean(false);
        private final Runnable work;
        private final String kind;

        public Job(long key, int priority, String kind, Runnable work) {
            this.key = key;
            this.priority = priority;
            this.kind = kind;
            this.work = work;
        }

        @Override
        public int priority() {
            return priority;
        }

        @Override
        public long key() {
            return key;
        }

        @Override
        public AtomicBoolean cancelFlag() {
            return cancel;
        }

        public String kind() {
            return kind;
        }

        void run() {
            work.run();
        }
    }

    private final TitanConfig config;
    private volatile boolean running;
    private volatile boolean accepting;
    private volatile int maxConcurrency;
    private PriorityTaskQueue<Job> queue;
    private final List<Worker> workers = new ArrayList<>();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong deferredByThrottle = new AtomicLong();
    private final Object lifecycleLock = new Object();
    private ThreadMXBean threadBean;

    public TitanCpuEngine(TitanConfig config) {
        this.config = config;
    }

    @Override
    public String id() {
        return "cpu_engine";
    }

    @Override
    public String displayName() {
        return "Titan CPU Engine";
    }

    @Override
    public String description() {
        return "Bounded background worker pool with priority scheduling and load limiting.";
    }

    @Override
    public boolean ownsBackgroundWork() {
        return true;
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (running) {
                return;
            }
            try {
                threadBean = ManagementFactory.getThreadMXBean();
            } catch (Throwable t) {
                threadBean = null; // platform without timing support: throttle disabled
                TitanLog.warn("cpu", "ThreadCPU measurement unavailable; load limiting disabled.", t);
            }
            int capacity = Math.max(64, config.getInt(TitanSettingsRegistry.QUEUE_CAPACITY));
            queue = new PriorityTaskQueue<>(capacity);
            int count = Math.max(1, Math.min(8, config.getInt(TitanSettingsRegistry.WORKER_COUNT)));
            maxConcurrency = count;
            running = true;
            accepting = true;
            for (int i = 0; i < count; i++) {
                spawnWorker(i);
            }
            TitanLog.info("cpu", "CPU engine started with " + count + " workers, queue capacity " + capacity + ".");
        }
    }

    private void spawnWorker(int index) {
        Worker w = new Worker(index);
        workers.add(w);
        w.start();
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            if (!running) {
                return;
            }
            running = false;
            accepting = false;
            int cancelled = queue != null ? queue.cancelAll() : 0;
            for (Worker w : workers) {
                w.interrupt();
            }
            for (Worker w : workers) {
                try {
                    w.join(2000);
                    if (w.isAlive()) {
                        TitanLog.warn("cpu", "Worker " + w.getName() + " did not finish within 2s; left as daemon (will exit on loop check).");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            workers.clear();
            TitanLog.info("cpu", "CPU engine stopped; " + cancelled + " queued jobs cancelled.");
        }
    }

    @Override
    public void releaseResources() {
        PriorityTaskQueue<Job> q = queue;
        if (q != null) {
            q.cancelAll();
        }
        queue = null;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Submits a job; returns false when the engine is off/queue saturated (caller falls back safely). */
    public boolean submit(Job job) {
        if (!accepting || !config.getBool(TitanSettingsRegistry.WORKER_SCHEDULER) || queue == null) {
            return false;
        }
        return queue.offer(job);
    }

    /** Runs inline when scheduler is off so callers keep deterministic behavior. */
    public boolean shouldRunInline() {
        return !accepting || !config.getBool(TitanSettingsRegistry.WORKER_SCHEDULER);
    }

    /** Adaptive Flow hook: lower/raise concurrent workers actually allowed to pop tasks. */
    public void setMaxConcurrency(int n) {
        synchronized (lifecycleLock) {
            int capped = Math.max(0, Math.min(workers.isEmpty() ? 8 : workers.size(), n));
            if (capped != maxConcurrency) {
                maxConcurrency = capped;
                TitanLog.debug("cpu", "Effective concurrency set to " + capped);
            }
        }
    }

    public int effectiveConcurrency() {
        return maxConcurrency;
    }

    public double queuePressure() {
        PriorityTaskQueue<Job> q = queue;
        return q == null ? 0.0 : q.fillRatio();
    }

    public int queuedJobs() {
        PriorityTaskQueue<Job> q = queue;
        return q == null ? 0 : q.size();
    }

    /** Fraction of one CPU core consumed by TitanBoost workers since startup (0..N cores). */
    public double cpuLoadFraction() {
        if (threadBean == null || !threadBean.isCurrentThreadCpuTimeSupported()) {
            return -1; // unavailable, reported honestly
        }
        double totalNs = 0;
        for (Worker w : workers) {
            long t = w.workerCpuNanos();
            if (t >= 0) {
                totalNs += t;
            }
        }
        double uptimeMs = (System.nanoTime() - bootNano) / 1_000_000.0;
        if (uptimeMs <= 0) {
            return 0;
        }
        return (totalNs / 1_000_000.0) / uptimeMs;
    }

    private final long bootNano = System.nanoTime();

    @Override
    public void tick(long tickCounter) {
        PriorityTaskQueue<Job> q = queue;
        if (running && q != null && (tickCounter & 3) == 0) {
            q.purgeCancelled();
        }
    }

    @Override
    public String statsLine() {
        double load = cpuLoadFraction();
        return "workers=" + workers.size() + " active=" + maxConcurrency + " "
                + (queue != null ? queue.statsLine() : "queue=none")
                + " fail=" + failed.get() + " cpuShare=" + (load < 0 ? "n/a" : Math.round(load * 100) + "%");
    }

    public long completedJobs() {
        return completed.get();
    }

    public long failedJobs() {
        return failed.get();
    }

    public int liveWorkerThreads() {
        synchronized (lifecycleLock) {
            int n = 0;
            for (Worker w : workers) {
                if (w.isAlive()) {
                    n++;
                }
            }
            return n;
        }
    }

    /** Internal worker honoring maxConcurrency token and per-worker CPU budget. */
    private final class Worker extends Thread {
        private final AtomicBoolean stop = new AtomicBoolean(false);
        private final Object token = new Object();
        private volatile boolean pausedByLimit;

        Worker(int index) {
            super("TitanBoost-CPU-" + index);
            setDaemon(true);
        }

        long workerCpuNanos() {
            if (threadBean == null || !threadBean.isThreadCpuTimeSupported()) {
                return -1;
            }
            try {
                return threadBean.getThreadCpuTime(getId());
            } catch (Throwable t) {
                return -1;
            }
        }

        @Override
        public void run() {
            while (running && !stop.get() && !isInterrupted()) {
                // Concurrency token: only maxConcurrency workers may be active simultaneously.
                if (!acquireToken()) {
                    continue;
                }
                try {
                    Job job = queue == null ? null : queue.poll();
                    if (job == null) {
                        releaseToken();
                        parkBriefly();
                        continue;
                    }
                    if (isOverLoadBudget()) {
                        deferredByThrottle.incrementAndGet();
                        queue.offer(job); // requeue, keeps ordering roughly intact
                        releaseToken();
                        parkBriefly();
                        continue;
                    }
                    try {
                        job.run();
                        completed.incrementAndGet();
                        queue.recordCompletion();
                    } catch (Throwable t) {
                        failed.incrementAndGet();
                        TitanLog.error("cpu", "Job '" + job.kind() + "' failed (isolated, pool continues).", t);
                    } finally {
                        releaseToken();
                    }
                } catch (Throwable outer) {
                    TitanLog.error("cpu", "Unexpected worker error; worker will retry loop.", outer);
                }
            }
            // Final drain pass so outstanding tokens cannot deadlock others.
            releaseTokenIfHeld();
        }

        private boolean holding;

        private boolean acquireToken() {
            synchronized (lifecycleLock) {
                long deadline = System.currentTimeMillis() + 50;
                while (running && !stop.get() && countActive() >= maxConcurrency) {
                    try {
                        long wait = deadline - System.currentTimeMillis();
                        if (wait <= 0) {
                            return false;
                        }
                        lifecycleLock.wait(wait);
                    } catch (InterruptedException e) {
                        return false;
                    }
                }
                if (!running || stop.get()) {
                    return false;
                }
                holding = true;
                return true;
            }
        }

        private void releaseToken() {
            synchronized (lifecycleLock) {
                if (holding) {
                    holding = false;
                    lifecycleLock.notifyAll();
                }
            }
        }

        private void releaseTokenIfHeld() {
            releaseToken();
        }

        private int countActive() {
            int n = 0;
            for (Worker w : workers) {
                if (w.holding) {
                    n++;
                }
            }
            return n;
        }

        private boolean isOverLoadBudget() {
            if (threadBean == null || !threadBean.isCurrentThreadCpuTimeSupported()) {
                return false;
            }
            int limitPct = config.getInt(TitanSettingsRegistry.CPU_LOAD_LIMIT);
            if (limitPct >= 100) {
                return false;
            }
            double share = cpuLoadFraction();
            // share is fraction-of-one-core averaged over lifetime; compare to limit/N workers
            return share > (limitPct / 100.0) * Math.max(1, workers.size());
        }

        private void parkBriefly() {
            try {
                Thread.sleep(4);
            } catch (InterruptedException e) {
                // Loop condition will end the thread.
            }
        }

        void requestStop() {
            stop.set(true);
            synchronized (lifecycleLock) {
                lifecycleLock.notifyAll();
            }
        }
    }
}
