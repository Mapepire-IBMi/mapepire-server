package com.github.ibm.mapepire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Test;

/** Tests the pool that runs asynchronous requests. None of these tests connect to an IBM i. */
public class DataStreamProcessorThreadPoolTest {
    private static final long TIMEOUT_SECONDS = 10;

    private final CountDownLatch m_release = new CountDownLatch(1);
    private final Set<String> m_blockedThreadNames = ConcurrentHashMap.newKeySet();
    private ThreadPoolExecutor m_executor;

    @After
    public void tearDown() {
        m_release.countDown();
        if (null != m_executor) {
            m_executor.shutdownNow();
        }
    }

    /**
     * Submit a task that occupies a pool thread until the test releases it, and wait until the task is running so
     * that the pool's view of busy threads is up to date before the next submission.
     */
    private void submitBlocking() throws InterruptedException {
        final CountDownLatch started = new CountDownLatch(1);
        m_executor.execute(new Runnable() {
            @Override
            public void run() {
                m_blockedThreadNames.add(Thread.currentThread().getName());
                started.countDown();
                try {
                    m_release.await();
                } catch (final InterruptedException _e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        assertTrue("task did not start", started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    private void awaitActiveCount(final int _expected) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (_expected != m_executor.getActiveCount() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(_expected, m_executor.getActiveCount());
    }

    private void awaitPoolSize(final int _expected) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (_expected != m_executor.getPoolSize() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(_expected, m_executor.getPoolSize());
    }

    @Test
    public void growsToMaxBeforeQueueing() throws InterruptedException {
        m_executor = DataStreamProcessor.createRequestExecutor(3, 10, 5, 60000);
        for (int i = 0; i < 10; i++) {
            submitBlocking();
        }
        assertEquals(10, m_executor.getPoolSize());
        assertEquals(0, m_executor.getQueue().size());
    }

    @Test
    public void queuesOnlyOnceAtMax() throws InterruptedException {
        m_executor = DataStreamProcessor.createRequestExecutor(3, 10, 5, 60000);
        for (int i = 0; i < 10; i++) {
            submitBlocking();
        }
        for (int i = 0; i < 5; i++) {
            m_executor.execute(new Runnable() {
                @Override
                public void run() {
                    // Waits in the queue; no thread is free to run it while the pool is saturated
                }
            });
        }
        assertEquals(10, m_executor.getPoolSize());
        assertEquals(5, m_executor.getQueue().size());
    }

    @Test
    public void runsOnSubmittingThreadWhenPoolAndQueueAreFull() throws InterruptedException {
        m_executor = DataStreamProcessor.createRequestExecutor(2, 2, 1, 60000);
        submitBlocking();
        submitBlocking();
        m_executor.execute(new Runnable() {
            @Override
            public void run() {
                // Fills the single queue slot
            }
        });
        final Thread[] runner = new Thread[1];
        m_executor.execute(new Runnable() {
            @Override
            public void run() {
                runner[0] = Thread.currentThread();
            }
        });
        assertSame(Thread.currentThread(), runner[0]);
        assertEquals(2, m_executor.getPoolSize());
        assertEquals(1, m_executor.getQueue().size());
    }

    @Test
    public void lowersCoreSizeToMaxWhenMaxIsSmaller() {
        m_executor = DataStreamProcessor.createRequestExecutor(7, 3, 5, 60000);
        assertEquals(3, m_executor.getCorePoolSize());
        assertEquals(3, m_executor.getMaximumPoolSize());
    }

    @Test
    public void startsThreadsLazily() {
        m_executor = DataStreamProcessor.createRequestExecutor(7, 10, 5, 60000);
        assertEquals(0, m_executor.getPoolSize());
    }

    @Test
    public void reusesIdleThreadBeyondCoreInsteadOfGrowing() throws InterruptedException {
        m_executor = DataStreamProcessor.createRequestExecutor(1, 5, 5, 60000);
        submitBlocking();
        for (int i = 0; i < 10; i++) {
            final CountDownLatch done = new CountDownLatch(1);
            m_executor.execute(new Runnable() {
                @Override
                public void run() {
                    done.countDown();
                }
            });
            assertTrue("task did not run", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            awaitActiveCount(1);
        }
        assertEquals(2, m_executor.getPoolSize());
    }

    @Test
    public void shrinksToCoreSizeAfterIdleTimeout() throws InterruptedException {
        m_executor = DataStreamProcessor.createRequestExecutor(2, 6, 5, 200);
        for (int i = 0; i < 6; i++) {
            submitBlocking();
        }
        assertEquals(6, m_executor.getPoolSize());
        m_release.countDown();
        awaitPoolSize(2);
        Thread.sleep(500);
        assertEquals("core threads must not time out", 2, m_executor.getPoolSize());
    }

    @Test
    public void namesThreadsWithConsecutiveNumbers() throws InterruptedException {
        m_executor = DataStreamProcessor.createRequestExecutor(2, 6, 5, 60000);
        for (int i = 0; i < 6; i++) {
            submitBlocking();
        }
        assertEquals(6, m_blockedThreadNames.size());
        final TreeSet<Long> numbers = new TreeSet<Long>();
        for (final String name : m_blockedThreadNames) {
            assertTrue("unexpected thread name: " + name, name.matches("WebSocket-\\d+"));
            numbers.add(Long.valueOf(name.substring("WebSocket-".length())));
        }
        assertEquals("thread numbers must be consecutive", numbers.first().longValue() + 5, numbers.last().longValue());
    }
}
