package com.myzhgjb.renewal;

import com.myzhgjb.renewal.domain.FollowUp;
import com.myzhgjb.renewal.domain.RenewalContract;
import com.myzhgjb.renewal.statemachine.RenewalState;
import com.myzhgjb.renewal.statemachine.RenewalTier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 续签跟踪核心行为测试：预警分级、提醒幂等、跟进轮次、审批门禁、续签幂等、检查点恢复。
 */
class RenewalFlowTest {

    private Fixture f;

    @BeforeEach
    void setUp() {
        f = new Fixture();
    }

    @AfterEach
    void tearDown() {
        f.cleanup();
    }

    // ---------------------------------------------------------- 预警算法

    @Test
    @DisplayName("预警分级边界：90/60/30/7 天与过期、无预警")
    void tierBoundaries() {
        assertEquals(RenewalTier.T90, RenewalTier.of(Fixture.TODAY.plusDays(90), Fixture.TODAY));
        assertEquals(RenewalTier.T90, RenewalTier.of(Fixture.TODAY.plusDays(61), Fixture.TODAY));
        assertEquals(RenewalTier.T60, RenewalTier.of(Fixture.TODAY.plusDays(60), Fixture.TODAY));
        assertEquals(RenewalTier.T60, RenewalTier.of(Fixture.TODAY.plusDays(31), Fixture.TODAY));
        assertEquals(RenewalTier.T30, RenewalTier.of(Fixture.TODAY.plusDays(30), Fixture.TODAY));
        assertEquals(RenewalTier.T30, RenewalTier.of(Fixture.TODAY.plusDays(8), Fixture.TODAY));
        assertEquals(RenewalTier.T7, RenewalTier.of(Fixture.TODAY.plusDays(7), Fixture.TODAY));
        assertEquals(RenewalTier.T7, RenewalTier.of(Fixture.TODAY, Fixture.TODAY));
        assertEquals(RenewalTier.OVERDUE, RenewalTier.of(Fixture.TODAY.minusDays(1), Fixture.TODAY));
        assertEquals(RenewalTier.NONE, RenewalTier.of(Fixture.TODAY.plusDays(91), Fixture.TODAY));
    }

    @Test
    @DisplayName("建单：初始跟踪中，剩余天数与预警档位计算正确")
    void createContractComputesDays() {
        RenewalContract c = f.newContract("HT-2026-001", 45, 100_000_00L);
        assertEquals(RenewalState.TRACKING, c.getState());
        assertEquals(45, c.daysToExpiry(Fixture.TODAY));
        assertEquals(RenewalTier.T60, c.tierOf(Fixture.TODAY));
        assertEquals(0, c.getCurrentRound());
        assertFalse(f.checkpoints(c.getId()).isEmpty());
    }

    // ---------------------------------------------------------- 扫描与提醒

    @Test
    @DisplayName("每日扫描：进入预警窗口自动转提醒并发起第 1 轮")
    void sweepStartsFirstRound() {
        RenewalContract c = f.newContract("HT-2026-002", 20, 200_000_00L);
        Map<String, Object> r = f.engine.sweep();

        assertEquals(1, ((Number) r.get("reminded")).intValue());
        RenewalContract after = f.engine.require(c.getId());
        assertEquals(RenewalState.REMINDING, after.getState());
        assertEquals(1, after.getCurrentRound());
        assertEquals(1, after.getFollowUps().size());
        assertTrue(after.getFollowUps().get(0).isSystemReminder());
        assertEquals("T30", after.getFollowUps().get(0).tier());
    }

    @Test
    @DisplayName("同一档位重复扫描不会重复提醒（每天跑一次也只发一次）")
    void repeatedSweepDoesNotDuplicateReminder() {
        RenewalContract c = f.newContract("HT-2026-003", 20, 200_000_00L);
        f.engine.sweep();
        int first = f.engine.require(c.getId()).getFollowUps().size();
        assertEquals(1, first);

        Map<String, Object> second = f.engine.sweep();
        assertEquals(0, ((Number) second.get("reminded")).intValue());
        assertEquals(first, f.engine.require(c.getId()).getFollowUps().size());
        assertEquals(1, f.engine.require(c.getId()).getCurrentRound());
    }

