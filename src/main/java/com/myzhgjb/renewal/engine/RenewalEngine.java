package com.myzhgjb.renewal.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.renewal.approval.ApprovalGate;
import com.myzhgjb.renewal.approval.PendingApproval;
import com.myzhgjb.renewal.audit.AuditService;
import com.myzhgjb.renewal.checkpoint.Checkpoint;
import com.myzhgjb.renewal.checkpoint.CheckpointStore;
import com.myzhgjb.renewal.checkpoint.RenewalCodec;
import com.myzhgjb.renewal.domain.FollowUp;
import com.myzhgjb.renewal.domain.RenewalContract;
import com.myzhgjb.renewal.statemachine.RenewalState;
import com.myzhgjb.renewal.statemachine.RenewalTier;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 合同续签跟踪引擎。
 *
 * <p>核心是一条跨月的长任务：跟踪 → 进入预警窗口 → 多轮跟进 → 洽谈 →
 * 提交续签审批 → 生成新合同。定时 sweep 负责"今天该提醒谁"，remind 保证
 * 每轮只提醒一次，approve 保证同一份合同只生成一份新合同。</p>
 */
@Service
public class RenewalEngine {

    private final Map<String, RenewalContract> contracts = new ConcurrentHashMap<>();
    private final Map<String, String> renewedRegistry = new ConcurrentHashMap<>();

    private final CheckpointStore checkpointStore;
    private final com.myzhgjb.renewal.idempotency.IdempotencyService idempotency;
    private final ApprovalGate approvalGate;
    private final AuditService audit;

    private final ObjectMapper mapper = new ObjectMapper();
    private Clock clock = Clock.systemDefaultZone();

    public RenewalEngine(CheckpointStore checkpointStore,
                         com.myzhgjb.renewal.idempotency.IdempotencyService idempotency,
                         ApprovalGate approvalGate,
                         AuditService audit) {
        this.checkpointStore = checkpointStore;
        this.idempotency = idempotency;
        this.approvalGate = approvalGate;
        this.audit = audit;
    }

