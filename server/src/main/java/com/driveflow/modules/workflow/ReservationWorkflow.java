package com.driveflow.modules.workflow;

import com.driveflow.modules.order.OrderData.Page;
import com.driveflow.modules.order.OrderData.Row;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Service
public class ReservationWorkflow {
    public static final String KEY = "reservationApproval";
    private final RuntimeService runtime;
    private final TaskService tasks;
    private final HistoryService history;
    private final JdbcClient db;

    public ReservationWorkflow(RuntimeService runtime, TaskService tasks, HistoryService history, JdbcClient db) {
        this.runtime = runtime;
        this.tasks = tasks;
        this.history = history;
        this.db = db;
    }

    public String start(String number) {
        return runtime.startProcessInstanceByKey(KEY, number).getId();
    }

    public void decide(String instance, String operator, String decision) {
        var task = tasks.createTaskQuery().processInstanceId(instance).taskDefinitionKey("review").singleResult();
        if (task == null) throw new IllegalStateException("待审订单缺少流程任务");
        tasks.setAssignee(task.getId(), operator);
        tasks.complete(task.getId(), Map.of("decision", decision));
    }

    public void terminate(String instance, String reason) {
        runtime.deleteProcessInstance(instance, reason);
    }

    public enum Scope { PENDING, DONE }
    public record Task(String taskId, String orderId, String orderNo, Instant createdAt) {}
    public record Step(String node, String result, Instant completedAt, String handledBy, String reason) {}
    public record ProcessView(String instanceId, String currentNode, List<String> completedNodes, List<Step> history) {}

    public Page<Task> page(Scope scope, int page, int size) {
        return page(scope, page, size, null);
    }

    @Transactional(readOnly = true)
    public Page<Task> page(Scope scope, int page, int size, Long storeId) {
        // 先按取车门店限制 Flowable 历史任务，再计数和分页，兼容已有流程实例。
        String from = """
                 FROM ACT_HI_TASKINST t JOIN rental_order o ON o.process_id=t.PROC_INST_ID_
                 WHERE t.TASK_DEF_KEY_='review' AND (:store IS NULL OR o.pickup_store_id=:store)
                 AND t.END_TIME_
                """ + (scope == Scope.PENDING ? " IS NULL" : " IS NOT NULL");
        long total = db.sql("SELECT COUNT(*)" + from).param("store", storeId).query(Long.class).single();
        var items = db.sql("SELECT t.ID_,o.id,o.order_no,t.START_TIME_" + from
                        + " ORDER BY t.START_TIME_ DESC,t.ID_ DESC LIMIT :size OFFSET :offset")
                .param("store", storeId).param("size", size).param("offset", (page - 1L) * size)
                .query((rs, n) -> new Task(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getTimestamp(4).toInstant())).list();
        return new Page<>(items, page, size, total);
    }

    @Transactional(readOnly = true)
    public ProcessView process(Row row) {
        var active = tasks.createTaskQuery().processInstanceId(row.processId()).singleResult();
        var steps = db.sql("""
                SELECT e.action,e.after_status,e.created_at,u.nickname,e.reason FROM order_event e
                LEFT JOIN user_account u ON e.actor_id=u.id
                WHERE e.order_id=? AND e.seq<=2 ORDER BY e.seq
                """).param(row.id()).query((rs,n) -> new Step(rs.getString(1), rs.getString(2),
                rs.getTimestamp(3).toInstant(), rs.getString(4), rs.getString(5))).list();
        // 取消或过期删除的待办也有结束时间，不能当作审批完成。
        var finished = history.createHistoricActivityInstanceQuery().processInstanceId(row.processId())
                .finished().list().stream().map(a -> a.getActivityId()).toList();
        boolean reviewed = steps.stream().anyMatch(s -> s.node().equals("APPROVE") || s.node().equals("REJECT"));
        var completed = List.of("submit", "review", "decision", "approve", "reject").stream()
                .filter(id -> reviewed || id.equals("submit")).filter(finished::contains).toList();
        return new ProcessView(row.processId(), active == null ? null : active.getTaskDefinitionKey(), completed, steps);
    }
}