    @Test
    @DisplayName("档位升级（T90 → T30）自动开新一轮，轮次递增")
    void tierEscalationStartsNewRound() {
        RenewalContract c = f.newContract("HT-2026-004", 80, 300_000_00L);
        f.engine.sweep();
        assertEquals(1, f.engine.require(c.getId()).getCurrentRound());

        // 时间推进 50 天：剩余 30 天，档位从 T90 升到 T30
        f.engine.setClock(Fixture.fixed(Fixture.TODAY.plusDays(50)));
        Map<String, Object> second = f.engine.sweep();

        assertEquals(1, ((Number) second.get("reminded")).intValue());
        assertEquals(1, ((Number) second.get("escalated")).intValue());
        RenewalContract after = f.engine.require(c.getId());
        assertEquals(2, after.getCurrentRound());
        assertEquals("T30", after.getTier());
    }

    @Test
    @DisplayName("每轮只提醒一次：手动补发同一轮被识别为重复")
    void remindOnlyOncePerRound() {
        RenewalContract c = f.newContract("HT-2026-005", 18, 150_000_00L);
        f.engine.sweep();

        Map<String, Object> r = f.engine.remind(c.getId(), "李珂");
        assertEquals(Boolean.FALSE, r.get("sent"));
        assertEquals(1, f.engine.require(c.getId()).getFollowUps().size());

        long skipped = f.audit.viewEvents(c.getId()).stream()
                .filter(e -> "duplicate_remind".equals(e.get("action"))).count();
        assertEquals(1L, skipped);
    }

    // ---------------------------------------------------------- 跟进轮次

    @Test
    @DisplayName("跟进记录：渠道/结果/意向入库，重复提交同一条不新增")
    void followUpIsIdempotent() {
        RenewalContract c = f.newContract("HT-2026-006", 20, 100_000_00L);
        f.engine.sweep();

        Map<String, Object> first = f.engine.recordFollowUp(c.getId(), "电话",
                "行政确认在走内部流程", "UNDECIDED", "李珂");
        assertEquals(Boolean.FALSE, first.get("duplicate"));
        int count = f.engine.require(c.getId()).getFollowUps().size();

        Map<String, Object> second = f.engine.recordFollowUp(c.getId(), "电话",
                "行政确认在走内部流程", "UNDECIDED", "李珂");
        assertEquals(Boolean.TRUE, second.get("duplicate"));
        assertEquals(count, f.engine.require(c.getId()).getFollowUps().size());

        RenewalContract after = f.engine.require(c.getId());
        FollowUp last = after.getFollowUps().get(after.getFollowUps().size() - 1);
        assertEquals("电话", last.channel());
        assertEquals("UNDECIDED", after.getIntent());
    }

    @Test
    @DisplayName("下一轮：本轮没有记录时拒绝，有记录后轮次 +1")
    void nextRoundRequiresPreviousRecord() {
        RenewalContract c = f.newContract("HT-2026-007", 20, 100_000_00L);
        f.engine.sweep();

        // 第 1 轮只有系统提醒，没有人工记录也能开下一轮（系统提醒算记录），
        // 这里先清空场景：新建一份未提醒的合同验证拒绝逻辑
        RenewalContract empty = f.newContract("HT-2026-008", 200, 100_000_00L);
        assertThrows(IllegalStateException.class,
                () -> f.engine.nextRound(empty.getId(), "电话", "", "李珂"));

        f.engine.nextRound(c.getId(), "邮件", "发送续签函", "李珂");
        assertEquals(2, f.engine.require(c.getId()).getCurrentRound());
    }

    // ---------------------------------------------------------- 意向与审批

    @Test
    @DisplayName("意向登记：明确续签进入洽谈，未表态不能提交审批")
    void intentDrivesNegotiation() {
        RenewalContract c = f.newContract("HT-2026-009", 20, 100_000_00L);
        f.engine.sweep();

        RenewalContract negotiating = f.engine.expressIntent(c.getId(), "POSITIVE", "李珂");
        assertEquals(RenewalState.NEGOTIATING, negotiating.getState());
        assertEquals("POSITIVE", negotiating.getIntent());

        // 另一份未表态的合同不能提交审批
        RenewalContract other = f.newContract("HT-2026-010", 20, 100_000_00L);
        f.engine.sweep();
        assertThrows(IllegalStateException.class,
                () -> f.engine.submitRenewal(other.getId(), "原价续签", "李珂"));
    }

