package com.traceability.inventory;

import com.traceability.review.OpsSecretGuard;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ONE-OFF (approved 2026-12-10): Soccer Corner's Mystery kit void ({@link MysteryKitVoidRunner}). No JWT:
 * OpsSecretFilter + OpsSecretGuard (X-Ops-Secret). 404 unless {@code traced.ops.mystery-kit-void.enabled}
 * (env TRACED_OPS_MYSTERY_KIT_VOID_ENABLED, default false) — switch it off again after the run.
 *
 *   POST /api/v1/ops/mystery-kit-void {tenantId, step}  — step dry_run (default) | void | push; tenantId must be
 *        Soccer Corner's (else 409 WRONG_TENANT). The step runs in the background (Phase 2 takes ~100 min);
 *        202 {started}. 409 RUN_IN_PROGRESS while a step is running.
 *   GET  /api/v1/ops/mystery-kit-void                   — {running, last: the last step's report}.
 * Every step's report is also logged (prefix MYSTERY_KIT_VOID).
 */
@RestController
@RequestMapping("/api/v1/ops/mystery-kit-void")
public class OpsMysteryKitVoidController {

    static final Set<String> STEPS = Set.of("dry_run", "void", "push");

    private final OpsSecretGuard guard;
    private final MysteryKitVoidRunner runner;

    public OpsMysteryKitVoidController(OpsSecretGuard guard, MysteryKitVoidRunner runner) {
        this.guard = guard;
        this.runner = runner;
    }

    public record Request(UUID tenantId, String step) {}

    @PostMapping
    public ResponseEntity<Map<String, Object>> start(
            @RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret,
            @RequestBody(required = false) Request req) {
        guard.check(secret);
        if (!runner.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (req == null || !MysteryKitVoidRunner.TENANT_ID.equals(req.tenantId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "WRONG_TENANT");
        }
        String step = req.step() == null || req.step().isBlank() ? "dry_run" : req.step();
        if (!STEPS.contains(step)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "step must be dry_run, void or push");
        }
        if (!runner.tryStart()) throw new ResponseStatusException(HttpStatus.CONFLICT, "RUN_IN_PROGRESS");
        Thread t = new Thread(() -> runner.runClaimed(step), "mystery-kit-void-" + step);
        t.setDaemon(true);
        t.start();
        return ResponseEntity.accepted().body(Map.of("started", step));
    }

    @GetMapping
    public Map<String, Object> status(@RequestHeader(value = OpsSecretGuard.HEADER, required = false) String secret) {
        guard.check(secret);
        if (!runner.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return runner.status();
    }
}