    /** 测试用：注入固定时钟，避免用例依赖真实日期 */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    private LocalDate today() {
        return LocalDate.now(clock);
    }

    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = mapper.readValue(last.get().payload(), Map.class);
                RenewalContract c = RenewalCodec.decode(payload);
                if (!c.getState().isClosed()) {
                    contracts.putIfAbsent(c.getId(), c);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ 建单

    public RenewalContract createContract(String contractNo, String customer, String owner,
                                          long amountCents, LocalDate signDate, LocalDate expiryDate) {
        String id = "RN-" + System.currentTimeMillis() % 1_000_000
                + "-" + (int) (Math.random() * 900 + 100);
        RenewalContract c = new RenewalContract(id, contractNo, customer, owner,
                amountCents, signDate, expiryDate);
        c.setRunId("RUN-" + id);
        c.setTier(c.tierOf(today()).name());
        contracts.put(id, c);
        checkpoint(c, "create_tracking");
        audit.record(id, "create", "user", "create_tracking",
                "登记待续签合同 " + contractNo + "（" + customer + "），到期 "
                        + expiryDate + "，剩余 " + c.daysToExpiry(today()) + " 天", 0, "ok");
        return c;
    }

    // ------------------------------------------------------------ 定时扫描

    /**
     * 每日扫描：更新预警档位；进入预警窗口的合同自动转入提醒；超期未处理自动置为到期。
     * 同一档位只会触发一次提醒，避免"每天跑一次就骚扰一次"。
     */
    public Map<String, Object> sweep() {
        LocalDate today = today();
        int reminded = 0;
        int expired = 0;
        int escalated = 0;
        List<Map<String, Object>> details = new ArrayList<>();

        for (RenewalContract c : list()) {
            synchronized (c) {
                if (c.getState().isClosed()) {
                    continue;
                }
                RenewalTier tier = c.tierOf(today);
                c.setTier(tier.name());

                if (tier == RenewalTier.OVERDUE) {
                    if (c.getState() != RenewalState.EXPIRED) {
                        c.moveTo(RenewalState.EXPIRED);
                        checkpoint(c, "auto_expired");
                        audit.record(c.getId(), "sweep", "system", "auto_expired",
                                "合同 " + c.getContractNo() + " 已过到期日 " + c.getExpiryDate()
                                        + "，自动置为到期未续", 0, "timeout");
                        expired++;
                        details.add(entry(c, "置为到期未续"));
                    }
                    continue;
                }
                if (!tier.isWarning() || c.getState() == RenewalState.EXPIRED) {
                    continue;
                }

                if (c.getState() == RenewalState.TRACKING) {
                    c.moveTo(RenewalState.REMINDING);
                    checkpoint(c, "enter_reminding");
                    audit.record(c.getId(), "sweep", "system", "enter_reminding",
                            "合同 " + c.getContractNo() + " 进入 " + tier.label() + " 窗口", 0, "ok");
                }

                // 只有档位变紧急（或首轮）才开新一轮
                RenewalTier last = RenewalTier.ofName(c.getLastRemindedTier());
                if (tier.urgentLevel() > last.urgentLevel() && c.getState() == RenewalState.REMINDING) {
                    if (startRound(c, tier, "系统提醒：" + tier.label() + "，剩余 "
                            + c.daysToExpiry(today) + " 天")) {
                        reminded++;
                        if (last != RenewalTier.NONE) {
                            escalated++;
                        }
                        details.add(entry(c, "第 " + c.getCurrentRound() + " 轮提醒"));
                    }
                }
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sweptAt", Instant.now(clock).toString());
        m.put("reminded", reminded);
        m.put("expired", expired);
        m.put("escalated", escalated);
        m.put("details", details);
        return m;
    }

    private Map<String, Object> entry(RenewalContract c, String action) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("contractNo", c.getContractNo());
        m.put("customer", c.getCustomer());
        m.put("action", action);
        m.put("tier", c.getTier());
        return m;
    }

    /**
     * 开新一轮提醒。幂等键 = 合同号 + 轮次 + 档位，重复触发不会多加一轮。
     */
    private boolean startRound(RenewalContract c, RenewalTier tier, String result) {
        int nextRound = c.getCurrentRound() + 1;
        String key = idempotency.key("round:" + c.getContractNo() + ":" + nextRound, tier.name());
        boolean[] created = {false};
        idempotency.execute(key, () -> {
            c.setCurrentRound(nextRound);
            c.setLastRemindedTier(tier.name());
            c.addFollowUp(new FollowUp(nextRound, tier.name(), "系统提醒（邮件+企微）",
                    result, c.getIntent(), "system", Instant.now(clock).toString()));
            checkpoint(c, "round_reminder");
            audit.record(c.getId(), "remind", "system", "round_reminder",
                    "第 " + nextRound + " 轮提醒已发送（" + tier.label() + "）", 0, "ok");
            created[0] = true;
            return String.valueOf(nextRound);
        }, x -> x, x -> x, () -> String.valueOf(c.getCurrentRound()));
        return created[0];
    }

    /**
     * 手动补发当前轮提醒。同一轮已经提醒过就直接返回，不重复发送。
     */
    public Map<String, Object> remind(String id, String operator) {
        RenewalContract c = require(id);
        synchronized (c) {
            if (c.getState() != RenewalState.TRACKING && c.getState() != RenewalState.REMINDING) {
                throw new IllegalStateException("当前状态「" + c.getState().label() + "」不适合再发预警提醒");
            }
            RenewalTier tier = c.tierOf(today());
            if (c.getState() == RenewalState.TRACKING) {
                c.moveTo(RenewalState.REMINDING);
                checkpoint(c, "enter_reminding");
            }
            int round = Math.max(1, c.getCurrentRound());
            String key = idempotency.key("manual-remind:" + c.getContractNo() + ":" + round, "remind");
            boolean[] sent = {false};

            if (c.hasSystemReminderInRound(round)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("contract", c.toView());
                m.put("sent", false);
                m.put("message", "第 " + round + " 轮已经提醒过，本轮不再重复发送");
                audit.record(id, "remind", operator, "duplicate_remind",
                        "第 " + round + " 轮已提醒，跳过", 0, "skipped");
                return m;
            }

            idempotency.execute(key, () -> {
                if (c.getCurrentRound() == 0) {
                    c.setCurrentRound(1);
                }
                c.setLastRemindedTier(tier.name());
                c.addFollowUp(new FollowUp(c.getCurrentRound(), tier.name(), "系统提醒（手动）",
                        "第 " + c.getCurrentRound() + " 轮预警提醒已补发", c.getIntent(),
                        operator == null ? "system" : operator, Instant.now(clock).toString()));
                sent[0] = true;
                return "sent";
            }, x -> x, x -> x, () -> "sent");

            checkpoint(c, "manual_remind");
            audit.record(id, "remind", operator, "manual_remind",
                    "第 " + c.getCurrentRound() + " 轮预警提醒已发送", 0, "ok");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", c.toView());
            m.put("sent", sent[0]);
            m.put("message", sent[0] ? "提醒已发送" : "该轮已提醒过，未重复发送");
            return m;
        }
    }

    // ------------------------------------------------------------ 跟进

    /**
     * 记录一次人工跟进（电话/邮件/上门）。
     *
     * <p>幂等键包含 轮次 + 渠道 + 结果摘要：同一个人连点两次"保存"不会多出一条跟进。</p>
     */
    public Map<String, Object> recordFollowUp(String id, String channel, String result,
                                              String intent, String operator) {
        RenewalContract c = require(id);
        synchronized (c) {
            if (c.getState() != RenewalState.REMINDING && c.getState() != RenewalState.NEGOTIATING) {
                throw new IllegalStateException("当前状态「" + c.getState().label() + "」不接受跟进记录");
            }
            if (channel == null || channel.isBlank()) {
                throw new IllegalArgumentException("跟进渠道不能为空");
            }
            if (result == null || result.isBlank()) {
                throw new IllegalArgumentException("跟进结果不能为空");
            }
            int round = Math.max(1, c.getCurrentRound());
            String key = idempotency.key(
                    "follow:" + c.getContractNo() + ":" + round + ":" + channel,
                    result + "|" + (intent == null ? "UNKNOWN" : intent));
            boolean[] created = {false};

            idempotency.execute(key, () -> {
                if (c.getCurrentRound() == 0) {
                    c.setCurrentRound(1);
                }
                c.addFollowUp(new FollowUp(c.getCurrentRound(), c.tierOf(today()).name(), channel,
                        result, intent == null ? c.getIntent() : intent,
                        operator == null ? "owner" : operator, Instant.now(clock).toString()));
                if (intent != null && !intent.isBlank()) {
                    c.setIntent(intent);
                }
                created[0] = true;
                return "ok";
            }, x -> x, x -> x, () -> "ok");

            checkpoint(c, "record_follow_up");
            audit.record(id, "follow_up", operator, "record_follow_up",
                    "第 " + round + " 轮 " + channel + "：" + result
                            + (intent == null ? "" : "（意向 " + RenewalContract.intentLabel(intent) + "）"),
                    0, created[0] ? "ok" : "skipped");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", c.toView());
            m.put("duplicate", !created[0]);
            return m;
        }
    }

    /** 开启下一轮跟进（要求当前轮至少有一条跟进记录） */
    public Map<String, Object> nextRound(String id, String channel, String result, String operator) {
        RenewalContract c = require(id);
        synchronized (c) {
            if (c.getState() != RenewalState.REMINDING && c.getState() != RenewalState.NEGOTIATING) {
                throw new IllegalStateException("当前状态「" + c.getState().label() + "」不能开启新一轮");
            }
            int current = Math.max(1, c.getCurrentRound());
            boolean hasRecord = c.getFollowUps().stream().anyMatch(f -> f.round() == current);
            if (!hasRecord) {
                throw new IllegalStateException("第 " + current + " 轮还没有任何跟进记录，不能直接开下一轮");
            }
            int next = current + 1;
            String key = idempotency.key("next-round:" + c.getContractNo() + ":" + next, channel);
            idempotency.execute(key, () -> {
                c.setCurrentRound(next);
                c.addFollowUp(new FollowUp(next, c.tierOf(today()).name(), channel,
                        result == null || result.isBlank() ? "开启新一轮跟进" : result,
                        c.getIntent(), operator == null ? "owner" : operator,
                        Instant.now(clock).toString()));
                return String.valueOf(next);
            }, x -> x, x -> x, () -> String.valueOf(c.getCurrentRound()));

            checkpoint(c, "next_round");
            audit.record(id, "next_round", operator, "start_round",
                    "开启第 " + next + " 轮跟进", 0, "ok");
            return c.toView();
        }
    }

    /** 客户意向表达：明确续签则自动进入洽谈 */
    public RenewalContract expressIntent(String id, String intent, String operator) {
        RenewalContract c = require(id);
        synchronized (c) {
            if (c.getState() != RenewalState.REMINDING && c.getState() != RenewalState.EXPIRED) {
                throw new IllegalStateException("当前状态「" + c.getState().label() + "」不能直接登记续签意向");
            }
            if (!"POSITIVE".equals(intent)) {
                c.setIntent(intent);
                checkpoint(c, "express_intent");
                audit.record(id, "intent", operator, "negative_intent",
                        "客户意向：" + RenewalContract.intentLabel(intent), 0, "ok");
                return c;
            }
            c.setIntent("POSITIVE");
            c.moveTo(RenewalState.NEGOTIATING);
            checkpoint(c, "enter_negotiating");
            audit.record(id, "intent", operator, "positive_intent",
                    "客户明确续签，进入洽谈", 0, "ok");
            return c;
        }
    }

    // ------------------------------------------------------------ 审批与续签

    public Map<String, Object> submitRenewal(String id, String terms, String operator) {
        RenewalContract c = require(id);
        synchronized (c) {
            if (c.getState() != RenewalState.NEGOTIATING) {
                throw new IllegalStateException("只有「续签洽谈」状态可以提交审批，当前为 "
                        + c.getState().label());
            }
            if (!"POSITIVE".equals(c.getIntent())) {
                throw new IllegalStateException("客户尚未明确续签意向，不能提交续签审批");
            }
            c.moveTo(RenewalState.PENDING_APPROVAL);
            checkpoint(c, "submit_renewal");
            PendingApproval approval = approvalGate.request(c.getId(), "renew_contract",
                    "合同 " + c.getContractNo() + "（" + c.getCustomer() + "）续签 "
                            + (terms == null || terms.isBlank() ? "按原条款续签一年" : terms)
                            + "，当前到期 " + c.getExpiryDate(),
                    c.getTier(), checkpointStore.count(c.getRunId()));
            c.setPendingApprovalId(approval.getApprovalId());
            checkpoint(c, "approval_pending");
            audit.record(id, "submit", operator, "request_approval",
                    "提交续签审批 " + approval.getApprovalId(), 0, "pending");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", c.toView());
            m.put("approval", approval.toView());
            return m;
        }
    }

    public Map<String, Object> approve(String approvalId, String operator, String comment) {
        PendingApproval approval = approvalGate.get(approvalId);
        if (!approval.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        RenewalContract c = contracts.get(approval.getSubjectId());
        if (c == null) {
            c = loadFromDisk(approval.getSubjectId());
            contracts.put(c.getId(), c);
        }
        RenewalContract target = c;
        synchronized (target) {
            approvalGate.approve(approvalId, operator, comment);

            // 幂等：同一份原合同只会生成一份新合同
            String newNo = idempotency.execute(
                    idempotency.key("renew:" + target.getContractNo(), target.getExpiryDate().toString()),
                    () -> registryPut(target),
                    x -> x, x -> x,
                    () -> renewedRegistry.get(target.getId()));

            target.setNewContractNo(newNo);
            target.setNewContractExpiry(target.getExpiryDate().plusYears(1).toString());
            target.setRenewedAt(Instant.now(clock).toString());
            target.moveTo(RenewalState.RENEWED);
            target.setPendingApprovalId(null);
            checkpoint(target, "renewed");
            audit.record(target.getId(), "approve", operator, "renew",
                    "审批通过，生成新合同 " + newNo + "，新到期日 " + target.getNewContractExpiry(),
                    0, "ok");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", target.toView());
            m.put("approval", approval.toView());
            m.put("newContractNo", newNo);
            m.put("newContractExpiry", target.getNewContractExpiry());
            return m;
        }
    }

    private String registryPut(RenewalContract c) {
        String no = "HT-" + (c.getExpiryDate().getYear() + 1) + "-" + shortHash(c.getContractNo());
        renewedRegistry.put(c.getId(), no);
        return no;
    }

    public Map<String, Object> reject(String approvalId, String operator, String comment) {
        PendingApproval approval = approvalGate.get(approvalId);
        if (!approval.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        RenewalContract c = contracts.get(approval.getSubjectId());
        if (c == null) {
            c = loadFromDisk(approval.getSubjectId());
            contracts.put(c.getId(), c);
        }
        synchronized (c) {
            approvalGate.reject(approvalId, operator, comment);
            c.moveTo(RenewalState.NEGOTIATING);
            c.setPendingApprovalId(null);
            checkpoint(c, "approval_rejected");
            audit.record(c.getId(), "approval", operator, "reject",
                    "续签审批驳回：" + (comment == null ? "条款未达成一致" : comment), 0, "rejected");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("contract", c.toView());
            m.put("approval", approval.toView());
            return m;
        }
    }

    public RenewalContract terminate(String id, String reason, String operator) {
        RenewalContract c = require(id);
        synchronized (c) {
            c.moveTo(RenewalState.TERMINATED);
            c.setTerminateReason(reason == null ? "客户不再续约" : reason);
            checkpoint(c, "terminated");
            audit.record(id, "terminate", operator, "terminate",
                    "合同终止：" + c.getTerminateReason(), 0, "ok");
            return c;
        }
    }

    // ------------------------------------------------------------ 恢复

    public RenewalContract resume(String id) {
        RenewalContract c = contracts.get(id);
        if (c == null) {
            c = loadFromDisk(id);
            contracts.put(id, c);
            audit.record(id, "recover", "system", "load_checkpoint",
                    "内存上下文丢失，已从检查点重建（第 "
                            + checkpointStore.count(c.getRunId()) + " 条）", 0, "ok");
        }
        return c;
    }

    public Map<String, Object> simulateRestart(String id) {
        RenewalContract c = require(id);
        int seq = checkpointStore.count(c.getRunId());
        contracts.remove(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("purged", true);
        m.put("checkpointSeq", seq);
        m.put("state", c.getState().name());
        audit.record(id, "simulate_restart", "system", "purge_memory",
                "模拟进程重启：内存上下文已丢弃，磁盘检查点保留 " + seq + " 条", 0, "ok");
        return m;
    }

    private RenewalContract loadFromDisk(String id) {
        String runId = "RUN-" + id;
        Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
        if (last.isEmpty()) {
            throw new IllegalArgumentException("找不到该合同的检查点: " + id);
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = mapper.readValue(last.get().payload(), Map.class);
            return RenewalCodec.decode(payload);
        } catch (Exception e) {
            throw new IllegalStateException("检查点解析失败: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------ 查询

    public RenewalContract require(String id) {
        RenewalContract c = contracts.get(id);
        if (c == null) {
            throw new IllegalArgumentException("合同不存在: " + id);
        }
        return c;
    }

    public List<RenewalContract> list() {
        return contracts.values().stream()
                .sorted(Comparator.comparing(RenewalContract::getCreatedAt).reversed())
                .toList();
    }

    public List<Map<String, Object>> listViews() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (RenewalContract c : list()) {
            Map<String, Object> v = c.toView();
            list.add(v);
        }
        return list;
    }

    public Map<String, Object> dashboard() {
        LocalDate today = today();
        long due90 = contracts.values().stream()
                .filter(c -> !c.getState().isClosed() && c.getState() != RenewalState.EXPIRED)
                .filter(c -> {
                    long d = c.daysToExpiry(today);
                    return d >= 0 && d <= 90;
                }).count();
        long following = contracts.values().stream()
                .filter(c -> c.getState() == RenewalState.REMINDING
                        || c.getState() == RenewalState.NEGOTIATING).count();
        long pending = contracts.values().stream()
                .filter(c -> c.getState() == RenewalState.PENDING_APPROVAL).count();
        long renewed = contracts.values().stream()
                .filter(c -> c.getState() == RenewalState.RENEWED).count();
        long expired = contracts.values().stream()
                .filter(c -> c.getState() == RenewalState.EXPIRED).count();
        long terminated = contracts.values().stream()
                .filter(c -> c.getState() == RenewalState.TERMINATED).count();
        long closed = renewed + expired + terminated;
        double rate = closed == 0 ? 0 : renewed * 100.0 / closed;

        int totalRounds = contracts.values().stream().mapToInt(RenewalContract::getCurrentRound).sum();
        double avgRounds = contracts.isEmpty() ? 0 : (double) totalRounds / contracts.size();

        Map<String, Long> tiers = new LinkedHashMap<>();
        for (RenewalTier t : RenewalTier.values()) {
            long n = contracts.values().stream().filter(c -> !c.getState().isClosed())
                    .filter(c -> c.tierOf(today) == t).count();
            tiers.put(t.name(), n);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalContracts", contracts.size());
        m.put("dueWithin90", due90);
        m.put("following", following);
        m.put("pendingApproval", pending);
        m.put("renewed", renewed);
        m.put("expired", expired);
        m.put("terminated", terminated);
        m.put("renewRate", String.format("%.1f", rate));
        m.put("avgRounds", String.format("%.1f", avgRounds));
        m.put("totalRounds", totalRounds);
        m.put("tierCounts", tiers);
        m.put("today", today.toString());
        m.put("events", audit.viewEvents(null));
        m.put("checkpointRuns", checkpointStore.listRuns().size());
        return m;
    }

    public List<Map<String, Object>> checkpointsOf(String id) {
        return checkpointStore.loadAll("RUN-" + id).stream()
                .map(cp -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("seq", cp.seq());
                    m.put("step", cp.step());
                    m.put("state", cp.state());
                    m.put("createdAt", cp.createdAt());
                    return m;
                }).toList();
    }

    public void resetAll() {
        for (RenewalContract c : contracts.values()) {
            checkpointStore.clear(c.getRunId());
        }
        contracts.clear();
        renewedRegistry.clear();
        audit.reset();
        approvalGate.clear();
    }

    // ------------------------------------------------------------ 演示数据

    /**
     * 造 6 份处在不同阶段、不同预警档位的合同。
     * 到期日相对"今天"计算，所以任何一天跑演示，画面都合理。
     */
    public Map<String, Object> seedDemo() {
        LocalDate today = today();
        List<String> created = new ArrayList<>();

        // 1) 7 天预警：恒信物业，服务合同 280,000
        RenewalContract c1 = createContract("HT-2024-1006", "恒信物业管理有限公司", "客户经理-李珂",
                cents("280000"), today.minusMonths(11).minusDays(24), today.plusDays(6));
        created.add(c1.getId());

        // 2) 30 天预警且已洽谈、已提交审批：华泰电气
        RenewalContract c2 = createContract("HT-2024-1021", "华泰电气制造有限公司", "客户经理-李珂",
                cents("1,480,000"), today.minusMonths(11), today.plusDays(25));
        created.add(c2.getId());

        // 3) 60 天预警，客户明确不续：金石数据
        RenewalContract c3 = createContract("HT-2024-1035", "金石数据服务有限公司", "客户经理-周航",
                cents("360000"), today.minusMonths(10), today.plusDays(52));
        created.add(c3.getId());

        // 4) 90 天外：云端智造，仍在跟踪
        RenewalContract c4 = createContract("HT-2024-1048", "云端智造科技（上海）有限公司", "客户经理-周航",
                cents("1,280,000"), today.minusMonths(8), today.plusDays(148));
        created.add(c4.getId());

        // 5) 已过期：明泽租赁
        RenewalContract c5 = createContract("HT-2023-0987", "明泽园区管理有限公司", "客户经理-李珂",
                cents("780000"), today.minusYears(1).minusDays(8), today.minusDays(8));
        created.add(c5.getId());

        // 6) 已续签：中电装备（40 天窗口，走完整链路）
        RenewalContract c6 = createContract("HT-2024-1062", "中电装备集团有限公司", "客户经理-周航",
                cents("2,650,000"), today.minusMonths(11).plusDays(20), today.plusDays(40));
        created.add(c6.getId());

        // 每日扫描：把 1/2/3/6 推入提醒，把 5 自动置为到期
        sweep();

        recordFollowUp(c1.getId(), "电话", "联系行政主管，对方表示会内部走流程", "UNDECIDED", "李珂");

        recordFollowUp(c2.getId(), "上门", "采购总监确认续签，价格要求下调 3%", "POSITIVE", "李珂");
        expressIntent(c2.getId(), "POSITIVE", "李珂");
        submitRenewal(c2.getId(), "续签一年，金额下调 3% 至 1,435,600 元", "李珂");

        recordFollowUp(c3.getId(), "电话", "客户已切换到竞品，明确不再续约", "NEGATIVE", "周航");
        terminate(c3.getId(), "客户业务迁移至竞品，不再续约", "周航");

        recordFollowUp(c6.getId(), "邮件", "对方同意原价续签一年", "POSITIVE", "周航");
        expressIntent(c6.getId(), "POSITIVE", "周航");
        Map<String, Object> submitted = submitRenewal(c6.getId(), "原价续签一年", "周航");
        @SuppressWarnings("unchecked")
        Map<String, Object> ap = (Map<String, Object>) submitted.get("approval");
        approve((String) ap.get("approvalId"), "商务总监-王颖", "客户资信良好，同意续签");

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("created", created);
        m.put("message", "已生成 6 份演示合同，并跑完一轮扫描");
        return m;
    }

    private static long cents(String yuan) {
        return Math.round(Double.parseDouble(yuan.replace(",", "")) * 100);
    }

    // ------------------------------------------------------------ 内部

    private void checkpoint(RenewalContract c, String step) {
        c.setLastCompletedStep(step);
        long seq = checkpointStore.count(c.getRunId()) + 1;
        checkpointStore.append(c.getRunId(), seq, step, c);
    }

    private static String shortHash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString().toUpperCase();
        } catch (Exception e) {
            return String.valueOf(Math.abs(input.hashCode()));
        }
    }
}
