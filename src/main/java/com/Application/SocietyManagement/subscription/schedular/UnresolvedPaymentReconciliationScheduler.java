package com.Application.SocietyManagement.subscription.schedular;

import com.Application.SocietyManagement.subscription.service.UnresolvedPaymentReconciliationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "subscription.reconciliation.enabled", havingValue = "true", matchIfMissing = false)
@RequiredArgsConstructor
@Slf4j
public class UnresolvedPaymentReconciliationScheduler {

    private final UnresolvedPaymentReconciliationService reconciliationService;

    @Scheduled(fixedDelayString = "${subscription.reconciliation.poll-delay-ms:60000}")
    public void reconcileUnresolvedPayments() {
        int processed = reconciliationService.reconcilePendingBatch();
        if (processed > 0) {
            log.info("Unresolved payment reconciliation batch processed {} record(s)", processed);
        }
    }
}
