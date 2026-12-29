package org.ssclab.pl.milp2;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe hybrid Best-Bound / Best-Estimate node queue with lazy pruning
 * and race-free worker termination.
 */
public final class NodeQueue {

    public static final int MEMORY_DFS_THRESHOLD = 150_000;
    private static final long HEAP_PRESSURE_BYTES = (long) (Runtime.getRuntime().maxMemory() * 0.55);

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition nodeAvailable = lock.newCondition();

    private final PriorityQueue<SearchNode> bestBoundQueue;
    private final PriorityQueue<SearchNode> bestEstimateQueue;

    private int liveNodes;
    private volatile int approxLiveNodes;
    private volatile boolean heapPressure;
    private long memCheckCounter;
    private int activeWorkers;
    private long popCounter;
    private volatile boolean stopRequested;
    private volatile boolean hasIncumbent;
    private volatile double globalCutoff = Double.POSITIVE_INFINITY;
    private final boolean justTakeFeasible;
    private final int baseEstimatePeriod;
    private final boolean dynamicAdaptation;
    private long lastIncumbentPop;

    public NodeQueue(boolean justTakeFeasible) {
        this(justTakeFeasible, 5, false);
    }

    public NodeQueue(boolean justTakeFeasible, int baseEstimatePeriod, boolean dynamicAdaptation) {
        this.justTakeFeasible = justTakeFeasible;
        this.baseEstimatePeriod = Math.max(2, baseEstimatePeriod);
        this.dynamicAdaptation = dynamicAdaptation;
        this.bestBoundQueue = new PriorityQueue<>(new Comparator<SearchNode>() {
            @Override
            public int compare(SearchNode a, SearchNode b) {
                int c = Double.compare(a.parentBound, b.parentBound);
                if (c != 0) return c;
                c = Double.compare(a.estimate, b.estimate);
                if (c != 0) return c;
                c = Integer.compare(b.depth, a.depth);
                if (c != 0) return c;
                return Long.compare(a.id, b.id);
            }
        });
        this.bestEstimateQueue = new PriorityQueue<>(new Comparator<SearchNode>() {
            @Override
            public int compare(SearchNode a, SearchNode b) {
                int c = Double.compare(a.estimate, b.estimate);
                if (c != 0) return c;
                c = Double.compare(a.parentBound, b.parentBound);
                if (c != 0) return c;
                c = Integer.compare(b.depth, a.depth);
                if (c != 0) return c;
                return Long.compare(a.id, b.id);
            }
        });
    }

    public void push(SearchNode node) {
        if (node.parentBound >= globalCutoff - 1e-9) {
            return;
        }
        lock.lock();
        try {
            if (stopRequested || node.parentBound >= globalCutoff - 1e-9) {
                return;
            }
            bestBoundQueue.add(node);
            bestEstimateQueue.add(node);
            liveNodes++;
            approxLiveNodes = liveNodes;
            if ((++memCheckCounter & 1023L) == 0L) {
                refreshHeapPressure();
            }
            nodeAvailable.signal();
        } finally {
            lock.unlock();
        }
    }

    public void updateCutoff(double newCutoff) {
        lock.lock();
        try {
            hasIncumbent = true;
            if (newCutoff < globalCutoff) {
                globalCutoff = newCutoff;
                lastIncumbentPop = popCounter;
            }
        } finally {
            lock.unlock();
        }
    }

