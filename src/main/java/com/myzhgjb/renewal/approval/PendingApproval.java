package com.myzhgjb.renewal.approval;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条待审批记录。审批是流程的真实暂停点，不是弹窗提示。
 */
public class PendingApproval {

    public enum Decision { PENDING, APPROVED, REJECTED }

    private final String approvalId;
    private final String subjectId;
    private final String action;
    private final String summary;
    private final String riskLevel;
    private final int checkpointSeq;
    private final Instant createdAt;

    private Decision decision = Decision.PENDING;
    private String operator;
    private String comment;
    private Instant decidedAt;

    public PendingApproval(String approvalId, String subjectId, String action, String summary,
                           String riskLevel, int checkpointSeq) {
        this.approvalId = approvalId;
        this.subjectId = subjectId;
        this.action = action;
        this.summary = summary;
        this.riskLevel = riskLevel;
        this.checkpointSeq = checkpointSeq;
        this.createdAt = Instant.now();
    }

    public String getApprovalId() { return approvalId; }
    public String getSubjectId() { return subjectId; }
    public String getAction() { return action; }
    public String getSummary() { return summary; }
    public String getRiskLevel() { return riskLevel; }
    public int getCheckpointSeq() { return checkpointSeq; }
    public Instant getCreatedAt() { return createdAt; }
    public Decision getDecision() { return decision; }
    public String getOperator() { return operator; }
    public String getComment() { return comment; }
    public Instant getDecidedAt() { return decidedAt; }

    public boolean isPending() {
        return decision == Decision.PENDING;
    }

    public void decide(Decision next, String by, String note) {
        if (decision != Decision.PENDING) {
            throw new IllegalStateException("审批已处理（" + decision + "），不能重复决策");
        }
        this.decision = next;
        this.operator = by;
        this.comment = note;
        this.decidedAt = Instant.now();
    }

    public void restore(Decision restored, String by, String note, Instant at) {
        this.decision = restored;
        this.operator = by;
        this.comment = note;
        this.decidedAt = at;
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approvalId", approvalId);
        m.put("subjectId", subjectId);
        m.put("action", action);
        m.put("summary", summary);
        m.put("riskLevel", riskLevel);
        m.put("checkpointSeq", checkpointSeq);
        m.put("decision", decision.name());
        m.put("operator", operator);
        m.put("comment", comment);
        m.put("createdAt", createdAt.toString());
        m.put("decidedAt", decidedAt == null ? null : decidedAt.toString());
        return m;
    }
}
