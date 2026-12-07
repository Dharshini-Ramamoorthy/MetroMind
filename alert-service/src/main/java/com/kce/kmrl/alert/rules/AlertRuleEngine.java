package com.kce.kmrl.alert.rules;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import com.kce.kmrl.alert.rules.lock.RuleEngineLeaseService;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;

@Component
public class AlertRuleEngine {

    private static final Logger log = LoggerFactory.getLogger(AlertRuleEngine.class);

    private final FleetRuleEvaluator fleetRuleEvaluator;
    private final ScheduleRuleEvaluator scheduleRuleEvaluator;
    private final MaintenanceRuleEvaluator maintenanceRuleEvaluator;
    private final ApproverRuleEvaluator approverRuleEvaluator;
    private final RuleEngineLeaseService leaseService;

    public AlertRuleEngine(FleetRuleEvaluator fleetRuleEvaluator,
                            ScheduleRuleEvaluator scheduleRuleEvaluator,
                            MaintenanceRuleEvaluator maintenanceRuleEvaluator,
                            ApproverRuleEvaluator approverRuleEvaluator,
                            RuleEngineLeaseService leaseService) {
        this.fleetRuleEvaluator = fleetRuleEvaluator;
        this.scheduleRuleEvaluator = scheduleRuleEvaluator;
        this.maintenanceRuleEvaluator = maintenanceRuleEvaluator;
        this.approverRuleEvaluator = approverRuleEvaluator;
        this.leaseService = leaseService;
    }

    @Scheduled(fixedDelayString = "${alert.poll.fixed-delay-ms:30000}",
               initialDelayString = "${alert.poll.initial-delay-ms:10000}")
    public void runAllRules() {
        String leaseName = "alert-rule-engine";
        Duration leaseDuration = Duration.ofMinutes(2);
        if (!leaseService.tryAcquire(leaseName, leaseDuration)) {
            log.debug("Another Alert Service instance owns the rule-engine lease; skipping this cycle.");
            return;
        }

        AtomicBoolean leaseLost = new AtomicBoolean(false);
        ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "alert-rule-engine-lease-renewal");
            thread.setDaemon(true);
            return thread;
        });
        heartbeat.scheduleAtFixedRate(() -> {
            if (!leaseService.renew(leaseName, leaseDuration)) {
                leaseLost.set(true);
                log.error("Alert rule-engine lease was lost; this instance will stop starting additional evaluators.");
            }
        }, 30, 30, TimeUnit.SECONDS);

        try {
            runIfLeaseOwned("fleet", fleetRuleEvaluator::evaluate, leaseLost);
            runIfLeaseOwned("schedule", scheduleRuleEvaluator::evaluate, leaseLost);
            runIfLeaseOwned("maintenance", maintenanceRuleEvaluator::evaluate, leaseLost);
            runIfLeaseOwned("approver", approverRuleEvaluator::evaluate, leaseLost);
        } finally {
            heartbeat.shutdownNow();
            leaseService.release(leaseName);
        }
    }

    private void runIfLeaseOwned(String name, Runnable evaluator, AtomicBoolean leaseLost) {
        if (!leaseLost.get()) {
            runSafely(name, evaluator);
        }
    }

    private void runSafely(String name, Runnable evaluator) {
        try {
            evaluator.run();
        } catch (Exception e) {

            log.error("Rule evaluation for '{}' failed unexpectedly this cycle: {}", name, e.getMessage(), e);
        }
    }
}
