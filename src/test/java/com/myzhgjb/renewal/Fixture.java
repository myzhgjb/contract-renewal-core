package com.myzhgjb.renewal;

import com.myzhgjb.renewal.approval.ApprovalGate;
import com.myzhgjb.renewal.audit.AuditService;
import com.myzhgjb.renewal.checkpoint.Checkpoint;
import com.myzhgjb.renewal.checkpoint.CheckpointStore;
import com.myzhgjb.renewal.domain.RenewalContract;
import com.myzhgjb.renewal.engine.RenewalEngine;
import com.myzhgjb.renewal.idempotency.IdempotencyService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * 测试夹具：固定时钟在 2026-12-08，避免用例依赖真实日期。
 */
public class Fixture {

    public static final LocalDate TODAY = LocalDate.of(2026, 12, 8);
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public final String dataDir;
    public final CheckpointStore store;
    public final IdempotencyService idem;
    public final ApprovalGate gate;
    public final AuditService audit;
    public final RenewalEngine engine;

    public Fixture() {
        this.dataDir = "target/test-data/" + UUID.randomUUID();
        this.store = new CheckpointStore(dataDir);
        this.idem = new IdempotencyService(dataDir);
        this.gate = new ApprovalGate(30, dataDir);
        this.audit = new AuditService(dataDir);
        this.engine = new RenewalEngine(store, idem, gate, audit);
        this.engine.setClock(fixed(TODAY));
    }

    public static Clock fixed(LocalDate date) {
        return Clock.fixed(date.atTime(9, 0).atZone(ZONE).toInstant(), ZONE);
    }

    /** 建一份到期日为 today + days 的合同 */
    public RenewalContract newContract(String no, int days, long cents) {
        return engine.createContract(no, "测试客户-" + no, "客户经理-李珂",
                cents, TODAY.minusYears(1), TODAY.plusDays(days));
    }

    public List<Checkpoint> checkpoints(String id) {
        return store.loadAll("RUN-" + id);
    }

    public void cleanup() {
        try {
            Path p = Path.of(dataDir);
            if (Files.exists(p)) {
                try (var walk = Files.walk(p)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(x -> {
                        try {
                            Files.deleteIfExists(x);
                        } catch (Exception ignore) {
                        }
                    });
                }
            }
        } catch (Exception ignore) {
        }
    }
}
