package com.nyu.cs6103.exchange.server;

import com.nyu.cs6103.exchange.common.Order;
import com.nyu.cs6103.exchange.common.Side;
import com.nyu.cs6103.exchange.server.repo.AccountRepository;

import java.sql.SQLException;
import java.util.function.Predicate;

/**
 * Turns the raw fields of an ORDER request into an {@link Order}, or refuses it.
 *
 * Two kinds of check happen here, in order:
 *   1. Syntax -- field count, side, whole-number price and quantity, known symbol.
 *   2. Pre-trade risk -- the account can pay for a buy or deliver a sell.
 *
 * This used to live inside {@code ClientHandler}, mixed in with socket reading
 * and session handling, so it could only be exercised by opening a real TCP
 * connection to a real database. Pulled out, it depends on two things only --
 * a symbol predicate and an {@link AccountRepository} -- and every rule can be
 * tested in microseconds against an in-memory fake.
 *
 * Every refusal is an {@link IllegalArgumentException} whose message is sent
 * back to the client verbatim.
 */
public class OrderValidator {

    private final Predicate<String> knownSymbol;
    private final AccountRepository accounts;

    public OrderValidator(Predicate<String> knownSymbol, AccountRepository accounts) {
        this.knownSymbol = knownSymbol;
        this.accounts = accounts;
    }

    /**
     * @param userId the authenticated user placing the order
     * @param f      the split request: {@code ORDER|symbol|side|priceCents|quantity}
     */
    public Order validate(long userId, String[] f) throws SQLException {
        require(f.length == 5, "usage: ORDER|symbol|BUY or SELL|priceCents|quantity");

        String symbol = f[1];
        require(knownSymbol.test(symbol), "unknown symbol " + symbol);
        Side side = parseSide(f[2]);
        long price = parseLong(f[3], "price");
        long qty = parseLong(f[4], "quantity");
        require(price > 0, "price must be positive");
        require(qty > 0, "quantity must be positive");

        preTradeCheck(userId, symbol, side, price, qty);
        return new Order(userId, symbol, side, price, qty);
    }

    /**
     * Refuse an order the account could not settle, before it reaches the
     * book. Without this, a matched trade could fail during settlement, which
     * would mean unwinding an execution other users have already been told
     * about.
     */
    void preTradeCheck(long userId, String symbol, Side side, long price, long qty)
            throws SQLException {
        if (side == Side.BUY) {
            long needed;
            try {
                needed = Math.multiplyExact(price, qty);
            } catch (ArithmeticException e) {
                // price * qty overflowing a long would wrap negative and pass
                // the funds check below; refuse it outright instead.
                throw new IllegalArgumentException("order notional too large");
            }
            long cash = accounts.cashOf(userId);
            require(cash >= needed, "insufficient funds: need " + needed + " have " + cash);
        } else {
            long held = accounts.holdingOf(userId, symbol);
            require(held >= qty, "insufficient shares: need " + qty + " have " + held);
        }
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    static Side parseSide(String raw) {
        try {
            return Side.valueOf(raw.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("side must be BUY or SELL");
        }
    }

    static long parseLong(String raw, String what) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(what + " must be a whole number");
        }
    }
}
