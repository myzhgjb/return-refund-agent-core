package com.myzhgjb.refund.domain;

import com.myzhgjb.refund.statemachine.RefundState;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 退货退款单聚合根。
 *
 * <p>审批链不存"当前到第几级"这一个数字就完事，而是把每一级的决策都留下来：
 * 谁批的、什么时候、意见是什么。金额分级决定需要几级，超时还会自动升级。</p>
 */
public class RefundOrder {

    /** 一级审批记录 */
    public static class ApprovalStep {
        public int level;
        public String role;
        public String operator;
        public String decision;
        public String comment;
        public String at;

        public ApprovalStep() {
        }

        public ApprovalStep(int level, String role, String operator, String decision,
                            String comment, String at) {
            this.level = level;
            this.role = role;
            this.operator = operator;
            this.decision = decision;
            this.comment = comment;
            this.at = at;
        }
    }

    public String returnNo;
    public String orderNo;
    public String customer;
    public String skuName;
    public int qty;
    public long amountCents;
    public String reason;
    public String state = "APPLIED";
    public int requiredLevels = 1;
    public int currentLevel = 1;
    public List<ApprovalStep> approvals = new ArrayList<>();
    public boolean escalated;
    public String refundNo;
    public int refundAttempts;
    public String lastRefundError;
    public String runId;
    public int cpSeq;
    public long createdAtMillis;
    public String createdAt;
    public String updatedAt;
    public long lastDecisionMillis;

    public RefundOrder() {
    }

    public static RefundOrder create(String returnNo, String orderNo, String customer,
                                     String skuName, int qty, long amountCents, String reason) {
        RefundOrder r = new RefundOrder();
        r.returnNo = returnNo;
        r.orderNo = orderNo;
        r.customer = customer;
        r.skuName = skuName;
        r.qty = qty;
        r.amountCents = amountCents;
        r.reason = reason;
        r.runId = "RUN-" + returnNo;
        r.requiredLevels = RefundState.levelsFor(amountCents);
        r.currentLevel = 1;
        r.createdAtMillis = System.currentTimeMillis();
        r.lastDecisionMillis = r.createdAtMillis;
        r.createdAt = Instant.now().toString();
        r.updatedAt = r.createdAt;
        return r;
    }

    public RefundState state() {
        return RefundState.valueOf(state);
    }

    public void setState(RefundState next) {
        this.state = next.name();
        this.updatedAt = Instant.now().toString();
    }

    public void touch() {
        this.updatedAt = Instant.now().toString();
    }

    public long ageMs() {
        return System.currentTimeMillis() - createdAtMillis;
    }

    public long sinceLastDecisionMs() {
        return System.currentTimeMillis() - lastDecisionMillis;
    }

    public static String yuan(long cents) {
        return String.format("%.2f", cents / 100.0);
    }

    public List<Map<String, Object>> approvalViews() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ApprovalStep s : approvals) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("level", s.level);
            m.put("role", s.role);
            m.put("operator", s.operator);
            m.put("decision", s.decision);
            m.put("comment", s.comment);
            m.put("at", s.at);
            list.add(m);
        }
        return list;
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("returnNo", returnNo);
        m.put("orderNo", orderNo);
        m.put("customer", customer);
        m.put("skuName", skuName);
        m.put("qty", qty);
        m.put("amountCents", amountCents);
        m.put("amountYuan", yuan(amountCents));
        m.put("reason", reason);
        m.put("state", state);
        m.put("requiredLevels", requiredLevels);
        m.put("currentLevel", currentLevel);
        m.put("approvalCount", approvals.size());
        m.put("approvals", approvalViews());
        m.put("escalated", escalated);
        m.put("refundNo", refundNo);
        m.put("refundAttempts", refundAttempts);
        m.put("lastRefundError", lastRefundError);
        m.put("cpSeq", cpSeq);
        m.put("ageSeconds", ageMs() / 1000);
        m.put("sinceLastDecisionSeconds", sinceLastDecisionMs() / 1000);
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);
        return m;
    }
}
