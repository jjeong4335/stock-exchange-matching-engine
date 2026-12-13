package com.nyu.cs6103.exchange.server.repo;

import com.nyu.cs6103.exchange.common.Order;
import com.nyu.cs6103.exchange.common.Trade;

import java.sql.SQLException;
import java.util.List;

/**
 * Write side of the order lifecycle: accept, settle, cancel.
 *
 * Implementations must make {@link #settle} atomic -- either every write for
 * the batch lands or none does. {@code TradeDao} does this with one JDBC
 * transaction; a test fake can simply record the calls.
 */
public interface OrderRepository {

    void insertOrder(Order order) throws SQLException;

    void settle(List<Trade> trades, List<Order> touchedOrders) throws SQLException;

    void markCancelled(Order order) throws SQLException;
}
