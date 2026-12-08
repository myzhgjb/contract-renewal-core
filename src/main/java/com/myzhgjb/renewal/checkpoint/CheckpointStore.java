package com.myzhgjb.renewal.checkpoint;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.renewal.domain.RenewalContract;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 检查点存储：append-only JSONL。
 *
 * <p>三个关键语义：同步持久化（append 返回即落盘）、可恢复（loadLatest 直接续跑）、
 * 抗损坏（逐行解析，崩溃留下的半行 JSON 直接跳过，不让一行坏数据拖垮整个 run）。</p>
 */
@Component
public class CheckpointStore {

    private final Path baseDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Object writeLock = new Object();

    public CheckpointStore(@Value("${agent.data-dir:./data}") String dataDir) {
        this.baseDir = Path.of(dataDir, "checkpoints");
        try {
            Files.createDirectories(baseDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建检查点目录: " + baseDir.toAbsolutePath(), e);
        }
    }

    private Path fileOf(String runId) {
        return baseDir.resolve(runId + ".jsonl");
    }

    public Checkpoint append(String runId, long seq, String step, RenewalContract contract) {
        try {
            String payload = mapper.writeValueAsString(contract.toView());
            Checkpoint cp = new Checkpoint(runId, seq, step, contract.getState().name(),
                    payload, java.time.Instant.now().toString());
            String line = mapper.writeValueAsString(cp) + System.lineSeparator();
            synchronized (writeLock) {
                Files.writeString(fileOf(runId), line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            return cp;
        } catch (IOException e) {
            throw new IllegalStateException("检查点写入失败，已中止流程: " + e.getMessage(), e);
        }
    }

    public List<Checkpoint> loadAll(String runId) {
        Path file = fileOf(runId);
        List<Checkpoint> result = new ArrayList<>();
        if (!Files.exists(file)) {
            return result;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    result.add(mapper.readValue(line, Checkpoint.class));
                } catch (Exception ignore) {
                    // 崩溃时可能写出半行，跳过这一行继续
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("检查点读取失败: " + file, e);
        }
        result.sort(java.util.Comparator.comparingLong(Checkpoint::seq));
        return result;
    }

    public Optional<Checkpoint> loadLatest(String runId) {
        List<Checkpoint> all = loadAll(runId);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(all.size() - 1));
    }

    public List<String> listRuns() {
        List<String> runs = new ArrayList<>();
        if (!Files.exists(baseDir)) {
            return runs;
        }
        try (Stream<Path> stream = Files.list(baseDir)) {
            stream.filter(p -> p.toString().endsWith(".jsonl"))
                    .forEach(p -> runs.add(p.getFileName().toString().replace(".jsonl", "")));
        } catch (IOException e) {
            throw new IllegalStateException("扫描检查点目录失败", e);
        }
        return runs;
    }

    /** 返回第一个缺失的序号，0 表示连续无缺口。 */
    public long firstGap(String runId) {
        long expect = 1;
        for (Checkpoint cp : loadAll(runId)) {
            if (cp.seq() != expect) {
                return expect;
            }
            expect++;
        }
        return 0;
    }

    public int count(String runId) {
        return loadAll(runId).size();
    }

    public void clear(String runId) {
        try {
            Files.deleteIfExists(fileOf(runId));
        } catch (IOException e) {
            throw new IllegalStateException("清理检查点失败", e);
        }
    }

    public Path getBaseDir() {
        return baseDir;
    }
}
