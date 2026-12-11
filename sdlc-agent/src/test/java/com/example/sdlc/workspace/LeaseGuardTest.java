package com.example.sdlc.workspace;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 节点边界租约守卫：绑定、丢租约停手、作用域清理 */
class LeaseGuardTest {

    @AfterEach
    void tearDown() {
        LeaseGuard.clear();
    }

    @Test
    void 未绑定会话时节点检查直接放行() {
        assertThat(LeaseGuard.bound()).isFalse();
        LeaseGuard.ensureHeld(); // 不应抛异常，保证直接单测节点时行为不变
    }

    @Test
    void 在作用域内节点能感知到会话() throws Exception {
        WorkflowLease.LeaseSession session = WorkflowLease.LeaseSession.noop();
        AtomicBoolean checked = new AtomicBoolean();

        LeaseGuard.run(session, () -> {
            assertThat(LeaseGuard.bound()).isTrue();
            LeaseGuard.ensureHeld();
            checked.set(true);
            return null;
        });

        assertThat(checked).isTrue();
        assertThat(LeaseGuard.bound()).isFalse();
    }

    @Test
    void 作用域结束后清理ThreadLocal_避免线程复用串租约() throws Exception {
        LeaseGuard.run(WorkflowLease.LeaseSession.noop(), () -> null);
        assertThat(LeaseGuard.bound()).isFalse();
    }

    @Test
    void 节点检查在租约丢失时抛出冲突() throws Exception {
        // 直接让 lease.renew 返回 false，模拟租约被抢占；心跳线程会把 lost 置上
        WorkflowLease lease = org.mockito.Mockito.mock(WorkflowLease.class);
        WorkflowLease.Handle handle = new WorkflowLease.Handle("approval:t", "alice", Duration.ofSeconds(3), "tok");
        org.mockito.Mockito.when(lease.heartbeat(handle)).thenCallRealMethod();
        org.mockito.Mockito.when(lease.renew(handle)).thenReturn(false);

        assertThatThrownBy(() -> LeaseGuard.run(lease.heartbeat(handle), () -> {
            Thread.sleep(1500); // 等心跳线程 tick 一次把 lost 置上（间隔 1 秒）
            LeaseGuard.ensureHeld();
            return null;
        }))
                .isInstanceOf(LeaseConflictException.class);
    }

    @Test
    void 嵌套作用域结束后恢复外层会话() throws Exception {
        WorkflowLease.LeaseSession outer = WorkflowLease.LeaseSession.noop();
        LeaseGuard.run(outer, () -> {
            LeaseGuard.run(WorkflowLease.LeaseSession.noop(), () -> {
                assertThat(LeaseGuard.bound()).isTrue();
                return null;
            });
            assertThat(LeaseGuard.bound()).isTrue();
            LeaseGuard.ensureHeld();
            return null;
        });
    }

    @Test
    void 异常也会清理ThreadLocal() throws Exception {
        AtomicInteger count = new AtomicInteger();
        assertThatThrownBy(() -> LeaseGuard.run(WorkflowLease.LeaseSession.noop(), () -> {
            count.incrementAndGet();
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(count).hasValue(1);
        assertThat(LeaseGuard.bound()).isFalse();
    }
}
