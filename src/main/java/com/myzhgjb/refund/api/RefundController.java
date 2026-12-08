package com.myzhgjb.refund.api;

import com.myzhgjb.refund.engine.RefundEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 退货退款审批工作台接口。
 */
@RestController
@RequestMapping("/api")
public class RefundController {

    private final RefundEngine engine;

    public RefundController(RefundEngine engine) {
        this.engine = engine;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return engine.dashboard();
    }

    @GetMapping("/refunds")
    public List<Map<String, Object>> refunds() {
        return engine.listViews();
    }

    @GetMapping("/refunds/{returnNo}")
    public Map<String, Object> detail(@PathVariable String returnNo) {
        return engine.detail(returnNo);
    }

    public record CreateRequest(String orderNo, String customer, String skuName,
                                Integer qty, BigDecimal amountYuan, String reason) {
    }

    @PostMapping("/refunds")
    public Map<String, Object> create(@RequestBody(required = false) CreateRequest req) {
        CreateRequest r = req == null ? new CreateRequest(null, null, null, 1, null, null) : req;
        long cents = r.amountYuan() == null ? 9900
                : r.amountYuan().multiply(BigDecimal.valueOf(100)).longValue();
        var refund = engine.createRefund(r.orderNo(), r.customer(), r.skuName(),
                r.qty() == null ? 1 : r.qty(), cents, r.reason());
        return Map.of("refund", refund.toView());
    }

    @PostMapping("/refunds/{returnNo}/review")
    public Map<String, Object> review(@PathVariable String returnNo) {
        return Map.of("refund", engine.startReview(returnNo).toView());
    }

    public record DecisionRequest(String operator, String comment) {
    }

    @PostMapping("/refunds/{returnNo}/approve")
    public Map<String, Object> approve(@PathVariable String returnNo,
                                       @RequestBody(required = false) DecisionRequest req) {
        DecisionRequest r = req == null ? new DecisionRequest(null, null) : req;
        return engine.approve(returnNo, r.operator(), r.comment());
    }

    @PostMapping("/refunds/{returnNo}/reject")
    public Map<String, Object> reject(@PathVariable String returnNo,
                                      @RequestBody(required = false) DecisionRequest req) {
        DecisionRequest r = req == null ? new DecisionRequest(null, null) : req;
        return Map.of("refund", engine.reject(returnNo, r.operator(), r.comment()).toView());
    }

    @PostMapping("/refunds/{returnNo}/refund")
    public Map<String, Object> refund(@PathVariable String returnNo,
                                      @RequestParam(defaultValue = "false") boolean fail) {
        return engine.refund(returnNo, fail);
    }

    @PostMapping("/escalate")
    public Map<String, Object> escalate() {
        List<Map<String, Object>> list = engine.escalateStale();
        return Map.of("escalated", list, "count", list.size());
    }

    @PostMapping("/refunds/{returnNo}/crash")
    public Map<String, Object> crash(@PathVariable String returnNo) {
        return engine.simulateCrash(returnNo);
    }

    @PostMapping("/refunds/{returnNo}/resume")
    public Map<String, Object> resume(@PathVariable String returnNo) {
        return Map.of("refund", engine.resume(returnNo).toView());
    }

    @PostMapping("/seed")
    public Map<String, Object> seed() {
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
