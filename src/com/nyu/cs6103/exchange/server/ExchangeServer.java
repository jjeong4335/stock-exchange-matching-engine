package com.nyu.cs6103.exchange.server;

import com.nyu.cs6103.exchange.common.BookSnapshot;
import com.nyu.cs6103.exchange.common.MatchResult;
import com.nyu.cs6103.exchange.common.Order;
import com.nyu.cs6103.exchange.common.Protocol;
import com.nyu.cs6103.exchange.common.Trade;
import com.nyu.cs6103.exchange.server.db.Db;
import com.nyu.cs6103.exchange.server.db.TradeDao;
import com.nyu.cs6103.exchange.server.db.UserDao;
import com.nyu.cs6103.exchange.server.repo.LedgerRepository;
import com.nyu.cs6103.exchange.server.repo.UserRepository;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Ties the whole server together.
 *
 * Thread inventory, which is the part worth understanding:
 *   1  accept thread            -- blocks in accept(), hands sockets to the pool
 *   N  client handler threads   -- one per connection, read and parse only
 *   1  matching thread          -- sole owner of every OrderBook
 *   1  persistence thread       -- settles trades in arrival order
 *   N  session writer threads   -- one per connection, drains an outbound queue
 *
 * Persistence runs on its own single thread rather than inline on the matching
 * thread. Disk I/O is orders of magnitude slower than an in-memory match, so
 * settling inline would let database latency dictate matching throughput.
 * Keeping it to exactly one thread preserves the order trades were matched in,
 * which a general thread pool would not.
 *
 * Wiring: the server is a composition root. Its main constructor takes the
 * repositories as interfaces (constructor injection), so a test can hand it
 * fakes; {@link #ExchangeServer(int, Db)} is the production wiring that builds
 * the JDBC implementations. Validation lives in {@link OrderValidator} and
 * persistence in {@link SettlementService}.
 */
public class ExchangeServer implements AutoCloseable {

    public static final List<String> SYMBOLS = List.of("AAPL", "MSFT", "NVDA");
    private static final int SNAPSHOT_DEPTH = 5;

    private final int port;
    private final UserRepository users;
    private final LedgerRepository trades;
    private final Broadcaster broadcaster = new Broadcaster();
    private final MatchingEngine engine;
    private final OrderValidator validator;
    private final SettlementService settlement;

    private final ExecutorService clientPool =
            Executors.newFixedThreadPool(32, r -> {
                Thread t = new Thread(r, "client-handler");
                t.setDaemon(true);
                return t;
            });

    private ServerSocket serverSocket;
    private Thread engineThread;
    private Thread acceptThread;
    private volatile boolean running = false;

    /** Production wiring: JDBC repositories over the given database. */
    public ExchangeServer(int port, Db db) throws SQLException {
        this(port, new UserDao(initialised(db)), new TradeDao(db));
    }

    /** Dependency-injected constructor; any repository implementation works. */
    public ExchangeServer(int port, UserRepository users, LedgerRepository trades) {
        this.port = port;
        this.users = users;
        this.trades = trades;
        this.settlement = new SettlementService(trades, System.err::println);
        this.engine = new MatchingEngine(SYMBOLS, new EngineListener());
        this.validator = new OrderValidator(engine::knowsSymbol, trades);
    }

    private static Db initialised(Db db) throws SQLException {
        db.initSchema();
        return db;
    }

    /** Binds, starts every thread, and returns the actual bound port. */
    public int start() throws IOException {
        serverSocket = new ServerSocket(port);
        running = true;

        engineThread = new Thread(engine, "matching-engine");
        engineThread.start();

        acceptThread = new Thread(this::acceptLoop, "accept");
        acceptThread.start();

        int bound = serverSocket.getLocalPort();
        System.out.println("exchange listening on port " + bound
                + " symbols=" + String.join(",", SYMBOLS));
        return bound;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                socket.setTcpNoDelay(true);
                Session session = new Session(socket);
                broadcaster.add(session);
                clientPool.execute(new ClientHandler(
                        socket, session, engine, broadcaster, users, trades, validator, SYMBOLS));
            } catch (IOException e) {
                if (running) {
                    System.err.println("accept failed: " + e.getMessage());
                }
            }
        }
    }

    /** Receives engine callbacks on the matching thread. Must not block. */
    private class EngineListener implements MatchingEngine.Listener {

        @Override
        public void onMatch(MatchResult result) {
            // Publish immediately; persist off-thread.
            for (Trade t : result.trades()) {
                broadcaster.broadcast(Protocol.encodeTrade(t));
            }
            for (Order o : result.touchedOrders()) {
                if (o.filled() > 0) {
                    broadcaster.sendToUser(o.userId(), Protocol.encodeFill(
                            o.id(), o.filled(), o.priceCents(), o.status().name()));
                }
            }
            settlement.settleAsync(result);
        }

        @Override
        public void onCancelled(Order order) {
            settlement.cancelAsync(order);
        }

        @Override
        public void onBookChanged(BookSnapshot snapshot) {
            broadcaster.broadcast(Protocol.encodeBook(snapshot));
        }

        @Override
        public void onRejected(Order order, String reason) {
            broadcaster.sendToUser(order.userId(), Protocol.error(reason));
        }
    }

    @Override
    public void close() {
        running = false;
        engine.shutdown();
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
            // shutting down anyway
        }
        broadcaster.closeAll();
        clientPool.shutdownNow();
        settlement.close();
        try {
            if (engineThread != null) {
                engineThread.join(2000);
            }
            if (acceptThread != null) {
                acceptThread.join(2000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public SettlementService settlement() {
        return settlement;
    }

    public MatchingEngine engine() {
        return engine;
    }

    public LedgerRepository trades() {
        return trades;
    }

    /** Waits for the persistence queue to drain; used by tests and shutdown. */
    public void awaitSettlement() {
        settlement.awaitDrain();
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 5555;
        ExchangeServer server = new ExchangeServer(port, Db.file("./exchange-data"));
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