    @Test
    @DisplayName("非法状态跳步：跟踪中不能直接续签")
    void illegalTransitionRejected() {
        RenewalContract c = f.newContract("HT-2026-011", 20, 100_000_00L);
        assertThrows(IllegalStateException.class, () -> c.moveTo(RenewalState.RENEWED));
        assertEquals(RenewalState.TRACKING, c.getState());
    }

    @Test
    @DisplayName("续签审批：提交挂起审批，通过后生成且只生成一份新合同")
    void approveCreatesOneRenewal() {
        RenewalContract c = f.newContract("HT-2026-012", 20, 500_000_00L);
        f.engine.sweep();
        f.engine.recordFollowUp(c.getId(), "上门", "客户同意续签", "POSITIVE", "李珂");
        f.engine.expressIntent(c.getId(), "POSITIVE", "李珂");

        Map<String, Object> submitted = f.engine.submitRenewal(c.getId(), "原价续签一年", "李珂");
        assertEquals(RenewalState.PENDING_APPROVAL, f.engine.require(c.getId()).getState());
        String approvalId = (String) ((Map<?, ?>) submitted.get("approval")).get("approvalId");
        assertEquals(1, f.gate.listPending().size());

        Map<String, Object> result = f.engine.approve(approvalId, "商务总监", "同意");
        RenewalContract after = f.engine.require(c.getId());
        assertEquals(RenewalState.RENEWED, after.getState());
        assertNotNull(after.getNewContractNo());
        assertEquals(Fixture.TODAY.plusDays(20).plusYears(1).toString(), after.getNewContractExpiry());
        assertEquals(after.getNewContractNo(), result.get("newContractNo"));

        // 重复审批被拒，不会生成第二份新合同
        assertThrows(IllegalStateException.class,
                () -> f.engine.approve(approvalId, "商务总监", "再点一次"));
        assertEquals(1L, ((Number) f.engine.dashboard().get("renewed")).longValue());
    }

    @Test
    @DisplayName("审批驳回回到洽谈，可以重新提交")
    void rejectReturnsToNegotiation() {
        RenewalContract c = f.newContract("HT-2026-013", 20, 500_000_00L);
        f.engine.sweep();
        f.engine.expressIntent(c.getId(), "POSITIVE", "李珂");
        Map<String, Object> submitted = f.engine.submitRenewal(c.getId(), "原价续签", "李珂");
        String approvalId = (String) ((Map<?, ?>) submitted.get("approval")).get("approvalId");

        f.engine.reject(approvalId, "商务总监", "折扣过低");
        RenewalContract after = f.engine.require(c.getId());
        assertEquals(RenewalState.NEGOTIATING, after.getState());
        assertNull(after.getPendingApprovalId());
    }

    // ---------------------------------------------------------- 到期与恢复

    @Test
    @DisplayName("超期未处理：扫描自动置为到期未续")
    void overdueAutoExpires() {
        RenewalContract c = f.newContract("HT-2026-014", -3, 100_000_00L);
        Map<String, Object> r = f.engine.sweep();
        assertEquals(1, ((Number) r.get("expired")).intValue());
        assertEquals(RenewalState.EXPIRED, f.engine.require(c.getId()).getState());
    }

