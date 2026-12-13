package com.nyu.cs6103.exchange.server;

import com.nyu.cs6103.exchange.common.MatchResult;
import com.nyu.cs6103.exchange.common.Order;
import com.nyu.cs6103.exchange.common.Side;
import com.nyu.cs6103.exchange.common.Trade;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Unit tests for the classes extracted from ClientHandler and ExchangeServer,
 * run against {@link FakeLedger} -- no sockets, no database, no threads other
 * than the settlement worker.
 */
public class UnitTest {

    private static int passed = 0;
    private static int failed = 0;
    private static final Set<String> SYMBOLS = Set.of("AAPL", "MSFT");

    public static void main(String[] args) throws Exception {
        testValidOrdersPass();
        testSyntaxErrors();
        testInsufficientFunds();
        testInsufficientShares();
        testNotionalOverflowRejected();
        testSyntaxCheckedBeforeDatabase();
        testSettlementInOrder();
        testSettlementFailureIsIsolated();
        testCancelPersisted();
        testServerAcceptsInjectedRepositories();

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ---- OrderValidator ----

    private static OrderValidator validator(FakeLedger ledger) {
        return new OrderValidator(SYMBOLS::contains, ledger);
    }

    private static String[] order(String symbol, String side, String price, String qty) {
        return new String[] {"ORDER", symbol, side, price, qty};
    }

    private static void testValidOrdersPass() throws Exception {
        FakeLedger ledger = new FakeLedger().withCash(1, 10_000_00).withShares(1, "AAPL", 50);
        OrderValidator v = validator(ledger);
        Order buy = v.validate(1, order("AAPL", "buy", "10000", "100"));
        check("buy using exactly all cash is accepted",
                buy.side() == Side.BUY && buy.quantity() == 100 && buy.priceCents() == 10000);
        Order sell = v.validate(1, order("AAPL", "SELL", "10500", "50"));
        check("sell of exactly all shares is accepted", sell.side() == Side.SELL);
    }

    private static void testSyntaxErrors() {
        OrderValidator v = validator(new FakeLedger().withCash(1, 1_000_000_00));
        expectRefusal(v, new String[] {"ORDER", "AAPL", "BUY"}, "usage:");
        expectRefusal(v, order("TSLA", "BUY", "100", "1"), "unknown symbol TSLA");
        expectRefusal(v, order("AAPL", "HOLD", "100", "1"), "side must be BUY or SELL");
        expectRefusal(v, order("AAPL", "BUY", "1.5", "1"), "price must be a whole number");
        expectRefusal(v, order("AAPL", "BUY", "100", "x"), "quantity must be a whole number");
        expectRefusal(v, order("AAPL", "BUY", "0", "1"), "price must be positive");
        expectRefusal(v, order("AAPL", "BUY", "100", "-5"), "quantity must be positive");
    }

    private static void testInsufficientFunds() {
        OrderValidator v = validator(new FakeLedger().withCash(1, 999_99));
        expectRefusal(v, order("AAPL", "BUY", "10000", "10"), "insufficient funds: need 100000 have 99999");
    }

    private static void testInsufficientShares() {
        OrderValidator v = validator(new FakeLedger().withShares(1, "MSFT", 9));
        expectRefusal(v, order("MSFT", "SELL", "100", "10"), "insufficient shares: need 10 have 9");
        expectRefusal(v, order("AAPL", "SELL", "100", "1"), "insufficient shares: need 1 have 0");
    }

    private static void testNotionalOverflowRejected() {
        // Long.MAX_VALUE / 2 * 3 wraps negative; before the fix this passed a
        // cash >= needed check for any account.
        OrderValidator v = validator(new FakeLedger().withCash(1, 0));
        expectRefusal(v, order("AAPL", "BUY", String.valueOf(Long.MAX_VALUE / 2), "3"),
                "order notional too large");
    }

    private static void testSyntaxCheckedBeforeDatabase() {
        FakeLedger ledger = new FakeLedger();
        OrderValidator v = validator(ledger);
        expectRefusal(v, order("AAPL", "BUY", "abc", "1"), "price must be a whole number");
        check("malformed order never reaches the repository", ledger.cashReads == 0);
    }

    // ---- SettlementService ----

    private static MatchResult match(long buyer, long seller, long qty) {
        Order resting = new Order(seller, "AAPL", Side.SELL, 10000, qty);
        Order aggressor = new Order(buyer, "AAPL", Side.BUY, 10000, qty);
        resting.reduceBy(qty);
        aggressor.reduceBy(qty);
        Trade t = new Trade("AAPL", 10000, qty, aggressor.id(), resting.id(),
                buyer, seller, Instant.now());
        return new MatchResult(List.of(t), List.of(aggressor, resting));
    }

    private static void testSettlementInOrder() {
        FakeLedger ledger = new FakeLedger();
        try (SettlementService s = new SettlementService(ledger, msg -> { })) {
            for (int i = 1; i <= 50; i++) {
                s.settleAsync(match(1, 2, i));
            }
            s.awaitDrain();
            List<Long> qtys = new ArrayList<>();
            ledger.settledBatches.forEach(b -> qtys.add(b.get(0).quantity()));
            boolean ordered = true;
            for (int i = 0; i < qtys.size(); i++) {
                ordered &= qtys.get(i) == i + 1;
            }
            check("50 batches settled", s.settledBatches() == 50 && qtys.size() == 50);
            check("batches settled in the order they were matched", ordered);
        }
    }

    private static void testSettlementFailureIsIsolated() {
        FakeLedger ledger = new FakeLedger();
        ledger.failSettleCalls.add(2);
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        try (SettlementService s = new SettlementService(ledger, errors::add)) {
            s.settleAsync(match(1, 2, 1));
            s.settleAsync(match(1, 2, 2));
            s.settleAsync(match(1, 2, 3));
            s.awaitDrain();
            check("a failed batch is counted", s.failedBatches() == 1);
            check("later batches still settle after a failure", s.settledBatches() == 2);
            check("the failure is reported",
                    errors.size() == 1 && errors.get(0).startsWith("SETTLEMENT FAILED"));
        }
    }

    private static void testCancelPersisted() {
        FakeLedger ledger = new FakeLedger();
        Order o = new Order(7, "MSFT", Side.BUY, 100, 5);
        o.markCancelled();
        try (SettlementService s = new SettlementService(ledger, msg -> { })) {
            s.cancelAsync(o);
            s.awaitDrain();
        }
        check("cancellation reaches the repository", ledger.cancelledOrderIds.equals(List.of(o.id())));
    }

    // ---- ExchangeServer wiring ----

    private static void testServerAcceptsInjectedRepositories() throws Exception {
        FakeLedger ledger = new FakeLedger();
        UserRepositoryStub users = new UserRepositoryStub();
        try (ExchangeServer server = new ExchangeServer(0, users, ledger)) {
            server.start();
            server.engine().submit(new Order(2, "AAPL", Side.SELL, 10000, 10));
            server.engine().submit(new Order(1, "AAPL", Side.BUY, 10000, 4));
            long deadline = System.currentTimeMillis() + 3000;
            while (server.settlement().settledBatches() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            server.awaitSettlement();
            check("server settles through an injected fake repository (no database)",
                    ledger.tradeCount() == 1 && ledger.settledBatches.get(0).get(0).quantity() == 4);
        }
    }

    /** Minimal UserRepository; the wiring test never logs anyone in. */
    private static final class UserRepositoryStub
            implements com.nyu.cs6103.exchange.server.repo.UserRepository {
        @Override public User register(String u, char[] p, long c) { return new User(1, u, c); }
        @Override public java.util.Optional<User> authenticate(String u, char[] p) {
            return java.util.Optional.empty();
        }
    }

    // ---- helpers ----

    private static void expectRefusal(OrderValidator v, String[] fields, String expectedPrefix) {
        try {
            v.validate(1, fields);
            check("refuses " + String.join("|", fields), false);
        } catch (IllegalArgumentException e) {
            check("refuses " + String.join("|", fields) + " -> " + e.getMessage(),
                    e.getMessage().startsWith(expectedPrefix));
        } catch (Exception e) {
            check("refuses " + String.join("|", fields) + " (unexpected " + e + ")", false);
        }
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  PASS  " + name);
        } else {
            failed++;
            System.out.println("  FAIL  " + name);
        }
    }
}