    public void requestStop() {
        lock.lock();
        try {
            stopRequested = true;
            nodeAvailable.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Immediately stops all workers and clears queued nodes to release heap memory on abort/OOM.
     */
    public void clearOnAbort() {
        lock.lock();
        try {
            stopRequested = true;
            bestBoundQueue.clear();
            bestEstimateQueue.clear();
            liveNodes = 0;
            approxLiveNodes = 0;
            nodeAvailable.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public boolean isStopRequested() {
        return stopRequested;
    }

    public int getLiveNodes() {
        return approxLiveNodes;
    }

    public boolean shouldDropBasis() {
        return heapPressure;
    }

    public boolean isMemorySavingMode() {
        return approxLiveNodes >= MEMORY_DFS_THRESHOLD || heapPressure;
    }

    public void maybeRefreshHeapPressure() {
        refreshHeapPressure();
    }

    private void refreshHeapPressure() {
        Runtime rt = Runtime.getRuntime();
        long used = rt.totalMemory() - rt.freeMemory();
        heapPressure = used > HEAP_PRESSURE_BYTES;
    }

    public void markWorkerFinished() {
        lock.lock();
        try {
            if (activeWorkers > 0) {
                activeWorkers--;
            }
            if (liveNodes == 0 && activeWorkers == 0) {
                nodeAvailable.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Pops the next unpruned node or waits until one arrives; returns null when search is finished.
     * Caller must call markWorkerFinished() when done processing the returned node.
     */
    public SearchNode popOrWait() {
        lock.lock();
        try {
            while (!stopRequested) {
                SearchNode node = pollValidNodeLocked();
                if (node != null) {
                    activeWorkers++;
                    return node;
                }
                if (activeWorkers == 0) {
                    nodeAvailable.signalAll();
                    return null;
                }
                try {
                    nodeAvailable.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            return null;
        } finally {
            lock.unlock();
        }
    }

    private SearchNode pollValidNodeLocked() {
        boolean useEstimate;
        if (!dynamicAdaptation) {
            useEstimate = !hasIncumbent || justTakeFeasible || ((popCounter % baseEstimatePeriod) == 0L);
        } else if (justTakeFeasible) {
            useEstimate = true;
        } else if (!hasIncumbent) {
            // 90% Best-Estimate + 10% Best-Bound even without incumbent to avoid stalling on infeasible models
            useEstimate = (popCounter % 10L) != 0L;
        } else {
            double bestBound = peekBestOpenBoundLocked();
            double relGap = (Double.isFinite(bestBound) && Double.isFinite(globalCutoff))
                    ? Math.max(0.0, (globalCutoff - bestBound) / (1.0 + Math.abs(globalCutoff)))
                    : 1.0;
            long popsSinceInc = popCounter - lastIncumbentPop;
            int period;
            if (relGap < 0.02) {
                // Closing gap: favor Best-Bound strongly to prove optimality
                period = Math.min(16, Math.max(2, baseEstimatePeriod * 2));
            } else if ((relGap > 0.15 && popsSinceInc > 400L) || popsSinceInc > 1000L) {
                // Sustained primal stall or wide gap: moderately increase Best-Estimate share
                period = Math.max(2, Math.min(baseEstimatePeriod, Math.max(3, (baseEstimatePeriod * 2) / 3)));
            } else {
                period = baseEstimatePeriod;
            }
            useEstimate = (popCounter % period) == 0L;
        }
        PriorityQueue<SearchNode> primary = useEstimate ? bestEstimateQueue : bestBoundQueue;
        PriorityQueue<SearchNode> secondary = useEstimate ? bestBoundQueue : bestEstimateQueue;
        while (!primary.isEmpty()) {
            SearchNode node = primary.poll();
            if (node.removed) {
                continue;
            }
            node.removed = true;
            liveNodes--;
            approxLiveNodes = liveNodes;
            if (node.parentBound >= globalCutoff - 1e-9) {
                if (primary == bestBoundQueue) {
                    // bestBoundQueue is ascending in parentBound: all remaining open nodes are also cut off
                    bestBoundQueue.clear();
                    bestEstimateQueue.clear();
                    liveNodes = 0;
                    approxLiveNodes = 0;
                    return null;
                }
                continue;
            }
            popCounter++;
            if ((popCounter & 1023L) == 0L) {
                refreshHeapPressure();
            }
            while (!secondary.isEmpty() && secondary.peek().removed) {
                secondary.poll();
            }
            // Amortized O(1) compaction of lazy-deleted tombstones so dead nodes never leak heap memory
            int sweepThreshold = 2 * Math.max(1024, liveNodes);
            if (secondary.size() > sweepThreshold) {
                secondary.removeIf(n -> n.removed);
            }
            if (primary.size() > sweepThreshold) {
                primary.removeIf(n -> n.removed);
            }
            return node;
        }
        // Drain stale entries in secondary queue if primary became empty
        bestBoundQueue.clear();
        bestEstimateQueue.clear();
        liveNodes = 0;
        approxLiveNodes = 0;
        return null;
    }

    /**
     * Returns the current minimum parentBound among open nodes (or +inf if queue empty).
     */
    public double peekBestOpenBound() {
        lock.lock();
        try {
            return peekBestOpenBoundLocked();
        } finally {
            lock.unlock();
        }
    }

    private double peekBestOpenBoundLocked() {
        while (!bestBoundQueue.isEmpty()) {
            SearchNode top = bestBoundQueue.peek();
            if (top.removed) {
                bestBoundQueue.poll();
                continue;
            }
            return top.parentBound;
        }
        return Double.POSITIVE_INFINITY;
    }
}
