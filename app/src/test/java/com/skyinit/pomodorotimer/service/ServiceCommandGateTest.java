package com.skyinit.pomodorotimer.service;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link ServiceCommandGate} 纯 Java 测试（无 Android 依赖）。
 * Pure-Java tests for the command readiness gate.
 */
public class ServiceCommandGateTest {

    /** 可控的就绪源：手动触发"初始化完成"或"初始化失败（不回调）"。 */
    private static final class FakeReadiness implements ServiceCommandGate.Readiness {
        boolean ready;
        boolean allowed = true;
        final List<Runnable> callbacks = new ArrayList<>();

        @Override
        public boolean isReady() {
            return ready;
        }

        @Override
        public boolean isInitializationAllowed() {
            return allowed;
        }

        @Override
        public void requestInitialization(Runnable onReady) {
            callbacks.add(onReady);
        }

        /** 模拟初始化成功：置就绪并回调全部已登记回调。 */
        void completeInit() {
            ready = true;
            List<Runnable> copy = new ArrayList<>(callbacks);
            callbacks.clear();
            for (Runnable r : copy) {
                r.run();
            }
        }

        /** 模拟初始化失败：宿主丢弃回调，不置就绪。 */
        void failInit() {
            callbacks.clear();
        }
    }

    private FakeReadiness readiness;
    private List<String> executed;
    private ServiceCommandGate<String> gate;

    @Before
    public void setUp() {
        readiness = new FakeReadiness();
        executed = new ArrayList<>();
        gate = new ServiceCommandGate<>(readiness, executed::add);
    }

    @Test
    public void ready_executesNow() {
        readiness.ready = true;
        assertEquals(ServiceCommandGate.Admission.EXECUTE_NOW, gate.admit("a"));
        assertTrue("caller executes synchronously; gate must not", executed.isEmpty());
    }

    @Test
    public void notReady_queuesInOrder_thenDrainsOnReady() {
        assertEquals(ServiceCommandGate.Admission.DEFERRED, gate.admit(null));
        assertEquals(ServiceCommandGate.Admission.DEFERRED, gate.admit("SESSION_COMPLETE"));
        assertEquals(2, gate.pendingCount());
        assertTrue(executed.isEmpty());

        readiness.completeInit();

        assertEquals(Arrays.asList(null, "SESSION_COMPLETE"), executed);
        assertFalse(gate.hasPending());
    }

    @Test
    public void duplicateReadyCallbacks_drainOnlyOnce() {
        gate.admit("a");
        gate.admit("b");
        assertEquals("one request per deferral (acts as retry)", 2, readiness.callbacks.size());
        readiness.completeInit();
        assertEquals(Arrays.asList("a", "b"), executed);
    }

    /** 已就绪但仍有更早的排队命令：新命令不得越过旧命令。 */
    @Test
    public void readyWithBacklog_preservesOrder() {
        gate.admit("old");
        readiness.ready = true;
        assertEquals(ServiceCommandGate.Admission.DEFERRED, gate.admit("new"));
        // 此时回调队列里有 "old" 与 "new" 各自登记的回调
        readiness.completeInit();
        assertEquals(Arrays.asList("old", "new"), executed);
    }

    @Test
    public void initFailure_keepsQueue_andNextCommandRetries() {
        gate.admit("a");
        readiness.failInit();
        assertEquals(1, gate.pendingCount());

        gate.admit("b");
        assertEquals(1, readiness.callbacks.size());
        readiness.completeInit();
        assertEquals(Arrays.asList("a", "b"), executed);
    }

    @Test
    public void consentNotAccepted_rejects() {
        readiness.allowed = false;
        assertEquals(ServiceCommandGate.Admission.REJECTED, gate.admit("a"));
        assertEquals(0, gate.pendingCount());
        assertTrue(readiness.callbacks.isEmpty());
    }

    @Test
    public void dispose_dropsQueue_andIgnoresLateCallback() {
        gate.admit("a");
        gate.dispose();
        readiness.completeInit();
        assertTrue(executed.isEmpty());
        assertEquals(ServiceCommandGate.Admission.REJECTED, gate.admit("b"));
    }

    @Test
    public void disposeDuringDrain_stopsRemainingCommands() {
        List<String> seen = new ArrayList<>();
        ServiceCommandGate<String>[] holder = new ServiceCommandGate[1];
        holder[0] = new ServiceCommandGate<>(readiness, command -> {
            seen.add(command);
            holder[0].dispose(); // 模拟执行第一条命令时 Service 被销毁
        });
        holder[0].admit("a");
        holder[0].admit("b");
        readiness.completeInit();
        assertEquals(Arrays.asList("a"), seen);
    }

    @Test
    public void overflow_dropsOldest() {
        for (int i = 0; i < ServiceCommandGate.MAX_PENDING; i++) {
            assertEquals(ServiceCommandGate.Admission.DEFERRED, gate.admit("c" + i));
        }
        assertEquals(ServiceCommandGate.Admission.DEFERRED_DROPPED_OLDEST, gate.admit("last"));
        assertEquals(ServiceCommandGate.MAX_PENDING, gate.pendingCount());
        readiness.completeInit();
        assertEquals("c1", executed.get(0));
        assertEquals("last", executed.get(executed.size() - 1));
    }
}
