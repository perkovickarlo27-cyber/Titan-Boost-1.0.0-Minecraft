package dev.titanboost.pro.util;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded, thread-safe priority task queue used by the Titan CPU Engine.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Hard capacity limit — no unbounded growth. When full, the lowest-priority tail
 *       entry is dropped (and counted) rather than blocking or expanding.</li>
 *   <li>Task deduplication by key — submitting a task with an existing key replaces the
 *       old one if its priority is higher (latest-wins for equal priorities).</li>
 *   <li>Cancellation via per-task {@link AtomicBoolean} generation flags — obsolete work
 *       is skipped at dequeue time and can be purged in bulk with {@link #purgeCancelled()}
 *       or fully cancelled with {@link #cancelAll()}.</li>
 * </ul>
 */
public final class PriorityTaskQueue<T extends PriorityTaskQueue.Task> {

    /** Base contract for queued tasks: priority + cancellation flag + stable dedup key. */
    public interface Task {
        /** Higher value = more urgent (visible chunks > distant chunks). */
        int priority();

        /** Deduplication / identity key (e.g. chunk coordinates hash). */
        long key();

        /** Cancellation flag owned by the submitter; workers skip cancelled tasks. */
        AtomicBoolean cancelFlag();

        default boolean isCancelled() {
            return cancelFlag().get();
        }
    }

    private final ArrayDeque<Task> deque;
    private final int capacity;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong replaced = new AtomicLong();
    private final AtomicLong cancelledOnPoll = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();

    public PriorityTaskQueue(int capacity) {
        if (capacity <= 0 || capacity > 1_000_000) {
            throw new IllegalArgumentException("capacity out of sane bounds: " + capacity);
        }
        this.capacity = capacity;
        this.deque = new ArrayDeque<>(Math.min(capacity, 1024));
    }

    /**
     * Inserts a task keeping descending priority order (stable within same priority).
     * Returns false if the task was immediately rejected because the queue is full and the
     * new task's priority does not exceed the weakest queued task.
     */
    public synchronized boolean offer(T task) {
        if (task == null) {
            throw new NullPointerException("task");
        }
        // Deduplicate: if same key already queued, keep the higher priority version.
        for (java.util.Iterator<Task> it = deque.iterator(); it.hasNext(); ) {
            Task existing = it.next();
            if (existing.key() == task.key()) {
                if (task.priority() >= existing.priority()) {
                    it.remove();
                    existing.cancelFlag().set(true); // supersede old job
                    replaced.incrementAndGet();
                    break;
                } else {
                    // Incoming job is weaker than the queued duplicate: drop it.
                    dropped.incrementAndGet();
                    return false;
                }
            }
        }
        if (deque.size() >= capacity) {
            Task weakest = deque.peekLast();
            if (weakest == null || task.priority() <= weakest.priority()) {
                dropped.incrementAndGet();
                return false;
            }
            Task removed = deque.pollLast();
            if (removed != null) {
                removed.cancelFlag().set(true);
                dropped.incrementAndGet();
            }
        }
        insertOrdered(task);
        return true;
    }

    private void insertOrdered(Task task) {
        // Scan from the tail so equal-priority new tasks land behind older ones (FIFO stable).
        java.util.Iterator<Task> it = deque.descendingIterator();
        int indexFromTail = 0;
        while (it.hasNext()) {
            if (it.next().priority() >= task.priority()) {
                break;
            }
            indexFromTail++;
        }
        if (indexFromTail == 0) {
            deque.addLast(task);
        } else {
            // Rebuild-free insertion: walk to position from head.
            int target = deque.size() - indexFromTail;
            List<Task> tail = new ArrayList<>(indexFromTail);
            for (int i = 0; i < indexFromTail; i++) {
                tail.add(deque.pollLast());
            }
            deque.addLast(task);
            for (int i = tail.size() - 1; i >= 0; i--) {
                deque.addLast(tail.get(i));
            }
            assert target >= 0;
        }
    }

    /** Polls the highest-priority non-cancelled task, skipping (and counting) cancelled ones. */
    @SuppressWarnings("unchecked")
    public synchronized T poll() {
        Task t;
        while ((t = deque.pollFirst()) != null) {
            if (t.isCancelled()) {
                cancelledOnPoll.incrementAndGet();
                continue;
            }
            return (T) t;
        }
        return null;
    }

    /** Marks every queued task cancelled and clears the queue. Safe to call on disable. */
    public synchronized int cancelAll() {
        int n = 0;
        for (Task t : deque) {
            if (t.cancelFlag().compareAndSet(false, true)) {
                n++;
            }
        }
        deque.clear();
        return n;
    }

    /** Removes tasks whose cancellation flag has been set by their owner. */
    public synchronized int purgeCancelled() {
        int before = deque.size();
        deque.removeIf(Task::isCancelled);
        cancelledOnPoll.addAndGet(before - deque.size());
        return before - deque.size();
    }

    public synchronized int size() {
        return deque.size();
    }

    public int capacity() {
        return capacity;
    }

    public double fillRatio() {
        synchronized (this) {
            return (double) deque.size() / capacity;
        }
    }

    public long droppedCount() {
        return dropped.get();
    }

    public long replacedCount() {
        return replaced.get();
    }

    public long cancelledCount() {
        return cancelledOnPoll.get();
    }

    public void recordCompletion() {
        completed.incrementAndGet();
    }

    public long completedCount() {
        return completed.get();
    }

    public String statsLine() {
        return "queued=" + size() + "/" + capacity + " done=" + completed.get()
                + " drop=" + dropped.get() + " repl=" + replaced.get() + " cancel=" + cancelledOnPoll.get();
    }
}
