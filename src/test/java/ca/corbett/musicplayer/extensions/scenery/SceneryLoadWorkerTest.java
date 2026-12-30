package ca.corbett.musicplayer.extensions.scenery;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link SceneryLoadWorker}: the background loader that keeps JSON
 * parsing, file I/O and image decoding out of the render loop (design doc
 * §3.8/§4.13). The worker is exercised with real SceneryLoader instances backed
 * by in-memory built-in scenery, plus loader subclasses that control timing and
 * failure behavior.
 */
class SceneryLoadWorkerTest {

    private static SceneryImage testScenery() {
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        return new SceneryImage(List.of(image), List.of("test"));
    }

    /**
     * Polls the worker until a result is published or the timeout expires.
     */
    private static SceneryImage awaitCompletion(SceneryLoadWorker worker, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            SceneryImage result = worker.pollCompleted();
            if (result != null) {
                return result;
            }
            Thread.sleep(10);
        }
        return null;
    }

    @Test
    void requestLoad_withBuiltInSceneryAvailable_shouldPublishCompletedScenery() throws Exception {
        // GIVEN a worker backed by a loader with in-memory built-in scenery:
        SceneryLoader loader = new SceneryLoader(null, List.of(testScenery()));
        SceneryLoadWorker worker = new SceneryLoadWorker(loader);
        worker.start();

        try {
            // WHEN we request a load:
            worker.requestLoad(List.of());

            // THEN a completed, usable SceneryImage should be published:
            SceneryImage result = awaitCompletion(worker, 5000);
            assertNotNull(result);
            assertNotNull(result.getRandomImage());
        }
        finally {
            worker.shutdown();
        }
    }

    @Test
    void requestLoad_withNewerRequestDuringLoad_shouldDiscardStaleResult() throws Exception {
        // GIVEN a loader whose first load blocks until we release it:
        CountDownLatch firstLoadStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstLoad = new CountDownLatch(1);
        AtomicInteger loadCount = new AtomicInteger();
        SceneryLoader blockingLoader = new SceneryLoader(null, List.of(testScenery())) {
            @Override
            public SceneryImage loadRandom(List<String> preferredTags) {
                if (loadCount.incrementAndGet() == 1) {
                    firstLoadStarted.countDown();
                    try {
                        releaseFirstLoad.await(5, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.loadRandom(preferredTags);
            }
        };
        SceneryLoadWorker worker = new SceneryLoadWorker(blockingLoader);
        worker.start();

        try {
            // WHEN the first load starts, and a newer request supersedes it:
            worker.requestLoad(List.of());
            assertTrue(firstLoadStarted.await(5, TimeUnit.SECONDS));
            worker.requestLoad(List.of());

            // AND we release the first (now stale) load:
            releaseFirstLoad.countDown();

            // THEN the worker should process the newer request and publish its result:
            SceneryImage result = awaitCompletion(worker, 5000);
            assertNotNull(result);

            // AND the loader should have run exactly once per request:
            assertEquals(2, loadCount.get());
        }
        finally {
            worker.shutdown();
        }
    }

    @Test
    void requestLoad_whenLoaderThrows_shouldNotKillWorkerAndShouldNotPublish() throws Exception {
        // GIVEN a loader whose first call blocks briefly and then throws:
        CountDownLatch firstLoadStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstLoad = new CountDownLatch(1);
        AtomicInteger loadCount = new AtomicInteger();
        SceneryLoader failingLoader = new SceneryLoader(null, List.of(testScenery())) {
            @Override
            public SceneryImage loadRandom(List<String> preferredTags) {
                if (loadCount.incrementAndGet() == 1) {
                    firstLoadStarted.countDown();
                    try {
                        releaseFirstLoad.await(5, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new RuntimeException("Simulated scenery decode failure");
                }
                return super.loadRandom(preferredTags);
            }
        };
        SceneryLoadWorker worker = new SceneryLoadWorker(failingLoader);
        worker.start();

        try {
            // WHEN the first load fails inside the worker:
            worker.requestLoad(List.of());
            assertTrue(firstLoadStarted.await(5, TimeUnit.SECONDS));
            releaseFirstLoad.countDown();

            // AND we immediately request a second load:
            worker.requestLoad(List.of());

            // THEN the worker should survive the exception and publish the second result
            // (exception isolation, design doc §3.8/§6 - a bad load must not kill anything):
            SceneryImage result = awaitCompletion(worker, 5000);
            assertNotNull(result);
            assertEquals(2, loadCount.get());
        }
        finally {
            worker.shutdown();
        }
    }

    @Test
    void shutdown_withWorkerRunning_shouldStopWorkerAndBeIdempotent() {
        // GIVEN a started worker:
        SceneryLoader loader = new SceneryLoader(null, List.of(testScenery()));
        SceneryLoadWorker worker = new SceneryLoadWorker(loader);
        worker.start();
        assertTrue(worker.isRunning());

        // WHEN we shut it down:
        worker.shutdown();

        // THEN it should no longer report as running, and a second shutdown should be safe:
        assertFalse(worker.isRunning());
        assertDoesNotThrow(worker::shutdown);
    }

    @Test
    void requestLoad_withoutStartingWorker_shouldNotPublishOrThrow() {
        // GIVEN a worker that was never started:
        SceneryLoader loader = new SceneryLoader(null, List.of(testScenery()));
        SceneryLoadWorker worker = new SceneryLoadWorker(loader);

        // WHEN we request a load:
        worker.requestLoad(List.of());

        // THEN nothing should ever be published, and nothing should blow up:
        assertNull(worker.pollCompleted());
        assertFalse(worker.isRunning());
    }

    @Test
    void requestLoad_withNullPreferredTags_shouldTreatAsNoFilterAndPublishScenery() throws Exception {
        // GIVEN a worker backed by a loader with in-memory built-in scenery:
        SceneryLoader loader = new SceneryLoader(null, List.of(testScenery()));
        SceneryLoadWorker worker = new SceneryLoadWorker(loader);
        worker.start();

        try {
            // WHEN we request a load with a null tag list (this is what the
            // visualizer used to pass when its property reload failed early,
            // and it used to blow up inside List.copyOf):
            worker.requestLoad(null);

            // THEN the request should be treated as "no filter" and still publish
            // a usable result:
            SceneryImage result = awaitCompletion(worker, 5000);
            assertNotNull(result);
            assertNotNull(result.getRandomImage());
        }
        finally {
            worker.shutdown();
        }
    }
}