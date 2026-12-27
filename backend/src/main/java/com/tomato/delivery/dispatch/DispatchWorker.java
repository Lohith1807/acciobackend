package com.tomato.delivery.dispatch;

import com.tomato.delivery.order.OrderEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final DispatchService dispatchService;

    public DispatchWorker(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    /**
     * Sub-second wakeup triggered AFTER_COMMIT when an order becomes READY.
     * Executes asynchronously on the dispatchExecutor pool, never blocking the HTTP thread.
     */
    @Async("dispatchExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderReady(OrderEvents.OrderReadyEvent event) {
        try {
            dispatchService.dispatchOrderImmediately(event.orderId());
        } catch (Exception ex) {
            log.warn("Immediate dispatch attempt deferred to queue for order {}: {}", event.orderId(), ex.getMessage());
        }
    }

    /**
     * Periodic queue sweep handling new jobs, 30s offer timeouts, and radius expansion retries.
     */
    @Scheduled(fixedDelayString = "${app.dispatch.poll-interval-ms:500}")
    public void pollDispatchQueue() {
        try {
            dispatchService.processDueJobs();
        } catch (Exception ex) {
            log.error("Error in dispatch queue poll", ex);
        }
    }

    /**
     * Self-healing sweep: recovers EXHAUSTED or orphaned OFFERED dispatch jobs so
     * unassigned READY orders automatically resume dispatch after outages.
     */
    @Scheduled(fixedDelayString = "${app.dispatch.recovery-interval-ms:10000}")
    public void recoverStuckDispatchJobs() {
        try {
            int recovered = dispatchService.recoverStuckJobs();
            if (recovered > 0) {
                log.info("Self-healing sweep re-queued {} stuck/exhausted dispatch jobs", recovered);
            }
        } catch (Exception ex) {
            log.error("Error in self-healing dispatch recovery sweep", ex);
        }
    }
}
