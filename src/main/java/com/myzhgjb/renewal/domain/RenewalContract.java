package com.myzhgjb.renewal.domain;

import com.myzhgjb.renewal.statemachine.RenewalState;
import com.myzhgjb.renewal.statemachine.RenewalTier;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 待续签合同聚合根。
 *
 * <p>它承载跨月跟踪的全部上下文：到期日、当前预警档位、已进行的跟进轮次、
 * 客户意向、审批引用、续签后新合同号。每一步都落检查点，服务重启后
 * 能接着算"今天该提醒谁"。</p>
 */
public class RenewalContract {

    private final String id;
    private final String contractNo;
    private final String customer;
    private final String owner;
    private final long amountCents;
    private final LocalDate signDate;
    private final LocalDate expiryDate;
    private final Instant createdAt = Instant.now();

    private RenewalState state = RenewalState.TRACKING;
    private String runId;
    private String lastCompletedStep;

    private String tier = RenewalTier.NONE.name();
    private String lastRemindedTier = RenewalTier.NONE.name();
    private int currentRound = 0;
    private final List<FollowUp> followUps = new ArrayList<>();

    private String intent = "UNKNOWN";
    private String pendingApprovalId;

    private String newContractNo;
    private String newContractExpiry;
    private String renewedAt;
    private String terminateReason;

    public RenewalContract(String id, String contractNo, String customer, String owner,
                           long amountCents, LocalDate signDate, LocalDate expiryDate) {
        this.id = id;
        this.contractNo = contractNo;
        this.customer = customer;
        this.owner = owner;
        this.amountCents = amountCents;
        this.signDate = signDate;
        this.expiryDate = expiryDate;
    }

    public String getId() { return id; }
    public String getContractNo() { return contractNo; }
    public String getCustomer() { return customer; }
    public String getOwner() { return owner; }
    public long getAmountCents() { return amountCents; }
    public LocalDate getSignDate() { return signDate; }
    public LocalDate getExpiryDate() { return expiryDate; }
    public Instant getCreatedAt() { return createdAt; }

    public RenewalState getState() { return state; }

    public void moveTo(RenewalState next) {
        this.state = this.state.requireTransitionTo(next);
    }

    public void restoreState(RenewalState restored) {
        this.state = restored;
    }

    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }

    public String getLastCompletedStep() { return lastCompletedStep; }
    public void setLastCompletedStep(String step) { this.lastCompletedStep = step; }

    public String getTier() { return tier; }
    public void setTier(String tier) { this.tier = tier == null ? RenewalTier.NONE.name() : tier; }

    public String getLastRemindedTier() { return lastRemindedTier; }
    public void setLastRemindedTier(String t) {
        this.lastRemindedTier = t == null ? RenewalTier.NONE.name() : t;
    }

    public int getCurrentRound() { return currentRound; }
    public void setCurrentRound(int round) { this.currentRound = round; }

    public List<FollowUp> getFollowUps() { return followUps; }
    public void addFollowUp(FollowUp f) { followUps.add(f); }

    public String getIntent() { return intent; }
    public void setIntent(String intent) { this.intent = intent == null ? "UNKNOWN" : intent; }

    public String getPendingApprovalId() { return pendingApprovalId; }
    public void setPendingApprovalId(String v) { this.pendingApprovalId = v; }

    public String getNewContractNo() { return newContractNo; }
    public void setNewContractNo(String no) { this.newContractNo = no; }

    public String getNewContractExpiry() { return newContractExpiry; }
    public void setNewContractExpiry(String date) { this.newContractExpiry = date; }

    public String getRenewedAt() { return renewedAt; }
    public void setRenewedAt(String at) { this.renewedAt = at; }

    public String getTerminateReason() { return terminateReason; }
    public void setTerminateReason(String reason) { this.terminateReason = reason; }

    public long daysToExpiry(LocalDate today) {
        return ChronoUnit.DAYS.between(today, expiryDate);
    }

    public RenewalTier tierOf(LocalDate today) {
        return RenewalTier.of(expiryDate, today);
    }

    /** 该轮已经有过系统提醒？用于"每轮只提醒一次"的硬校验 */
    public boolean hasSystemReminderInRound(int round) {
        return followUps.stream().anyMatch(f -> f.round() == round && f.isSystemReminder());
    }

    public int roundCount() {
        return (int) followUps.stream().mapToInt(FollowUp::round).distinct().count();
    }

    public Map<String, Object> toView() {
        LocalDate today = LocalDate.now();
        RenewalTier t = tierOf(today);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("contractNo", contractNo);
        m.put("customer", customer);
        m.put("owner", owner);
        m.put("amountCents", amountCents);
        m.put("amountYuan", String.format("%.2f", amountCents / 100.0));
        m.put("signDate", signDate.toString());
        m.put("expiryDate", expiryDate.toString());
        m.put("daysToExpiry", daysToExpiry(today));
        m.put("tier", t.name());
        m.put("tierLabel", t.label());
        m.put("tierColor", t.color());
        m.put("state", state.name());
        m.put("stateLabel", state.label());
        m.put("runId", runId);
        m.put("lastCompletedStep", lastCompletedStep);
        m.put("currentRound", currentRound);
        m.put("roundCount", roundCount());
        m.put("intent", intent);
        m.put("intentLabel", intentLabel(intent));
        m.put("pendingApprovalId", pendingApprovalId);
        m.put("newContractNo", newContractNo);
        m.put("newContractExpiry", newContractExpiry);
        m.put("renewedAt", renewedAt);
        m.put("terminateReason", terminateReason);
        m.put("createdAt", createdAt.toString());
        m.put("lastRemindedTier", lastRemindedTier);
        List<Map<String, Object>> views = new ArrayList<>();
        for (FollowUp f : followUps) {
            views.add(f.toView());
        }
        m.put("followUps", views);
        return m;
    }

    public static String intentLabel(String intent) {
        return switch (intent == null ? "UNKNOWN" : intent) {
            case "POSITIVE" -> "明确续签";
            case "NEGATIVE" -> "不再续签";
            case "UNDECIDED" -> "犹豫中";
            default -> "未表态";
        };
    }
}
