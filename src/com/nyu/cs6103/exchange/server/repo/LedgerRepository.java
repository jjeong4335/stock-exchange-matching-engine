package com.nyu.cs6103.exchange.server.repo;

import java.sql.SQLException;

/**
 * The full ledger: balances, order writes, and the audit queries the
 * end-to-end tests use to prove conservation of cash and shares.
 */
public interface LedgerRepository extends AccountRepository, OrderRepository {

    long latestOrderId(String symbol) throws SQLException;

    String orderStatus(long orderId) throws SQLException;

    int tradeCount() throws SQLException;

    long totalHoldings(String symbol) throws SQLException;

    long totalCash() throws SQLException;
}
