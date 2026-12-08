package com.myzhgjb.refund;

import com.myzhgjb.refund.approval.ApprovalJournal;
import com.myzhgjb.refund.audit.AuditService;
import com.myzhgjb.refund.checkpoint.Checkpoint;
import com.myzhgjb.refund.checkpoint.CheckpointStore;
import com.myzhgjb.refund.domain.RefundOrder;
import com.myzhgjb.refund.engine.RefundEngine;
import com.myzhgjb.refund.idempotency.IdempotencyService;
import com.myzhgjb.refund.statemachine.RefundState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 退款审批核心行为测试：金额分级、多级审批门禁、退款幂等、失败重试、超时升级、崩溃恢复。
 */
class RefundFlowTest {

    @TempDir
    Path tmp;

    private CheckpointStore store;
    private IdempotencyService idem;
    private ApprovalJournal journal;
    private RefundEngine engine;

    private RefundEngine newEngine(long escalateAfterMs) {
        store = new CheckpointStore(tmp.toString());
        idem = new IdempotencyService(tmp.toString());
        journal = new ApprovalJournal(tmp.toString());
        engine = new RefundEngine(store, idem, new AuditService(tmp.toString()), journal, escalateAfterMs);
        return engine;
    }

    private RefundOrder applied(long amountCents) {
        newEngine(180_000);
        RefundOrder r = engine.createRefund("SO-1", "张伟", "无线耳机", 1, amountCents, "七天无理由");
        engine.startReview(r.returnNo);
        return r;
    }

    private static long yuan(String v) {
        return new BigDecimal(v).multiply(BigDecimal.valueOf(100)).longValue();
    }

    @Test
    @DisplayName("状态机：APPLIED 不能直接退款或跳过审批")
    void illegalTransitions() {
        RefundState s = RefundState.APPLIED;
        assertThrows(IllegalStateException.class, () -> s.requireTransitionTo(RefundState.REFUNDED));
        assertThrows(IllegalStateException.class, () -> s.requireTransitionTo(RefundState.APPROVED));
        assertEquals(RefundState.REVIEWING, s.requireTransitionTo(RefundState.REVIEWING));
        assertThrows(IllegalStateException.class,
                () -> RefundState.APPROVED.requireTransitionTo(RefundState.REFUNDED));
        assertTrue(RefundState.REFUNDED.isTerminal());
    }

    @Test
    @DisplayName("金额分级：199 元一级、1999 元两级、2600 元三级")
    void levelByAmount() {
        assertEquals(1, RefundState.levelsFor(yuan("199.00")));
        assertEquals(2, RefundState.levelsFor(yuan("200.00")));
        assertEquals(2, RefundState.levelsFor(yuan("1999.00")));
        assertEquals(3, RefundState.levelsFor(yuan("2000.00")));
        assertEquals(3, RefundState.levelsFor(yuan("2600.00")));
        assertEquals("客服主管", RefundState.roleOf(1));
        assertEquals("财务经理", RefundState.roleOf(3));
    }

    @Test
    @DisplayName("一级审批：通过后可直接退款并关单")
    void singleLevelFlow() {
        RefundOrder r = applied(yuan("79.00"));
        assertEquals(1, r.requiredLevels);
        assertEquals(RefundState.REVIEWING, r.state());

        Map<String, Object> res = engine.approve(r.returnNo, "客服主管-周", "同意退款");
        assertEquals(Boolean.TRUE, res.get("approvedAll"));
        assertEquals(RefundState.APPROVED, engine.require(r.returnNo).state());

        Map<String, Object> refund = engine.refund(r.returnNo, false);
        assertEquals(Boolean.FALSE, refund.get("duplicated"));
        RefundOrder after = engine.require(r.returnNo);
        assertEquals(RefundState.REFUNDED, after.state());
        assertNotNull(after.refundNo);

        List<Checkpoint> cps = store.loadAll("RUN-" + r.returnNo);
        assertEquals("refunded", cps.get(cps.size() - 1).step());
        assertEquals(0, store.firstGap("RUN-" + r.returnNo));
    }

