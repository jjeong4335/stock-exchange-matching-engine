package com.nyu.cs6103.exchange.server;

import com.nyu.cs6103.exchange.common.MatchResult;
import com.nyu.cs6103.exchange.common.Order;
import com.nyu.cs6103.exchange.server.repo.OrderRepository;

import java.sql.SQLException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Settles matched trades and persists cancellations off the matching thread.
 *
 * Responsibility split: the matching engine decides <em>what</em> traded; this
 * class makes it durable. Before the split, both the publishing of market data
 * and the persistence queue lived inside one listener in {@code ExchangeServer},
 * so neither could be tested without starting the whole server.
 *
 * Exactly one worker thread is used, so trades settle in the order they were
 * matched -- a pool would not preserve that. A failed settlement is reported,
 * counted, and does not stop later ones.
 */
public class SettlementService implements AutoCloseable {

    private final OrderRepository orders;
    private final Consumer<String> errorSink;
    private final ExecutorService worker;
    private final AtomicLong settledBatches = new AtomicLong();
    private final AtomicLong failedBatches = new AtomicLong();

    public SettlementService(OrderRepository orders, Consumer<String> errorSink) {
        this.orders = orders;
        this.errorSink = errorSink;
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "persistence");
            t.setDaemon(true);
            return t;
        });
    }

    /** Queues one match result for atomic settlement. Never blocks the caller. */
    public void settleAsync(MatchResult result) {
        worker.execute(() -> {
            try {
                orders.settle(result.trades(), result.touchedOrders());
                settledBatches.incrementAndGet();
            } catch (SQLException | RuntimeException e) {
                failedBatches.incrementAndGet();
                errorSink.accept("SETTLEMENT FAILED: " + e.getMessage());
            }
        });
    }

    /** Keeps the stored order history consistent with the in-memory book. */
    public void cancelAsync(Order order) {
        worker.execute(() -> {
            try {
                orders.markCancelled(order);
            } catch (SQLException | RuntimeException e) {
                errorSink.accept("cancel persist failed: " + e.getMessage());
            }
        });
    }

    /** Blocks until everything queued so far has been processed. */
    public void awaitDrain() {
        try {
            worker.submit(() -> { }).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("settlement did not drain", e);
        }
    }

    public long settledBatches() {
        return settledBatches.get();
    }

    public long failedBatches() {
        return failedBatches.get();
    }

    @Override
    public void close() {
        worker.shutdown();
        try {
            worker.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
