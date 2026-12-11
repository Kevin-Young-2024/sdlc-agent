package com.example.sdlc.workspace;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 孤儿沙箱回收：从"7 天"改成"按活跃度"。
 *
 * 这几个用例的意义在于**不能删错**比"能删掉"更重要：
 * 一个正在等审批的沙箱被删掉，审批通过后变更集就没了，且不可恢复。
 */
class WorkspaceOrphanCleanupTest extends GitTestBase {

    private Path workspaceRoot() {
        return Path.of(props.getWorkspaceDir()).toAbsolutePath().normalize();
    }

    /** 把目录 mtime 推到过去，模拟"很久没被触碰" */
    private void age(Path dir, java.time.Duration howOld) throws IOException {
        FileTime past = FileTime.from(Instant.now().minus(howOld));
        Files.setLastModifiedTime(dir, past);
        // 目录里的文件也一起推，避免某些实现按文件时间判断
        try (var files = Files.list(dir)) {
            for (Path p : files.toList()) {
                Files.setLastModifiedTime(p, past);
            }
        }
    }

    private WorkspaceRegistry registry(Set<String> pending) {
        return new WorkspaceRegistry(props, repo.toString(), () -> pending) {};
    }

    @Test
    void 超过静默期且无人引用的目录被回收() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();
        Path dir = sandbox.dir();
        age(dir, java.time.Duration.ofHours(5));

        props.setWorkspaceOrphanGraceMinutes(120);
        registry(Set.of()).cleanupOrphans();

