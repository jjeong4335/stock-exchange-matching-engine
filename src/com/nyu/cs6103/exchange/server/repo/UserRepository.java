package com.nyu.cs6103.exchange.server.repo;

import java.sql.SQLException;
import java.util.Optional;

/** Account creation and credential checks. */
public interface UserRepository {

    record User(long id, String username, long cashCents) { }

    /** Creates an account. Throws if the username is taken. */
    User register(String username, char[] password, long startingCashCents) throws SQLException;

    /** Empty for a bad username and a bad password alike. */
    Optional<User> authenticate(String username, char[] password) throws SQLException;
}
