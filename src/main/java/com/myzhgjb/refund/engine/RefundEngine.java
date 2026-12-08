package com.myzhgjb.refund.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.refund.approval.ApprovalJournal;
import com.myzhgjb.refund.audit.AuditService;
import com.myzhgjb.refund.checkpoint.Checkpoint;
import com.myzhgjb.refund.checkpoint.CheckpointStore;
import com.myzhgjb.refund.domain.RefundOrder;
import com.myzhgjb.refund.idempotency.IdempotencyService;
import com.myzhgjb.refund.statemachine.RefundState;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 退货退款编排引擎。
 *
 * <p>三个核心约束：</p>
 * <ul>
 *   <li><b>金额分级审批</b>：&lt;200 一级、&lt;2000 两级、≥2000 三级，级数不够不允许放款；</li>
 *   <li><b>退款幂等</b>：幂等键 = 退货单号 + 金额，重复点"退款"只有一笔；</li>
 *   <li><b>超时升级</b>：审批挂起超过阈值自动加一级，防止单据烂在客服手里。</li>
 * </ul>
 */
@Service
public class RefundEngine {

    private final Map<String, RefundOrder> orders = new ConcurrentHashMap<>();
    private final CheckpointStore checkpointStore;
    private final IdempotencyService idempotency;
    private final AuditService audit;
    private final ApprovalJournal journal;
    private final long escalateAfterMs;
    private final ObjectMapper mapper = new ObjectMapper();

    public RefundEngine(CheckpointStore checkpointStore,
                        IdempotencyService idempotency,
                        AuditService audit,
                        ApprovalJournal journal,
                        @Value("${app.approval-escalate-ms:180000}") long escalateAfterMs) {
        this.checkpointStore = checkpointStore;
        this.idempotency = idempotency;
        this.audit = audit;
        this.journal = journal;
        this.escalateAfterMs = escalateAfterMs;
    }