        // 原先是"7 天内一律保留"，异常中断的目录最长残留一周；现在按活跃度判断
        assertThat(Files.exists(dir)).isFalse();
    }

    @Test
    void 还在静默期内的目录不动() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();
        Path dir = sandbox.dir();

        props.setWorkspaceOrphanGraceMinutes(120);
        registry(Set.of()).cleanupOrphans();

        // 刚建出来的目录很可能正被使用，不能"重启就清"
        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    void 有待审批断点的目录即使很旧也保留() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();
        Path dir = sandbox.dir();
        age(dir, java.time.Duration.ofDays(10));

        props.setWorkspaceOrphanGraceMinutes(1);
        // 断点在库里等着人决策：这个沙箱是断点的一部分，删了审批就没法恢复
        registry(Set.of(sandbox.id())).cleanupOrphans();

        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    void 本进程注册表里的沙箱不会被自己回收() throws IOException {
        WorkspaceRegistry registry = registry(Set.of());
        ManagedWorkspace ws = registry.create();
        Path dir = Path.of(props.getWorkspaceDir()).toAbsolutePath().normalize().resolve(ws.id());
        age(dir, java.time.Duration.ofDays(10));

        props.setWorkspaceOrphanGraceMinutes(1);
        registry.cleanupOrphans();

        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    void 查询待审批断点失败时本轮不清理任何目录() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();
        Path dir = sandbox.dir();
        age(dir, java.time.Duration.ofDays(10));

        props.setWorkspaceOrphanGraceMinutes(1);
        // 查询抛异常 = 不知道谁在用 → 保守选择全部保留，宁可占磁盘也不误删
        WorkspaceRegistry failing = new WorkspaceRegistry(props, repo.toString(), () -> {
            throw new IllegalStateException("DB down");
        }) {};
        failing.cleanupOrphans();

        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    void 目录mtime被备份工具刷新_但标记很旧仍回收() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();
        Path dir = sandbox.dir();
        // 备份工具把目录 mtime 刷成"刚刚"，但标记文件说明本服务很久没碰过它
        Files.setLastModifiedTime(dir, FileTime.from(Instant.now()));
        Files.createDirectories(workspaceRoot().resolve(WorkspaceRegistry.ACTIVITY_DIR));
        Files.writeString(
                workspaceRoot().resolve(WorkspaceRegistry.ACTIVITY_DIR).resolve(sandbox.id()),
                Instant.now().minus(java.time.Duration.ofDays(10)).toString(),
                StandardCharsets.UTF_8);

        props.setWorkspaceOrphanGraceMinutes(1);
        registry(Set.of()).cleanupOrphans();

        assertThat(Files.exists(dir)).isFalse();
    }

    @Test
    void 标记很新即使目录mtime很旧也保留() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();
        Path dir = sandbox.dir();
        age(dir, java.time.Duration.ofDays(10));
        Files.createDirectories(workspaceRoot().resolve(WorkspaceRegistry.ACTIVITY_DIR));
        Files.writeString(
                workspaceRoot().resolve(WorkspaceRegistry.ACTIVITY_DIR).resolve(sandbox.id()),
                Instant.now().toString(), StandardCharsets.UTF_8);

        props.setWorkspaceOrphanGraceMinutes(1);
        registry(Set.of()).cleanupOrphans();

        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    void 回收时同步删除活跃标记_避免activity目录无限增长() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();
        Path dir = sandbox.dir();
        age(dir, java.time.Duration.ofDays(10));
        Files.createDirectories(workspaceRoot().resolve(WorkspaceRegistry.ACTIVITY_DIR));
        Path marker = workspaceRoot().resolve(WorkspaceRegistry.ACTIVITY_DIR).resolve(sandbox.id());
        Files.writeString(marker, Instant.now().minus(java.time.Duration.ofDays(10)).toString(),
                StandardCharsets.UTF_8);

        props.setWorkspaceOrphanGraceMinutes(1);
        registry(Set.of()).cleanupOrphans();

        assertThat(Files.exists(marker)).isFalse();
    }

    @Test
    void 直接操作ManagedWorkspace的旁路也会刷新标记() throws IOException {
        WorkspaceRegistry registry = registry(Set.of());
        ManagedWorkspace ws = registry.create();
        Path marker = workspaceRoot().resolve(WorkspaceRegistry.ACTIVITY_DIR).resolve(ws.id());
        Instant stale = Instant.now().minus(java.time.Duration.ofDays(10));
        Files.writeString(marker, stale.toString(), StandardCharsets.UTF_8);

        // 不走 registry.get()，直接拿沙箱对象写文件：这是 P13 标记方案漏掉的旁路
        ws.tools().writeFile("activity-check.md", "hello", "验证活跃标记");
        Instant afterTools = Instant.parse(Files.readString(marker, StandardCharsets.UTF_8).trim());
        assertThat(afterTools).isAfter(stale);

        Files.writeString(marker, stale.toString(), StandardCharsets.UTF_8);
        ws.peek(); // 状态机入口
        assertThat(Instant.parse(Files.readString(marker, StandardCharsets.UTF_8).trim()))
                .isAfter(stale);
    }

    @Test
    void 显式移除沙箱时同步删除活跃标记() throws IOException {
        WorkspaceRegistry registry = registry(Set.of());
        ManagedWorkspace ws = registry.create();
        Path marker = workspaceRoot().resolve(WorkspaceRegistry.ACTIVITY_DIR).resolve(ws.id());
        assertThat(Files.isRegularFile(marker)).isTrue();

        registry.remove(ws.id());

        assertThat(Files.isRegularFile(marker)).isFalse();
    }

    @Test
    void 只清理ws前缀的目录() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();
        age(sandbox.dir(), java.time.Duration.ofDays(10));

        Path unrelated = workspaceRoot().resolve("keep-me");
        Files.createDirectories(unrelated);
        Files.writeString(unrelated.resolve("note.txt"), "人工放置的目录", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(unrelated, FileTime.from(Instant.now().minus(java.time.Duration.ofDays(30))));

        props.setWorkspaceOrphanGraceMinutes(1);
        registry(Set.of()).cleanupOrphans();

        assertThat(Files.exists(unrelated)).isTrue();
    }
}
