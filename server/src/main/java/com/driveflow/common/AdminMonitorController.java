package com.driveflow.common;

import com.driveflow.modules.user.entity.Account.UserView;
import com.sun.management.OperatingSystemMXBean;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * C 稳定性监测：仅管理员读取当前 JVM、进程 CPU、内存及 Hikari 连接池的快照。
 * 不返回数据库地址、凭据、线程栈或请求数据，不能替代业务健康检查。
 */
@RestController
@RequestMapping("/api/v1/admin/monitor")
public class AdminMonitorController {
    private final HikariDataSource pool;
    private final Clock clock;

    public AdminMonitorController(HikariDataSource pool, Clock clock) {
        this.pool = pool;
        this.clock = clock;
    }

    @GetMapping
    public ApiResponse<Map<String, Object>> snapshot(@AuthenticationPrincipal UserView actor) {
        if (actor == null || !"ADMIN".equals(actor.role())) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
        Instant now = clock.instant();
        Runtime runtime = Runtime.getRuntime();
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        OperatingSystemMXBean os =
                (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        HikariPoolMXBean hikari = pool.getHikariPoolMXBean();

        Map<String, Object> process = new LinkedHashMap<>();
        process.put("pid", ProcessHandle.current().pid());
        process.put("uptimeMs", ManagementFactory.getRuntimeMXBean().getUptime());
        process.put("startedAt", Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()));
        process.put("availableProcessors", runtime.availableProcessors());

        Map<String, Object> cpu = new LinkedHashMap<>();
        cpu.put("processPercent", ratioPercent(os.getProcessCpuLoad()));
        cpu.put("systemPercent", ratioPercent(os.getCpuLoad()));
        long cpuTime = os.getProcessCpuTime();
        cpu.put("processTimeMs", cpuTime < 0 ? null : Math.round(cpuTime / 1_000_000.0));

        Map<String, Object> memory = new LinkedHashMap<>();
        memory.put("heapUsedBytes", heap.getUsed());
        memory.put("heapCommittedBytes", heap.getCommitted());
        memory.put("heapMaxBytes", heap.getMax());
        memory.put("nonHeapUsedBytes", nonHeap.getUsed());
        long virtualMemory = os.getCommittedVirtualMemorySize();
        memory.put("committedVirtualBytes", virtualMemory < 0 ? null : virtualMemory);

        Map<String, Object> threadSnapshot = new LinkedHashMap<>();
        threadSnapshot.put("live", threads.getThreadCount());
        threadSnapshot.put("daemon", threads.getDaemonThreadCount());
        threadSnapshot.put("peak", threads.getPeakThreadCount());

        Map<String, Object> connections = new LinkedHashMap<>();
        connections.put("active", hikari == null ? null : hikari.getActiveConnections());
        connections.put("idle", hikari == null ? null : hikari.getIdleConnections());
        connections.put("total", hikari == null ? null : hikari.getTotalConnections());
        connections.put("awaiting", hikari == null ? null : hikari.getThreadsAwaitingConnection());
        connections.put("max", pool.getMaximumPoolSize());

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("timestamp", now);
        snapshot.put("process", process);
        snapshot.put("cpu", cpu);
        snapshot.put("memory", memory);
        snapshot.put("threads", threadSnapshot);
        snapshot.put("connectionPool", connections);
        return ApiResponse.ok(snapshot);
    }

    private static Double ratioPercent(double ratio) {
        return ratio < 0 ? null : Math.round(ratio * 10_000.0) / 100.0;
    }
}