    /** 启动时把未完结退款单从检查点捞回内存，审批进度随之恢复 */
    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                RefundOrder r = mapper.readValue(last.get().payload(), RefundOrder.class);
                if (!r.state().isTerminal()) {
                    orders.putIfAbsent(r.returnNo, r);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ 申请

    public synchronized RefundOrder createRefund(String orderNo, String customer, String skuName,
                                                 int qty, long amountCents, String reason) {
        String returnNo = "RTN" + System.currentTimeMillis() % 10_000_000;
        RefundOrder r = RefundOrder.create(returnNo,
                orderNo == null || orderNo.isBlank() ? "SO-" + returnNo : orderNo,
                customer == null || customer.isBlank() ? "买家" : customer,
                skuName == null || skuName.isBlank() ? "默认商品" : skuName,
                qty <= 0 ? 1 : qty,
                Math.max(amountCents, 100L),
                reason == null || reason.isBlank() ? "七天无理由" : reason);
        orders.put(returnNo, r);
        checkpoint(r, "apply");
        audit.record(returnNo, "apply", "买家", "提交退货申请",
                r.skuName + " × " + r.qty + " / ¥" + RefundOrder.yuan(r.amountCents)
                        + " / 需 " + r.requiredLevels + " 级审批", 0, "OK");
        return r;
    }

    /** 进入审批：把审批链一次性冻结进快照，避免后续金额/级数被改动 */
    public synchronized RefundOrder startReview(String returnNo) {
        RefundOrder r = require(returnNo);
        if (r.state() == RefundState.REVIEWING) {
            return r;
        }
        transition(r, RefundState.REVIEWING, "review-start");
        audit.record(returnNo, "review", "系统", "进入审批链",
                "按金额分级需 " + r.requiredLevels + " 级，当前第 1 级（" + RefundState.roleOf(1) + "）", 0, "OK");
        return r;
    }

    // ------------------------------------------------------------ 审批

    /**
     * 当前级审批通过。
     * 级数未满足时停在 REVIEWING 并推进到下一级；全部通过才进 APPROVED（可退款）。
     */
    public synchronized Map<String, Object> approve(String returnNo, String operator, String comment) {
        RefundOrder r = require(returnNo);
        if (r.state() != RefundState.REVIEWING) {
            throw new IllegalStateException("当前状态不允许审批: " + r.state
                    + (r.state() == RefundState.APPROVED ? "（已审批通过，等待退款）" : ""));
        }
        int level = r.currentLevel;
        String role = RefundState.roleOf(level);
        String op = operator == null || operator.isBlank() ? role : operator;
        String note = comment == null || comment.isBlank() ? "同意退款" : comment;
        r.approvals.add(new RefundOrder.ApprovalStep(level, role, op, "APPROVED", note,
                Instant.now().toString()));
        r.lastDecisionMillis = System.currentTimeMillis();
        journal.append(returnNo, level, role, op, "APPROVED", note);

        if (level < r.requiredLevels) {
            r.currentLevel = level + 1;
            checkpoint(r, "approve-L" + level);
            audit.record(returnNo, "approve", op, "第 " + level + " 级审批通过",
                    "进入第 " + r.currentLevel + " 级（" + RefundState.roleOf(r.currentLevel) + "）", 0, "OK");
        } else {
            transition(r, RefundState.APPROVED, "approved");
            audit.record(returnNo, "approve", op, "全部审批通过",
                    "共 " + r.requiredLevels + " 级，可退款 ¥" + RefundOrder.yuan(r.amountCents), 0, "OK");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("refund", r.toView());
        m.put("approvedAll", r.state() == RefundState.APPROVED);
        return m;
    }

    public synchronized RefundOrder reject(String returnNo, String operator, String comment) {
        RefundOrder r = require(returnNo);
        if (r.state().isTerminal() || r.state() == RefundState.APPROVED
                || r.state() == RefundState.REFUNDING) {
            throw new IllegalStateException("当前状态不允许驳回: " + r.state);
        }
        String op = operator == null || operator.isBlank() ? "客服主管" : operator;
        r.approvals.add(new RefundOrder.ApprovalStep(r.currentLevel,
                RefundState.roleOf(r.currentLevel), op, "REJECTED",
                comment == null ? "不符合退货条件" : comment, Instant.now().toString()));
        r.lastDecisionMillis = System.currentTimeMillis();
        journal.append(returnNo, r.currentLevel, RefundState.roleOf(r.currentLevel), op, "REJECTED",
                comment == null ? "不符合退货条件" : comment);
        transition(r, RefundState.REJECTED, "rejected");
        audit.record(returnNo, "reject", op, "驳回退款申请",
                comment == null ? "不符合退货条件" : comment, 0, "REJECTED");
        return r;
    }

    // ------------------------------------------------------------ 退款

    /**
     * 退款。幂等键 = 退货单号 + 金额：
     * 同一个单子无论点多少次，只产生一笔退款流水，重复调用返回原流水号。
     *
     * @param simulateFail 演示用：模拟退款通道超时
     */
    public synchronized Map<String, Object> refund(String returnNo, boolean simulateFail) {
        RefundOrder r = require(returnNo);
        Map<String, Object> view = new LinkedHashMap<>();
        if (r.state() == RefundState.REFUNDED) {
            view.put("refund", r.toView());
            view.put("duplicated", true);
            view.put("message", "已退款，返回原退款流水 " + r.refundNo + "，未重复打款");
            return view;
        }
        if (r.state() != RefundState.APPROVED) {
            throw new IllegalStateException("尚未审批通过，不能退款。当前状态: " + r.state);
        }

        if (simulateFail) {
            r.refundAttempts++;
            r.lastRefundError = "退款通道超时（银行无响应）";
            r.touch();
            checkpoint(r, "refund-fail");
            audit.record(returnNo, "refund", "退款通道", "退款失败",
                    r.lastRefundError + "，第 " + r.refundAttempts + " 次尝试", 1200, "FAIL");
            view.put("refund", r.toView());
            view.put("failed", true);
            view.put("message", "退款失败：" + r.lastRefundError + "，可重试（同一幂等键不会重复打款）");
            return view;
        }

        String bizKey = r.returnNo + ":REFUND";
        String key = idempotency.key(bizKey, String.valueOf(r.amountCents));
        String refundNo = idempotency.execute(key, bizKey,
                () -> "RF" + String.format("%08d", Math.abs((r.returnNo + r.amountCents).hashCode()) % 100_000_000),
                s -> s, s -> s, () -> null);

        transition(r, RefundState.REFUNDING, "refund-start");
        r.refundNo = refundNo;
        r.refundAttempts++;
        r.lastRefundError = null;
        transition(r, RefundState.REFUNDED, "refunded");
        audit.record(r.returnNo, "refund", "退款通道", "退款成功",
                refundNo + " / ¥" + RefundOrder.yuan(r.amountCents), 860, "OK");
        view.put("refund", r.toView());
        view.put("duplicated", false);
        view.put("message", "退款成功，流水号 " + refundNo);
        return view;
    }

    // ------------------------------------------------------------ 超时升级

    /**
     * 审批超时自动升级：挂起超过阈值且未升级的单，审批级数 +1（最多三级），
     * 并写检查点。只升级不放行——超时不能让敏感操作自动通过。
     */
    public synchronized List<Map<String, Object>> escalateStale() {
        List<Map<String, Object>> escalated = new ArrayList<>();
        for (RefundOrder r : orders.values()) {
            if (r.state() != RefundState.REVIEWING || r.escalated) {
                continue;
            }
            if (r.sinceLastDecisionMs() < escalateAfterMs) {
                continue;
            }
            r.escalated = true;
            if (r.requiredLevels < 3) {
                r.requiredLevels++;
            }
            r.touch();
            checkpoint(r, "escalate");
            audit.record(r.returnNo, "escalate", "系统", "审批超时自动升级",
                    "挂起超过 " + (escalateAfterMs / 1000) + "s，审批级数提升至 " + r.requiredLevels, 0, "ESCALATED");
            escalated.add(r.toView());
        }
        return escalated;
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${app.escalate-scan-ms:15000}")
    public void scheduledEscalate() {
        List<Map<String, Object>> list = escalateStale();
        if (!list.isEmpty()) {
            System.out.println("[超时升级] 升级审批 " + list.size() + " 单");
        }
    }

    // ------------------------------------------------------------ 查询

    public RefundOrder require(String returnNo) {
        RefundOrder r = orders.get(returnNo);
        if (r == null) {
            throw new IllegalArgumentException("退款单不存在: " + returnNo);
        }
        return r;
    }

    public List<RefundOrder> list() {
        return orders.values().stream()
                .sorted((a, b) -> Long.compare(b.createdAtMillis, a.createdAtMillis))
                .toList();
    }

    public List<Map<String, Object>> listViews() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (RefundOrder r : list()) {
            list.add(r.toView());
        }
        return list;
    }

    public List<Map<String, Object>> checkpointsOf(String returnNo) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Checkpoint cp : checkpointStore.loadAll("RUN-" + returnNo)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", cp.seq());
            m.put("step", cp.step());
            m.put("state", cp.state());
            m.put("createdAt", cp.createdAt());
            list.add(m);
        }
        return list;
    }

