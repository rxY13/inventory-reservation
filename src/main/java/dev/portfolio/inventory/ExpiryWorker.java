package dev.portfolio.inventory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="inventory.sweep.enabled", havingValue="true")
class ExpiryWorker {
    private final InventoryService service;

    ExpiryWorker(InventoryService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString="${inventory.sweep.ms}")
    void expire() {
        service.expireBatch();
    }
}
