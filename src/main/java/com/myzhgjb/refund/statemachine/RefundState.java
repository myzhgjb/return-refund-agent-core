package com.myzhgjb.refund.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 退款单状态机。
 *
 * <p>退款是"钱已经进来又得退出去"的动作，比发货更容易出事故：
 * 审批没走完就退款、退款网关超时后又重复退一次。所以这里把
 * 「申请 → 多级审批 → 可退款 → 退款中 → 已退款」写成硬约束。</p>
 */
public enum RefundState {

    /** 买家已提交退货退款申请 */
    APPLIED,
    /** 审批中（可能 1~3 级） */
    REVIEWING,
    /** 审批全部通过，允许退款 */
    APPROVED,
    /** 正在调用退款通道 */
    REFUNDING,
    /** 退款成功 */
    REFUNDED,
    /** 驳回 */
    REJECTED;

    private static final Map<RefundState, Set<RefundState>> ALLOWED = new EnumMap<>(RefundState.class);

    static {
        ALLOWED.put(APPLIED, EnumSet.of(REVIEWING, REJECTED));
        ALLOWED.put(REVIEWING, EnumSet.of(APPROVED, REJECTED));
        ALLOWED.put(APPROVED, EnumSet.of(REFUNDING, REJECTED));
        ALLOWED.put(REFUNDING, EnumSet.of(REFUNDED, APPROVED));
        ALLOWED.put(REFUNDED, EnumSet.noneOf(RefundState.class));
        ALLOWED.put(REJECTED, EnumSet.noneOf(RefundState.class));
    }

    public boolean canTransitionTo(RefundState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<RefundState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    public boolean isTerminal() {
        return this == REFUNDED || this == REJECTED;
    }

    public RefundState requireTransitionTo(RefundState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }

    /** 金额分级：<200 一级，<2000 两级，≥2000 三级 */
    public static int levelsFor(long amountCents) {
        if (amountCents < 20_000L) {
            return 1;
        }
        return amountCents < 200_000L ? 2 : 3;
    }

    public static String roleOf(int level) {
        return switch (level) {
            case 1 -> "客服主管";
            case 2 -> "财务专员";
            default -> "财务经理";
        };
    }
}
