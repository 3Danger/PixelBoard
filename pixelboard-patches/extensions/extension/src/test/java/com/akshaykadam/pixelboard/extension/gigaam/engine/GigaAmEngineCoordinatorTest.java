package com.akshaykadam.pixelboard.extension.gigaam.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * Pure JVM tests for {@link GigaAmEngineCoordinator} cancellation semantics.
 */
public final class GigaAmEngineCoordinatorTest {
    @Test
    public void cancelledCallsSkipModelLoadAndPreservePendingTrimUnload() throws Exception {
        final AtomicInteger asrCreated = new AtomicInteger(0);
        final AtomicInteger asrClosed = new AtomicInteger(0);
        final AtomicInteger vadCreated = new AtomicInteger(0);
        final AtomicInteger vadClosed = new AtomicInteger(0);

        GigaAmEngineCoordinator coordinator = new GigaAmEngineCoordinator(
                new GigaAmEngineCoordinator.EngineFactory() {
                    @Override
                    public GigaAmEngineCoordinator.AsrHandle createAsr(File modelsDir) {
                        asrCreated.incrementAndGet();
                        return new GigaAmEngineCoordinator.AsrHandle() {
                            @Override
                            public String transcribe(float[] samples) {
                                return "ok";
                            }

                            @Override
                            public void close() {
                                asrClosed.incrementAndGet();
                            }
                        };
                    }

                    @Override
                    public GigaAmEngineCoordinator.VadHandle createVad(File vadFile) {
                        vadCreated.incrementAndGet();
                        return new GigaAmEngineCoordinator.VadHandle() {
                            @Override
                            public float speechProbability(float[] frame512) {
                                return 0.5f;
                            }

                            @Override
                            public void reset() {
                            }

                            @Override
                            public void close() {
                                vadClosed.incrementAndGet();
                            }
                        };
                    }
                });

        File fakeDir = new File("/tmp/gigaam-coord-test");
        assertEquals("ok", coordinator.transcribe(fakeDir, new float[1600]));
        assertEquals(1, asrCreated.get());

        // Trigger trim memory, then submit cancelled VAD and ASR calls.
        coordinator.onTrimMemory();
        GigaAmEngineCoordinator.CancellationCheck cancelled =
                new GigaAmEngineCoordinator.CancellationCheck() {
                    @Override
                    public boolean isCancelled() {
                        return true;
                    }
                };
        try {
            coordinator.evaluateVad(fakeDir, new float[512], true, cancelled);
            fail("Expected CancellationException from evaluateVad");
        } catch (CancellationException expected) {
            assertTrue(expected.getMessage().contains("cancelled"));
        }
        try {
            coordinator.transcribe(fakeDir, new float[1600], cancelled);
            fail("Expected CancellationException from transcribe");
        } catch (CancellationException expected) {
            assertTrue(expected.getMessage().contains("cancelled"));
        }

        // Wait for pending trim unload to finish on the single-thread inference executor.
        coordinator.unloadAllSync();
        assertEquals(0, vadCreated.get());
        assertEquals(1, asrCreated.get());
        assertEquals(1, asrClosed.get());
        assertEquals(0, vadClosed.get());
    }
}