    @Test
    @DisplayName("三级审批：必须逐级通过，中途状态停在 REVIEWING")
    void threeLevelFlow() {
        RefundOrder r = applied(yuan("2599.00"));
        assertEquals(3, r.requiredLevels);

        engine.approve(r.returnNo, "客服主管-周", "外观破损属实");
        assertEquals(RefundState.REVIEWING, r.state());
        assertEquals(2, r.currentLevel);

        engine.approve(r.returnNo, "财务专员-吴", "金额与订单一致");
        assertEquals(RefundState.REVIEWING, r.state());
        assertEquals(3, r.currentLevel);

        engine.approve(r.returnNo, "财务经理-郑", "同意大额退款");
        assertEquals(RefundState.APPROVED, r.state());
        assertEquals(3, r.approvals.size());
        assertEquals(3, journal.countOf(r.returnNo, "APPROVED"));
    }

    @Test
    @DisplayName("审批门禁：未进入审批或已通过都不允许再审批")
    void approvalGateRespected() {
        newEngine(180_000);
        RefundOrder r = engine.createRefund("SO-2", "李娜", "键盘", 1, yuan("99.00"), "发错货");
        assertThrows(IllegalStateException.class,
                () -> engine.approve(r.returnNo, "客服主管", "直接批"), "APPLIED 状态不能审批");

        engine.startReview(r.returnNo);
        engine.approve(r.returnNo, "客服主管", "同意");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> engine.approve(r.returnNo, "财务专员", "再批一次"));
        assertTrue(ex.getMessage().contains("已审批通过"));
    }

    @Test
    @DisplayName("驳回后不能退款")
    void rejectBlocksRefund() {
        RefundOrder r = applied(yuan("120.00"));
        engine.reject(r.returnNo, "客服主管-周", "已拆封影响二次销售");
        assertEquals(RefundState.REJECTED, r.state());
        assertThrows(IllegalStateException.class, () -> engine.refund(r.returnNo, false));
        assertEquals(1, journal.countOf(r.returnNo, "REJECTED"));
    }

    @Test
    @DisplayName("退款幂等：重复调用只产生一笔退款")
    void refundIsIdempotent() {
        RefundOrder r = applied(yuan("99.00"));
        engine.approve(r.returnNo, "客服主管", "同意");
        String first = (String) ((Map<?, ?>) engine.refund(r.returnNo, false).get("refund")).get("refundNo");
        Map<String, Object> second = engine.refund(r.returnNo, false);
        String again = (String) ((Map<?, ?>) second.get("refund")).get("refundNo");
        assertEquals(first, again);
        assertEquals(Boolean.TRUE, second.get("duplicated"));
        assertEquals(1, store.loadAll("RUN-" + r.returnNo).stream()
                .filter(c -> c.step().equals("refunded")).count());
        assertEquals(1, idem.snapshot().values().stream()
                .filter(e -> (r.returnNo + ":REFUND").equals(e.businessKey())).count());
    }

    @Test
    @DisplayName("退款失败：状态回到 APPROVED，重试后成功")
    void refundFailureThenRetry() {
        RefundOrder r = applied(yuan("399.00"));
        engine.approve(r.returnNo, "客服主管", "同意");
        engine.approve(r.returnNo, "财务专员", "金额无误");

        Map<String, Object> failed = engine.refund(r.returnNo, true);
        assertEquals(Boolean.TRUE, failed.get("failed"));
        RefundOrder afterFail = engine.require(r.returnNo);
        assertEquals(RefundState.APPROVED, afterFail.state());
        assertEquals(1, afterFail.refundAttempts);
        assertNotNull(afterFail.lastRefundError);

        Map<String, Object> retry = engine.refund(r.returnNo, false);
        assertEquals(Boolean.FALSE, retry.get("duplicated"));
        RefundOrder done = engine.require(r.returnNo);
        assertEquals(RefundState.REFUNDED, done.state());
        assertEquals(2, done.refundAttempts);
        assertNull(done.lastRefundError);
    }

    @Test
    @DisplayName("超时未审批自动升级：级数 +1 但不自动放行")
    void escalationAddsLevel() {
        newEngine(-1);
        RefundOrder r2 = engine.createRefund("SO-3", "王强", "鼠标", 1, yuan("150.00"), "七天无理由");
        engine.startReview(r2.returnNo);
        List<Map<String, Object>> escalated = engine.escalateStale();
        assertEquals(1, escalated.size());
        RefundOrder after = engine.require(r2.returnNo);
        assertTrue(after.escalated);
        assertEquals(2, after.requiredLevels);
        assertEquals(RefundState.REVIEWING, after.state(), "升级不等于放行");

        engine.approve(r2.returnNo, "客服主管", "同意");
        assertEquals(RefundState.REVIEWING, after.state(), "升级后仍需第二级审批");
        engine.approve(r2.returnNo, "财务专员", "同意");
        assertEquals(RefundState.APPROVED, after.state());
    }

    @Test
    @DisplayName("审批决策流水持久化：新实例可读")
    void journalPersists() {
        RefundOrder r = applied(yuan("2599.00"));
        engine.approve(r.returnNo, "客服主管-周", "第一级");
        engine.approve(r.returnNo, "财务专员-吴", "第二级");

        ApprovalJournal reloaded = new ApprovalJournal(tmp.toString());
        List<Map<String, Object>> rows = reloaded.view(r.returnNo);
        assertEquals(2, rows.size());
        assertEquals(1, rows.get(0).get("level"));
        assertEquals("财务专员-吴", rows.get(1).get("operator"));
    }

    @Test
    @DisplayName("崩溃后恢复：审批进度与级数保持一致")
    void crashThenResume() {
        RefundOrder r = applied(yuan("2599.00"));
        engine.approve(r.returnNo, "客服主管-周", "第一级");
        int seqBefore = r.cpSeq;

        Map<String, Object> crash = engine.simulateCrash(r.returnNo);
        assertEquals(Boolean.TRUE, crash.get("crashed"));
        assertThrows(IllegalArgumentException.class, () -> engine.require(r.returnNo));

        RefundOrder resumed = engine.resume(r.returnNo);
        assertEquals(RefundState.REVIEWING, resumed.state());
        assertEquals(2, resumed.currentLevel);
        assertEquals(3, resumed.requiredLevels);
        assertEquals(1, resumed.approvals.size());
        assertEquals(seqBefore, resumed.cpSeq);
    }

    @Test
    @DisplayName("前置校验：未审批通过不允许退款")
    void refundRequiresApproval() {
        RefundOrder r = applied(yuan("2599.00"));
        assertThrows(IllegalStateException.class, () -> engine.refund(r.returnNo, false));
        assertFalse(engine.require(r.returnNo).state() == RefundState.APPROVED);
    }

    @Test
    @DisplayName("仪表盘：待审 / 待退款 / 已退款 / 升级 数量正确")
    void dashboardCounts() {
        newEngine(180_000);
        engine.seedDemo();
        Map<String, Object> d = engine.dashboard();
        assertEquals(4, d.get("total"));
        // 一张一级待审（a）+ 一张三级只批了第一级（b）
        assertEquals(2L, d.get("reviewing"));
        assertEquals(1L, d.get("approved"));
        assertEquals(1L, d.get("refunded"));
        assertEquals("129.00", d.get("refundedYuan"));
        assertEquals(0L, d.get("escalated"));
        assertTrue(Long.parseLong(d.get("journalDecisions").toString()) >= 4);
    }
}
