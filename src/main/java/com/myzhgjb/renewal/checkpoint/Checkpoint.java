package com.myzhgjb.renewal.checkpoint;

/**
 * 一条检查点。
 *
 * @param runId     运行 ID（RUN-合同号）
 * @param seq       递增序号，用于检测丢帧与乱序
 * @param step      步骤名
 * @param state     该步骤完成后的业务状态
 * @param payload   完整上下文快照（JSON）
 * @param createdAt 落盘时间
 */
public record Checkpoint(String runId, long seq, String step, String state,
                         String payload, String createdAt) {
}