    public Map<String, Object> detail(String returnNo) {
        RefundOrder r = require(returnNo);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("refund", r.toView());
        m.put("checkpoints", checkpointsOf(returnNo));
        m.put("journal", journal.view(returnNo));
        m.put("audit", audit.view(returnNo));
        m.put("levels", List.of(
                Map.of("level", 1, "role", RefundState.roleOf(1), "range", "< ¥200"),
                Map.of("level", 2, "role", RefundState.roleOf(2), "range", "¥200 ~ ¥2000"),
                Map.of("level", 3, "role", RefundState.roleOf(3), "range", "≥ ¥2000")));
        List<String> keys = new ArrayList<>();
        for (String k : idempotency.snapshot().keySet()) {
            IdempotencyService.Entry e = idempotency.get(k);
            if (e != null && e.businessKey() != null && e.businessKey().startsWith(returnNo + ":")) {
                keys.add(e.businessKey() + " " + e.status());
            }
        }
        m.put("idempotencyKeys", keys);
        m.put("escalateAfterSeconds", escalateAfterMs / 1000);
        return m;
    }

    public Map<String, Object> dashboard() {
        long reviewing = 0, approved = 0, refunded = 0, rejected = 0, escalated = 0;
        long refundedCents = 0;
        for (RefundOrder r : orders.values()) {
            if (r.state() == RefundState.REVIEWING) {
                reviewing++;
            }
            if (r.state() == RefundState.APPROVED) {
                approved++;
            }
            if (r.state() == RefundState.REFUNDED) {
                refunded++;
                refundedCents += r.amountCents;
            }
            if (r.state() == RefundState.REJECTED) {
                rejected++;
            }
            if (r.escalated) {
                escalated++;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", orders.size());
        m.put("reviewing", reviewing);
        m.put("approved", approved);
        m.put("refunded", refunded);
        m.put("rejected", rejected);
        m.put("escalated", escalated);
        m.put("refundedYuan", RefundOrder.yuan(refundedCents));
        m.put("journalDecisions", journal.size());
        m.put("idempotencyEntries", idempotency.size());
        m.put("auditEvents", audit.count());
        m.put("checkpointRuns", checkpointStore.listRuns().size());
        m.put("escalateAfterSeconds", escalateAfterMs / 1000);
        return m;
    }

    // ------------------------------------------------------------ 崩溃 / 恢复

    public synchronized Map<String, Object> simulateCrash(String returnNo) {
        RefundOrder r = require(returnNo);
        int cpCount = checkpointStore.count(r.runId);
        orders.remove(returnNo);
        audit.record(returnNo, "crash", "演练", "模拟强杀进程",
                "内存上下文已丢弃，磁盘检查点保留 " + cpCount + " 条", 0, "CRASH");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("crashed", true);
        m.put("checkpointCount", cpCount);
        m.put("stateBeforeCrash", r.state);
        m.put("approvalCount", r.approvals.size());
        return m;
    }

    public synchronized RefundOrder resume(String returnNo) {
        Optional<Checkpoint> last = checkpointStore.loadLatest("RUN-" + returnNo);
        if (last.isEmpty()) {
            throw new IllegalStateException("没有可恢复的检查点: " + returnNo);
        }
        try {
            RefundOrder r = mapper.readValue(last.get().payload(), RefundOrder.class);
            orders.put(r.returnNo, r);
            audit.record(r.returnNo, "resume", "系统", "从检查点恢复",
                    "恢复到第 " + r.cpSeq + " 帧 / 状态 " + r.state + " / 已批 " + r.approvals.size() + " 级", 0, "OK");
            return r;
        } catch (Exception e) {
            throw new IllegalStateException("检查点反序列化失败: " + returnNo, e);
        }
    }

    // ------------------------------------------------------------ 演示

    /** 造 4 张单：一级待审 / 三级批了一级 / 已退款 / 退款失败待重试 */
    public synchronized Map<String, Object> seedDemo() {
        RefundOrder a = createRefund("SO202612079001", "张伟", "无线蓝牙耳机", 1, 7_900, "七天无理由");
        startReview(a.returnNo);

        RefundOrder b = createRefund("SO202612079002", "李娜", "人体工学椅", 1, 259_900, "质量问题");
        startReview(b.returnNo);
        approve(b.returnNo, "客服主管-周", "外观破损属实，同意");

        RefundOrder c = createRefund("SO202612079003", "王强", "机械键盘", 1, 12_900, "发错货");
        startReview(c.returnNo);
        approve(c.returnNo, "客服主管-周", "确认发错，同意");
        refund(c.returnNo, false);

        RefundOrder d = createRefund("SO202612079004", "赵敏", "显示器支架", 2, 39_900, "七天无理由");
        startReview(d.returnNo);
        approve(d.returnNo, "客服主管-周", "同意");
        approve(d.returnNo, "财务专员-吴", "金额核对无误");
        refund(d.returnNo, true);

        List<Map<String, Object>> created = new ArrayList<>();
        for (RefundOrder r : List.of(a, b, c, d)) {
            created.add(r.toView());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("created", created.size());
        m.put("refunds", created);
        return m;
    }

    public synchronized void resetAll() {
        orders.clear();
        for (String runId : checkpointStore.listRuns()) {
            checkpointStore.clear(runId);
        }
        journal.clear();
        audit.reset();
    }

    // ------------------------------------------------------------ 工具

    private void transition(RefundOrder r, RefundState next, String step) {
        r.state().requireTransitionTo(next);
        r.setState(next);
        checkpoint(r, step);
    }

    private void checkpoint(RefundOrder r, String step) {
        long seq = checkpointStore.count(r.runId) + 1;
        r.cpSeq = (int) seq;
        r.touch();
        checkpointStore.append(r.runId, seq, step, r.state, r);
    }
}
