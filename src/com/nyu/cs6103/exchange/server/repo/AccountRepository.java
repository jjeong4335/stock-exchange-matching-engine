package com.nyu.cs6103.exchange.server.repo;

import java.sql.SQLException;

/**
 * Read and seed access to account balances.
 *
 * The pre-trade risk check needs only these two reads, so it depends on this
 * narrow interface rather than on the whole JDBC data access class. That is
 * what lets {@code OrderValidatorTest} run against an in-memory fake with no
 * database at all.
 */
public interface AccountRepository {

    long cashOf(long userId) throws SQLException;

    long holdingOf(long userId, String symbol) throws SQLException;

    void seedHolding(long userId, String symbol, long qty) throws SQLException;
}
