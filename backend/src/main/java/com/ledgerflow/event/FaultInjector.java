package com.ledgerflow.event;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Application-level test hooks used by LedgerProof and tests. These SIMULATE faults inside the process;
 * they are not network or broker outages. Nothing sets them unless the lab is enabled.
 */
@Component
public class FaultInjector {
    private volatile boolean publisherPaused;
    private final AtomicInteger crashAfterSend = new AtomicInteger();
    private final AtomicInteger consumerFailures = new AtomicInteger();

    public void pausePublisher(boolean paused) {
        publisherPaused = paused;
    }

    public boolean publisherPaused() {
        return publisherPaused;
    }

    public void crashPublisherAfterSend(int times) {
        crashAfterSend.set(times);
    }

    public void failConsumer(int times) {
        consumerFailures.set(times);
    }

    public int pendingConsumerFailures() {
        return consumerFailures.get();
    }

    boolean takeCrashAfterSend() {
        return crashAfterSend.getAndUpdate(v -> Math.max(0, v - 1)) > 0;
    }

    boolean takeConsumerFailure() {
        return consumerFailures.getAndUpdate(v -> Math.max(0, v - 1)) > 0;
    }

    public void reset() {
        publisherPaused = false;
        crashAfterSend.set(0);
        consumerFailures.set(0);
    }
}
