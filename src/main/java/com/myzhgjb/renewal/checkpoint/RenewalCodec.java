package com.myzhgjb.renewal.checkpoint;

import com.myzhgjb.renewal.domain.FollowUp;
import com.myzhgjb.renewal.domain.RenewalContract;
import com.myzhgjb.renewal.statemachine.RenewalState;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 检查点快照 ↔ 聚合根 的编解码。
 *
 * <p>恢复要把跟进轮次、意向、预警档位一起还原，否则续跑时会重复提醒
 * 已经跟进过的轮次，或者把"客户已明确续签"退回未表态。</p>
 */
public final class RenewalCodec {

    private RenewalCodec() {
    }

    @SuppressWarnings("unchecked")
    public static RenewalContract decode(Map<String, Object> v) {
        RenewalContract c = new RenewalContract(
                (String) v.get("id"),
                (String) v.get("contractNo"),
                (String) v.get("customer"),
                (String) v.get("owner"),
                v.get("amountCents") == null ? 0L : ((Number) v.get("amountCents")).longValue(),
                LocalDate.parse(String.valueOf(v.get("signDate"))),
                LocalDate.parse(String.valueOf(v.get("expiryDate"))));

        if (v.get("state") != null) {
            c.restoreState(RenewalState.valueOf(String.valueOf(v.get("state"))));
        }
        c.setRunId((String) v.get("runId"));
        c.setLastCompletedStep((String) v.get("lastCompletedStep"));
        c.setTier((String) v.get("tier"));
        c.setLastRemindedTier((String) v.get("lastRemindedTier"));
        c.setCurrentRound(v.get("currentRound") == null ? 0 : ((Number) v.get("currentRound")).intValue());
        c.setIntent((String) v.get("intent"));
        c.setPendingApprovalId((String) v.get("pendingApprovalId"));
        c.setNewContractNo((String) v.get("newContractNo"));
        c.setNewContractExpiry((String) v.get("newContractExpiry"));
        c.setRenewedAt((String) v.get("renewedAt"));
        c.setTerminateReason((String) v.get("terminateReason"));

        List<Map<String, Object>> followUps = (List<Map<String, Object>>) v.get("followUps");
        if (followUps != null) {
            for (Map<String, Object> fv : followUps) {
                c.addFollowUp(new FollowUp(
                        ((Number) fv.get("round")).intValue(),
                        (String) fv.get("tier"),
                        (String) fv.get("channel"),
                        (String) fv.get("result"),
                        (String) fv.get("intent"),
                        (String) fv.get("operator"),
                        (String) fv.get("at")));
            }
        }
        return c;
    }
}
