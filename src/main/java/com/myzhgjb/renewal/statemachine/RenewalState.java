package com.myzhgjb.renewal.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 合同续签跟踪状态机。
 *
 * <p>续签是典型的"跨月长任务"：合同到期前 90 天开始跟踪，期间多轮跟进，
 * 客户表态后进入洽淡，再走审批，最后生成新合同。任何跳步（比如刚进入跟踪
 * 就直接续签）都必须被拒绝，否则等于凭空造了一份合同。</p>
 */
public enum RenewalState {

    /** 跟踪中（尚未进入预警窗口） */
    TRACKING,
    /** 预警提醒中（已进入 90/60/30/7 天窗口） */
    REMINDING,
    /** 续签洽谈中（客户已表达续签意向） */
    NEGOTIATING,
    /** 续签条款待审批 */
    PENDING_APPROVAL,
    /** 已续签 */
    RENEWED,
    /** 已到期未续 */
    EXPIRED,
    /** 已终止（客户不再续约） */
    TERMINATED;

    private static final Map<RenewalState, Set<RenewalState>> ALLOWED =
            new EnumMap<>(RenewalState.class);

    static {
        ALLOWED.put(TRACKING, EnumSet.of(REMINDING, NEGOTIATING, TERMINATED, EXPIRED));
        ALLOWED.put(REMINDING, EnumSet.of(NEGOTIATING, TERMINATED, EXPIRED));
        ALLOWED.put(NEGOTIATING, EnumSet.of(PENDING_APPROVAL, TERMINATED, EXPIRED));
        ALLOWED.put(PENDING_APPROVAL, EnumSet.of(RENEWED, NEGOTIATING, TERMINATED));
        ALLOWED.put(RENEWED, EnumSet.noneOf(RenewalState.class));
        // 到期后仍允许人工拉回洽谈（客户回心转意），但不会自动推进
        ALLOWED.put(EXPIRED, EnumSet.of(NEGOTIATING, TERMINATED));
        ALLOWED.put(TERMINATED, EnumSet.noneOf(RenewalState.class));
    }

    public boolean canTransitionTo(RenewalState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<RenewalState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    /** 已关闭：不再自动提醒、不再自动推进 */
    public boolean isClosed() {
        return this == RENEWED || this == TERMINATED;
    }

    public RenewalState requireTransitionTo(RenewalState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }

    public String label() {
        return switch (this) {
            case TRACKING -> "跟踪中";
            case REMINDING -> "预警提醒";
            case NEGOTIATING -> "续签洽谈";
            case PENDING_APPROVAL -> "续签待审批";
            case RENEWED -> "已续签";
            case EXPIRED -> "已到期未续";
            case TERMINATED -> "已终止";
        };
    }
}
