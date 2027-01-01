package ca.corbett.musicplayer.extensions.scenery;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Loads {@link SceneryImage} objects on a dedicated background thread so the
 * visualization render loop never pays for file I/O, JSON parsing, or image
 * decoding (design doc §3.8 "existing scenery stalls" and §4.13).
 *
 * <h2>Handoff model</h2>
 * The render thread calls {@link #requestLoad(List)} (non-blocking) and later
 * picks up finished work with {@link #pollCompleted()} (non-blocking). The
 * worker publishes a completed, immutable {@link SceneryImage} through an
 * {@link AtomicReference}; all visualizer state mutation and all Graphics2D
 * use stay on the render thread, per the design doc's threading rules (§7).
 *
 * <h2>Stale requests</h2>
 * Every request carries a generation number. If a newer request arrives while
 * a load is in flight, the in-flight result is discarded when it completes and
 * the worker immediately processes the newer request ("reject late frames",
 * design doc §3.8). ImageIO reads cannot be interrupted, so a superseded load
 * may still run to completion; its result is simply never published.
 *
 * <h2>Lifecycle</h2>
 * One worker per {@link SceneryVisualizer} run: {@link #start()} from
 * initialize(), {@link #shutdown()} from stop(). The thread is a daemon, so a
 * missed shutdown cannot hold up JVM exit.
 *
 * @author <a href="https://github.com/scorbo2">scorbo2</a> (with help from Ranger 1!)
 * @since 5.0.0
 */
class SceneryLoadWorker {

    private static final Logger log = Logger.getLogger(SceneryLoadWorker.class.getName());

    /** How long (ms) the idle worker waits between checking for shutdown. */
    private static final long IDLE_POLL_INTERVAL_MS = 250;

    /** How long (ms) shutdown() waits for the worker to exit before giving up. */
    private static final long SHUTDOWN_JOIN_TIMEOUT_MS = 2000;

    private final SceneryLoader loader;

    // Request state, guarded by requestLock:
    private final Object requestLock = new Object();
    private long requestedGeneration;
    private List<String> pendingTags = List.of();
    private boolean requestPending;
    private boolean running;

    // Result handoff: written by the worker thread, consumed by the render thread:
    private final AtomicReference<SceneryImage> completedScenery = new AtomicReference<>();

    private Thread workerThread;

    SceneryLoadWorker(SceneryLoader loader) {
        this.loader = loader;
    }

    /**
     * Starts the background thread. Must be called before any requestLoad(),
     * and is safe to call more than once (subsequent calls are no-ops).
     */
    void start() {
        synchronized (requestLock) {
            if (running) {
                return;
            }
            running = true;
        }
        workerThread = new Thread(this::runLoop, "SceneryLoadWorker");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    /**
     * Requests a scenery load. Non-blocking: the actual load (JSON parsing,
     * file I/O, image decoding) happens on the worker thread. If a load is
     * already in flight, this request supersedes it and the stale result will
     * be discarded; if an earlier request has not been picked up yet, the two
     * coalesce into this one (latest wins).
     *
     * @param preferredTags tag filter for the scenery selection; copied
     *                      defensively, so the caller may mutate its list afterwards.
     *                      Null is accepted and treated as "no filter": a null here
     *                      means the caller's config load failed upstream, and it is
     *                      better to show unfiltered scenery than to crash the
     *                      visualizer on startup.
     */
    void requestLoad(List<String> preferredTags) {
        synchronized (requestLock) {
            requestedGeneration++;
            pendingTags = (preferredTags == null) ? List.of() : List.copyOf(preferredTags);
            requestPending = true;
            requestLock.notifyAll();
        }
    }

    /**
     * Returns a completed scenery object if one is waiting, otherwise null.
     * Non-blocking, and consumes the result (the next call returns null until
     * another load completes). Must be called from the render thread only.
     */
    SceneryImage pollCompleted() {
        return completedScenery.getAndSet(null);
    }

    /**
     * Stops the worker thread and waits briefly for it to exit. A load that is
     * still in flight is allowed to finish (ImageIO reads are not interruptible),
     * but its result is never published. Images owned by the loader are never
     * flushed here (design doc §4.8: do not flush images still in use by a
     * loader). Safe to call more than once, and safe to call while a load is
     * in flight.
     */
    void shutdown() {
        synchronized (requestLock) {
            running = false;
            requestLock.notifyAll();
        }
        Thread threadToJoin = workerThread;
        if (threadToJoin != null) {
            try {
                threadToJoin.join(SHUTDOWN_JOIN_TIMEOUT_MS);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            workerThread = null;
        }
    }

    /**
     * Returns true while the worker is expected to be running. Useful for
     * tests and for defensive re-initialization.
     */
    boolean isRunning() {
        synchronized (requestLock) {
            return running;
        }
    }

    private void runLoop() {
        while (true) {
            long generation;
            List<String> tags;

            synchronized (requestLock) {
                while (!requestPending && running) {
                    try {
                        requestLock.wait(IDLE_POLL_INTERVAL_MS);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (!running) {
                    return;
                }
                generation = requestedGeneration;
                tags = pendingTags;
                requestPending = false;
            }

            // The load itself - file I/O, JSON parsing, ImageIO decoding - runs
            // outside the lock. This is the exact work the design doc wants off
            // the render thread:
            SceneryImage loaded = null;
            try {
                loaded = loader.loadRandom(tags);
            }
            catch (Throwable t) {
                // Exception isolation (design doc §3.8/§6): a bad load must not
                // kill the worker or propagate anywhere near the render loop.
                // The current scenery simply stays on screen until a later
                // request succeeds.
                log.log(Level.SEVERE, "SceneryLoadWorker: unexpected error while loading scenery", t);
            }

            synchronized (requestLock) {
                if (!running) {
                    return;
                }
                if (generation == requestedGeneration && loaded != null) {
                    // Still the latest request: publish for the render thread.
                    completedScenery.set(loaded);
                }
                // Otherwise the result is stale (a newer request superseded it)
                // or the load failed; either way we loop and pick up whatever
                // is pending now.
            }
        }
    }
}