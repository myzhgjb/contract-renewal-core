package com.myzhgjb.renewal.api;

import com.myzhgjb.renewal.approval.ApprovalGate;
import com.myzhgjb.renewal.engine.RenewalEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 合同续签跟踪工作台接口。
 */
@RestController
@RequestMapping("/api")
public class RenewalController {

    private final RenewalEngine engine;
    private final ApprovalGate approvalGate;

    public RenewalController(RenewalEngine engine, ApprovalGate approvalGate) {
        this.engine = engine;
        this.approvalGate = approvalGate;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return engine.dashboard();
    }

    @GetMapping("/contracts")
    public List<Map<String, Object>> contracts() {
        return engine.listViews();
    }

    @GetMapping("/contracts/{id}")
    public Map<String, Object> contract(@PathVariable String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("contract", engine.require(id).toView());
        m.put("checkpoints", engine.checkpointsOf(id));
        return m;
    }

    public record CreateRequest(String contractNo, String customer, String owner,
                                String amountYuan, String signDate, String expiryDate) {
    }

    @PostMapping("/contracts")
    public Map<String, Object> create(@RequestBody CreateRequest req) {
        long amount = 0;
        try {
            amount = Math.round(Double.parseDouble(
                    (req.amountYuan() == null ? "0" : req.amountYuan()).replace(",", "")) * 100);
        } catch (NumberFormatException ignore) {
            amount = 0;
        }
        LocalDate sign = req.signDate() == null || req.signDate().isBlank()
                ? LocalDate.now() : LocalDate.parse(req.signDate());
        LocalDate expiry = req.expiryDate() == null || req.expiryDate().isBlank()
                ? LocalDate.now().plusDays(90) : LocalDate.parse(req.expiryDate());
        String no = req.contractNo() == null || req.contractNo().isBlank()
                ? "HT-" + LocalDate.now().getYear() + "-" + (int) (Math.random() * 9000 + 1000)
                : req.contractNo();
        return Map.of("contract", engine.createContract(no,
                req.customer() == null ? "未填写客户" : req.customer(),
                req.owner() == null ? "客户经理-李珂" : req.owner(),
                amount, sign, expiry).toView());
    }

    /** 每日扫描：刷新预警档位、自动提醒、超期置为到期 */
    @PostMapping("/sweep")
    public Map<String, Object> sweep() {
        return engine.sweep();
    }

    @PostMapping("/contracts/{id}/remind")
    public Map<String, Object> remind(@PathVariable String id,
                                      @RequestParam(defaultValue = "客户经理-李珂") String operator) {
        return engine.remind(id, operator);
    }

    public record FollowUpRequest(String channel, String result, String intent, String operator) {
    }

    @PostMapping("/contracts/{id}/follow-up")
    public Map<String, Object> followUp(@PathVariable String id,
                                        @RequestBody FollowUpRequest req) {
        return engine.recordFollowUp(id, req.channel(), req.result(), req.intent(),
                req.operator() == null ? "客户经理-李珂" : req.operator());
    }

    @PostMapping("/contracts/{id}/next-round")
    public Map<String, Object> nextRound(@PathVariable String id,
                                         @RequestParam(defaultValue = "电话") String channel,
                                         @RequestParam(defaultValue = "") String result) {
        return engine.nextRound(id, channel, result, "客户经理-李珂");
    }

    public record IntentRequest(String intent, String operator) {
    }

    @PostMapping("/contracts/{id}/intent")
    public Map<String, Object> intent(@PathVariable String id, @RequestBody IntentRequest req) {
        return Map.of("contract", engine.expressIntent(id, req.intent(),
                req.operator() == null ? "客户经理-李珂" : req.operator()).toView());
    }

    public record SubmitRequest(String terms, String operator) {
    }

    @PostMapping("/contracts/{id}/submit")
    public Map<String, Object> submit(@PathVariable String id,
                                      @RequestBody(required = false) SubmitRequest req) {
        return engine.submitRenewal(id, req == null ? null : req.terms(),
                req == null || req.operator() == null ? "客户经理-李珂" : req.operator());
    }

    public record TerminateRequest(String reason, String operator) {
    }

    @PostMapping("/contracts/{id}/terminate")
    public Map<String, Object> terminate(@PathVariable String id,
                                         @RequestBody(required = false) TerminateRequest req) {
        return Map.of("contract", engine.terminate(id,
                req == null ? null : req.reason(),
                req == null || req.operator() == null ? "客户经理-李珂" : req.operator()).toView());
    }

    @PostMapping("/contracts/{id}/restart")
    public Map<String, Object> restart(@PathVariable String id) {
        return engine.simulateRestart(id);
    }

    @PostMapping("/contracts/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("contract", engine.resume(id).toView());
        m.put("checkpoints", engine.checkpointsOf(id));
        return m;
    }

    @GetMapping("/approvals")
    public List<Map<String, Object>> approvals() {
        return approvalGate.viewPending();
    }

    public record DecisionRequest(String operator, String comment) {
    }

    @PostMapping("/approvals/{id}/approve")
    public Map<String, Object> approve(@PathVariable String id,
                                       @RequestBody(required = false) DecisionRequest req) {
        return engine.approve(id, req == null || req.operator() == null ? "商务总监" : req.operator(),
                req == null ? null : req.comment());
    }

    @PostMapping("/approvals/{id}/reject")
    public Map<String, Object> reject(@PathVariable String id,
                                      @RequestBody(required = false) DecisionRequest req) {
        return engine.reject(id, req == null || req.operator() == null ? "商务总监" : req.operator(),
                req == null || req.comment() == null ? "续签条款需重新谈" : req.comment());
    }

    @PostMapping("/demo")
    public Map<String, Object> demo() {
        return engine.seedDemo();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        engine.resetAll();
        return Map.of("ok", true, "message", "演示数据已重置");
    }

    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }
}