    @Test
    @DisplayName("检查点半行损坏被跳过，序号连续性可检测")
    void corruptedCheckpointLineSkipped() throws Exception {
        RenewalContract c = f.newContract("HT-2026-015", 20, 100_000_00L);
        f.engine.sweep();
        int before = f.checkpoints(c.getId()).size();

        Path file = f.store.getBaseDir().resolve("RUN-" + c.getId() + ".jsonl");
        Files.writeString(file, "{\"runId\":\"RUN-" + c.getId() + "\",\"seq\":99",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        assertEquals(before, f.checkpoints(c.getId()).size());
        assertEquals(0, f.store.firstGap("RUN-" + c.getId()));
        assertTrue(f.store.loadLatest("RUN-" + c.getId()).isPresent());
    }

    @Test
    @DisplayName("进程重启后从检查点重建：轮次与客户意向不丢")
    void resumeKeepsRoundsAndIntent() {
        RenewalContract c = f.newContract("HT-2026-016", 20, 100_000_00L);
        f.engine.sweep();
        f.engine.recordFollowUp(c.getId(), "电话", "客户在评估", "UNDECIDED", "李珂");
        int rounds = f.engine.require(c.getId()).getCurrentRound();

        f.engine.simulateRestart(c.getId());
        assertThrows(IllegalArgumentException.class, () -> f.engine.require(c.getId()));

        RenewalContract resumed = f.engine.resume(c.getId());
        assertEquals(RenewalState.REMINDING, resumed.getState());
        assertEquals(rounds, resumed.getCurrentRound());
        assertEquals("UNDECIDED", resumed.getIntent());
        assertEquals(2, resumed.getFollowUps().size());
    }

    @Test
    @DisplayName("看板：90 天内到期、跟进中、续签率统计正确")
    void dashboardStats() {
        f.newContract("HT-A", 20, 100_000_00L);          // 提醒中
        f.newContract("HT-B", 88, 100_000_00L);          // 提醒中
        f.newContract("HT-C", 180, 100_000_00L);         // 跟踪中，不计入 90 天
        RenewalContract d = f.newContract("HT-D", -2, 100_000_00L); // 到期
        RenewalContract e = f.newContract("HT-E", 40, 100_000_00L); // 续签成功

        f.engine.sweep();
        f.engine.expressIntent(e.getId(), "POSITIVE", "李珂");
        Map<String, Object> sub = f.engine.submitRenewal(e.getId(), "原价续签", "李珂");
        String ap = (String) ((Map<?, ?>) sub.get("approval")).get("approvalId");
        f.engine.approve(ap, "总监", "同意");

        Map<String, Object> dsh = f.engine.dashboard();
        assertEquals(5L, ((Number) dsh.get("totalContracts")).longValue());
        assertEquals(2L, ((Number) dsh.get("dueWithin90")).longValue(), "A/B 在 90 天内");
        assertEquals(2L, ((Number) dsh.get("following")).longValue(), "A/B 处于提醒中");
        assertEquals(1L, ((Number) dsh.get("renewed")).longValue());
        assertEquals(1L, ((Number) dsh.get("expired")).longValue());
        assertEquals("50.0", dsh.get("renewRate"));
        assertNotNull(dsh.get("tierCounts"));
        assertNotNull(dsh.get("events"));
    }

    @Test
    @DisplayName("提醒幂等键稳定：同一合同同一轮生成同一个键")
    void idempotencyKeyIsStable() {
        String k1 = f.idem.key("round:HT-2026-100:1", "T30");
        String k2 = f.idem.key("round:HT-2026-100:1", "T30");
        String k3 = f.idem.key("round:HT-2026-100:2", "T30");
        assertEquals(k1, k2);
        assertNotEquals(k1, k3);
    }

    @Test
    @DisplayName("跟进时间线按轮次聚合，渠道可回看")
    void followUpTimelineGrouping() {
        RenewalContract c = f.newContract("HT-2026-017", 20, 100_000_00L);
        f.engine.sweep();
        f.engine.recordFollowUp(c.getId(), "电话", "第一次沟通", "UNDECIDED", "李珂");
        f.engine.nextRound(c.getId(), "邮件", "发送续签函", "李珂");
        f.engine.recordFollowUp(c.getId(), "邮件", "客户回复愿意谈", "POSITIVE", "李珂");

        RenewalContract after = f.engine.require(c.getId());
        List<FollowUp> list = after.getFollowUps();
        assertEquals(4, list.size(), "1 条系统提醒 + 2 条人工跟进 + 1 条新一轮开场");
        assertEquals(2, after.getCurrentRound());
        assertEquals(2, after.roundCount());
        assertTrue(list.stream().anyMatch(x -> "邮件".equals(x.channel())));
    }
}
