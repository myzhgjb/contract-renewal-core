package com.myzhgjb.renewal.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 审计与可观测。
 *
 * <p>每步记录：谁、何时、哪一步、耗时、结果。审计日志落盘，重启后重新加载，
 * 否则排查"为什么这份合同的高风险条款被放过了"时只能靠猜。</p>
 */
@Service
public class AuditService {

    public record AuditEvent(String id, String subjectId, String step, String actor,
                             String action, String detail, long durationMs,
                             String result, String at) {
    }

    private final Path auditPath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong counter = new AtomicLong(1);
    private final List<AuditEvent> events = new CopyOnWriteArrayList<>();

    public AuditService(@Value("${agent.data-dir:./data}") String dataDir) {
        this.auditPath = Path.of(dataDir, "audit", "events.jsonl");
        try {
            Files.createDirectories(auditPath.getParent());
            loadHistory();
        } catch (IOException e) {
            throw new IllegalStateException("审计目录创建失败", e);
        }
    }

    @SuppressWarnings("unchecked")
    private void loadHistory() throws IOException {
        if (!Files.exists(auditPath)) {
            return;
        }
        for (String line : Files.readAllLines(auditPath, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            try {
                Map<String, Object> m = mapper.readValue(line, Map.class);
                events.add(new AuditEvent(
                        (String) m.get("id"), (String) m.get("subjectId"),
                        (String) m.get("step"), (String) m.get("actor"),
                        (String) m.get("action"), (String) m.get("detail"),
                        m.get("durationMs") == null ? 0 : ((Number) m.get("durationMs")).longValue(),
                        (String) m.get("result"), (String) m.get("at")));
            } catch (Exception ignore) {
                // 崩溃可能留下半行，跳过
            }
        }
        counter.set(events.size() + 1L);
    }

    public AuditEvent record(String subjectId, String step, String actor,
                             String action, String detail, long durationMs, String result) {
        AuditEvent e = new AuditEvent("EV-" + counter.getAndIncrement(), subjectId, step, actor,
                action, detail, durationMs, result, java.time.Instant.now().toString());
        events.add(e);
        append(e);
        return e;
    }

    private void append(AuditEvent e) {
        try {
            Files.writeString(auditPath, mapper.writeValueAsString(e) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ex) {
            System.err.println("[审计] 落盘失败: " + ex.getMessage());
        }
    }

    public List<Map<String, Object>> viewEvents(String subjectId) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (AuditEvent e : events) {
            if (subjectId == null || subjectId.equals(e.subjectId())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.id());
                m.put("subjectId", e.subjectId());
                m.put("step", e.step());
                m.put("actor", e.actor());
                m.put("action", e.action());
                m.put("detail", e.detail());
                m.put("durationMs", e.durationMs());
                m.put("result", e.result());
                m.put("at", e.at());
                list.add(m);
            }
        }
        return list;
    }

    public int eventCount() {
        return events.size();
    }

    public void reset() {
        events.clear();
    }
}
