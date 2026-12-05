import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.Locale;
import java.util.logging.Logger;

/**
 * Shared helpers for the backend tests. Nothing here talks to the real Supabase.
 *
 * FakeAuth is a local HTTP server that answers the Supabase Auth endpoints User calls
 * (sign up, verify code, password login, get user, logout), so accounts and access
 * tokens work end to end without the real Supabase. FakeDb.reset() also resets it.
 *
 * FakeDb is an in-memory stand-in for the two Supabase tables the Java code uses
 * (users, messages). It understands exactly the SQL statements User and Message send
 * and fails loudly on anything else, so a new or changed query shows up as a test
 * failure instead of silently passing. It does NOT check that the SQL is valid
 * Postgres: the DB-backed UserTest and MessageTest (run against real Supabase) cover that.
 *
 * Tests must run with SUPABASE_DB_URL=jdbc:fake:test (see run-tests.sh).
 */
public final class TestSupport {

    public static final int WAIT_MS = 3000;
    public static final int QUIET_MS = 300;

    private TestSupport() {
    }

    // =====================================================================
    // Fake database
    // =====================================================================

    public static final class FakeDb implements Driver {

        public static final Map<String, Map<String, Object>> users = new ConcurrentHashMap<>();
        public static final List<Map<String, Object>> messages = new CopyOnWriteArrayList<>();
        private static boolean registered;

        /** Registers the driver once and empties both tables. */
        public static synchronized void reset() throws SQLException {
            String url = System.getenv("SUPABASE_DB_URL");
            if (url == null || !url.startsWith("jdbc:fake:")) {
                throw new IllegalStateException(
                        "Run the tests with SUPABASE_DB_URL=jdbc:fake:test (use run-tests.sh) so they never touch the real database.");
            }
            if (!registered) {
                DriverManager.registerDriver(new FakeDb());
                registered = true;
            }
            users.clear();
            messages.clear();
            FakeAuth.reset();
        }

        /** Puts an in-memory User into the users table, so User.findByID (and chat history) can find it. */
        public static void addUser(User user) {
            Map<String, Object> row = new HashMap<>();
            row.put("user_id", user.getUserID());
            row.put("username", user.getUsername());
            row.put("email", user.getEmail());
            row.put("first_name", user.getFirstName());
            row.put("last_name", user.getLastName());
            row.put("failed_login_attempts", 0);
            row.put("lockout_until", 0L);
            users.put(user.getUserID(), row);
        }

        public static boolean messageSaved(String messageId) {
            return messages.stream().anyMatch(m -> messageId.equals(m.get("message_id")));
        }

        @Override public Connection connect(String url, Properties info) {
            if (!acceptsURL(url)) {
                return null;
            }
            return (Connection) Proxy.newProxyInstance(FakeDb.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement")) {
                            return statement((String) args[0]);
                        }
                        return defaultValue(method.getReturnType());
                    });
        }

        private static PreparedStatement statement(String sql) {
            Map<Integer, Object> p = new ConcurrentHashMap<>();
            return (PreparedStatement) Proxy.newProxyInstance(FakeDb.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "setString":
                            case "setObject":
                            case "setLong":
                            case "setInt":
                                p.put((Integer) args[0], args[1]);
                                return null;
                            case "executeUpdate":
                                return update(sql, p);
                            case "executeQuery":
                                return resultSet(query(sql, p));
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private static synchronized int update(String sql, Map<Integer, Object> p) throws SQLException {
            if (sql.startsWith("insert into messages")) {
                if (messageSaved((String) p.get(1))) {
                    return 0;                                       // on conflict do nothing
                }
                Map<String, Object> row = new HashMap<>();
                row.put("message_id", p.get(1));
                row.put("ride_id", p.get(2));
                row.put("sender_id", p.get(3));
                row.put("text", p.get(4));
                row.put("sent_at", p.get(5));
                messages.add(row);
                return 1;
            }
            if (sql.startsWith("insert into users")) {
                String username = (String) p.get(2);
                String email = (String) p.get(3);
                for (Map<String, Object> u : users.values()) {
                    if (((String) u.get("username")).equalsIgnoreCase(username)) {
                        throw new SQLException("duplicate key value violates unique constraint \"users_username_key\"", "23505");
                    }
                    if (u.get("email").equals(email)) {
                        throw new SQLException("duplicate key value violates unique constraint \"users_email_key\"", "23505");
                    }
                }
                Map<String, Object> row = new HashMap<>();
                row.put("user_id", p.get(1));
                row.put("username", username);
                row.put("email", email);
                row.put("first_name", p.get(4));
                row.put("last_name", p.get(5));
                row.put("failed_login_attempts", 0);
                row.put("lockout_until", 0L);
                users.put((String) p.get(1), row);
                return 1;
            }
            if (sql.startsWith("update users set failed_login_attempts = 0")) {
                Map<String, Object> u = users.get((String) p.get(1));
                if (u != null) {
                    u.put("failed_login_attempts", 0);
                    u.put("lockout_until", 0L);
                }
                return u == null ? 0 : 1;
            }
            throw new SQLException("FakeDb does not understand this update: " + sql);
        }

        private static synchronized List<Map<String, Object>> query(String sql, Map<Integer, Object> p) throws SQLException {
            List<Map<String, Object>> rows = new ArrayList<>();
            if (sql.startsWith("select message_id, ride_id, sender_id, text, sent_at from messages")) {
                for (Map<String, Object> m : messages) {
                    if (m.get("ride_id").equals(p.get(1))) {
                        rows.add(m);
                    }
                }
                rows.sort(Comparator.comparing((Map<String, Object> m) -> (OffsetDateTime) m.get("sent_at"))
                        .thenComparing(m -> (String) m.get("message_id")));
                return rows;
            }
            if (sql.startsWith("select 1 from users where lower(username)")) {
                users.values().stream().filter(u -> ((String) u.get("username")).equalsIgnoreCase((String) p.get(1)))
                        .forEach(rows::add);
                return rows;
            }
            if (sql.startsWith("select 1 from users where email")
                    || (sql.startsWith("select user_id, username") && sql.contains("where email"))) {
                users.values().stream().filter(u -> u.get("email").equals(p.get(1))).forEach(rows::add);
                return rows;
            }
            if ((sql.startsWith("select user_id, username") && sql.contains("where user_id"))
                    || sql.startsWith("select failed_login_attempts, lockout_until from users")) {
                Map<String, Object> u = users.get((String) p.get(1));
                if (u != null) {
                    rows.add(u);
                }
                return rows;
            }
            if (sql.startsWith("update users set failed_login_attempts = (case")) {
                // Same rule as User.recordFailedAttempt(): an expired lock restarts the count,
                // reaching the max sets the lock.
                long now = (Long) p.get(1);
                int max = (Integer) p.get(3);
                long lockUntil = (Long) p.get(4);
                Map<String, Object> u = users.get((String) p.get(6));
                if (u != null) {
                    long lock = (Long) u.get("lockout_until");
                    boolean expired = lock > 0 && lock <= now;
                    int count = (expired ? 0 : (Integer) u.get("failed_login_attempts")) + 1;
                    u.put("failed_login_attempts", count);
                    u.put("lockout_until", count >= max ? lockUntil : (expired ? 0L : lock));
                    rows.add(u);
                }
                return rows;
            }
            throw new SQLException("FakeDb does not understand this query: " + sql);
        }

        private static ResultSet resultSet(List<Map<String, Object>> rows) {
            int[] index = {-1};
            return (ResultSet) Proxy.newProxyInstance(FakeDb.class.getClassLoader(),
                    new Class<?>[] {ResultSet.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "next":
                                return ++index[0] < rows.size();
                            case "getString":
                                return (String) rows.get(index[0]).get((String) args[0]);
                            case "getInt":
                                return ((Number) rows.get(index[0]).get((String) args[0])).intValue();
                            case "getLong":
                                return ((Number) rows.get(index[0]).get((String) args[0])).longValue();
                            case "getObject":
                                return rows.get(index[0]).get((String) args[0]);
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private static Object defaultValue(Class<?> type) {
            if (type == boolean.class) return false;
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            return null;
        }

        @Override public boolean acceptsURL(String url) { return url != null && url.startsWith("jdbc:fake:"); }
        @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
        @Override public int getMajorVersion() { return 1; }
        @Override public int getMinorVersion() { return 0; }
        @Override public boolean jdbcCompliant() { return false; }
        @Override public Logger getParentLogger() { return Logger.getAnonymousLogger(); }
    }

    // =====================================================================
    // Fake Supabase Auth
    // =====================================================================

    /**
     * Answers the Supabase Auth REST endpoints User uses, the way Supabase does:
     *  POST /auth/v1/signup                     new unverified account, emails a code (see codeFor)
     *  POST /auth/v1/verify                     right code -> verified + session
     *  POST /auth/v1/resend                     new code
     *  POST /auth/v1/token?grant_type=password  session, or 400 invalid_credentials / email_not_confirmed
     *  GET  /auth/v1/user                       {"id":...} for a live token, 403 otherwise
     *  POST /auth/v1/logout                     ends that token's session
     * Like Supabase, it requires the key in the apikey header and refuses it as a Bearer token.
     */
    public static final class FakeAuth {

        public static final String KEY = "sb_publishable_test";

        private static final Map<String, Account> accounts = new ConcurrentHashMap<>();   // by email
        private static final Map<String, String> codes = new ConcurrentHashMap<>();       // email -> code
        private static final Map<String, String> tokens = new ConcurrentHashMap<>();      // token -> user id
        private static HttpServer server;

        private static final class Account {
            final String id;
            final String password;
            volatile boolean confirmed;

            Account(String id, String password) {
                this.id = id;
                this.password = password;
            }
        }

        private FakeAuth() {
        }

        /** Starts the server once, points User at it, and forgets every account and token. */
        public static synchronized void reset() {
            if (server == null) {
                try {
                    server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                server.createContext("/auth/v1/", FakeAuth::handle);
                server.start();
            }
            User.useAuthServerForTests("http://localhost:" + server.getAddress().getPort(), KEY);
            accounts.clear();
            codes.clear();
            tokens.clear();
        }

        /** The code Supabase would have emailed to this address (null if none). */
        public static String codeFor(String email) {
            return codes.get(email.trim().toLowerCase(Locale.ROOT));
        }

        /** True if Supabase Auth has an account for this email; the password lives only here. */
        public static boolean hasAccount(String email) {
            return accounts.containsKey(email.trim().toLowerCase(Locale.ROOT));
        }

        /** Gives a user a live access token without a password (for in-memory test users). */
        public static void addToken(String token, String userId) {
            tokens.put(token, userId);
        }

        private static void handle(HttpExchange exchange) throws IOException {
            try {
                String apiKey = exchange.getRequestHeaders().getFirst("apikey");
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                if (!KEY.equals(apiKey)) {
                    send(exchange, 401, "{\"message\":\"No API key found in request\"}");
                    return;
                }
                if (("Bearer " + KEY).equals(authorization)) {
                    send(exchange, 401, "{\"message\":\"Publishable keys are not JWTs\"}");
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                String query = exchange.getRequestURI().getQuery();
                String method = exchange.getRequestMethod();
                JsonObject body = new JsonObject();
                byte[] raw = exchange.getRequestBody().readAllBytes();
                if (raw.length > 0) {
                    body = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
                }

                if (method.equals("POST") && path.equals("/auth/v1/signup")) {
                    String email = body.get("email").getAsString();
                    if (accounts.containsKey(email)) {
                        send(exchange, 422, "{\"error_code\":\"user_already_exists\",\"msg\":\"User already registered\"}");
                        return;
                    }
                    Account account = new Account(UUID.randomUUID().toString(), body.get("password").getAsString());
                    accounts.put(email, account);
                    codes.put(email, newCode());
                    send(exchange, 200, "{\"id\":\"" + account.id + "\",\"email\":\"" + email + "\"}");
                } else if (method.equals("POST") && path.equals("/auth/v1/verify")) {
                    String email = body.get("email").getAsString();
                    Account account = accounts.get(email);
                    String code = codes.get(email);
                    if (account == null || code == null || !code.equals(body.get("token").getAsString())) {
                        send(exchange, 403, "{\"error_code\":\"otp_expired\",\"msg\":\"Token has expired or is invalid\"}");
                        return;
                    }
                    account.confirmed = true;
                    codes.remove(email);
                    send(exchange, 200, session(account.id));
                } else if (method.equals("POST") && path.equals("/auth/v1/resend")) {
                    String email = body.get("email").getAsString();
                    Account account = accounts.get(email);
                    if (account != null && !account.confirmed) {
                        codes.put(email, newCode());
                    }
                    send(exchange, 200, "{}");
                } else if (method.equals("POST") && path.equals("/auth/v1/token")
                        && "grant_type=password".equals(query)) {
                    Account account = accounts.get(body.get("email").getAsString());
                    if (account == null || !account.password.equals(body.get("password").getAsString())) {
                        send(exchange, 400, "{\"error_code\":\"invalid_credentials\",\"msg\":\"Invalid login credentials\"}");
                    } else if (!account.confirmed) {
                        send(exchange, 400, "{\"error_code\":\"email_not_confirmed\",\"msg\":\"Email not confirmed\"}");
                    } else {
                        send(exchange, 200, session(account.id));
                    }
                } else if (method.equals("GET") && path.equals("/auth/v1/user")) {
                    String userId = tokens.get(bearer(authorization));
                    if (userId == null) {
                        send(exchange, 403, "{\"error_code\":\"bad_jwt\",\"msg\":\"invalid JWT\"}");
                    } else {
                        send(exchange, 200, "{\"id\":\"" + userId + "\"}");
                    }
                } else if (method.equals("POST") && path.equals("/auth/v1/logout")) {
                    tokens.remove(bearer(authorization));
                    send(exchange, 204, null);
                } else {
                    send(exchange, 404, "{\"msg\":\"FakeAuth does not know " + method + " " + path + "\"}");
                }
            } catch (RuntimeException e) {
                send(exchange, 500, "{\"msg\":\"FakeAuth error: " + e + "\"}");
            }
        }

        private static String session(String userId) {
            String token = "token-" + UUID.randomUUID();
            tokens.put(token, userId);
            return "{\"access_token\":\"" + token + "\",\"token_type\":\"bearer\",\"user\":{\"id\":\"" + userId + "\"}}";
        }

        private static String bearer(String authorization) {
            if (authorization == null || !authorization.startsWith("Bearer ")) {
                return "";
            }
            return authorization.substring("Bearer ".length());
        }

        private static String newCode() {
            return String.format("%06d", (int) (Math.random() * 1_000_000));
        }

        private static void send(HttpExchange exchange, int status, String json) throws IOException {
            if (json == null) {
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
                return;
            }
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    /**
     * Signs up AND verifies an account through the real User code (against FakeAuth and FakeDb),
     * so it can log in. Returns the user from register(): logged out.
     */
    public static User register(String username, String email, String password) throws Exception {
        User user = User.register(username, email, password, username, "Trojan");
        User.verifyEmail(email, FakeAuth.codeFor(email)).logout();
        return user;
    }

    // =====================================================================
    // Users and rides
    // =====================================================================

    /** A User in memory (its constructor is private, so reflection is used), already logged in. */
    public static User loggedInUser(String name) {
        User user = loggedOutUser(name);
        setLoggedIn(user, true);
        return user;
    }

    public static User loggedOutUser(String name) {
        try {
            Constructor<User> ctor = User.class.getDeclaredConstructor(
                    String.class, String.class, String.class, String.class, String.class, int.class, long.class);
            ctor.setAccessible(true);
            return ctor.newInstance(UUID.randomUUID().toString(), name, name + "@usc.edu", name, "Trojan", 0, 0L);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void setLoggedIn(User user, boolean value) {
        try {
            Field f = User.class.getDeclaredField("isLoggedIn");
            f.setAccessible(true);
            f.setBoolean(user, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An open ride departing tomorrow, from USC to LAX. */
    public static Ride ride(User creator, int passengerLimit) {
        return Ride.createRide(creator, new Coordinate(34.0224, -118.2851), new Coordinate(33.9416, -118.4085),
                LocalDateTime.now().plusDays(1), passengerLimit);
    }

    public static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }

    /** Two ends of one loopback TCP connection: [0] is the client side, [1] the server side. */
    public static Socket[] socketPair() throws IOException {
        try (ServerSocket listener = new ServerSocket(0)) {
            Socket client = new Socket("localhost", listener.getLocalPort());
            Socket server = listener.accept();
            return new Socket[] {client, server};
        }
    }

    // =====================================================================
    // WebSocket test client (the "browser" side)
    // =====================================================================

    /** Speaks just enough WebSocket to test the server: masked frames out, plain frames in. */
    public static final class WsClient implements AutoCloseable {
        public final Socket socket;
        private final DataInputStream in;
        private final OutputStream out;

        public WsClient(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new DataInputStream(socket.getInputStream());
            this.out = socket.getOutputStream();
        }

        /** Connects to host:port and performs the HTTP upgrade. Returns the status line. */
        public static WsClient connect(int port) throws IOException {
            WsClient c = new WsClient(new Socket("localhost", port));
            c.writeAscii("GET /chat HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n");
            String response = c.readHttpResponse();
            if (!response.startsWith("HTTP/1.1 101")) {
                throw new IOException("Upgrade refused: " + response);
            }
            return c;
        }

        public void writeAscii(String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        /** Reads an HTTP response head (up to the blank line). */
        public String readHttpResponse() throws IOException {
            socket.setSoTimeout(WAIT_MS);
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int matched = 0;
            String end = "\r\n\r\n";
            while (matched < 4) {
                int b = in.read();
                if (b == -1) {
                    break;
                }
                head.write(b);
                matched = (b == end.charAt(matched)) ? matched + 1 : (b == '\r' ? 1 : 0);
            }
            return head.toString(StandardCharsets.ISO_8859_1);
        }

        public void sendFrame(int opcode, boolean fin, boolean masked, byte[] payload) throws IOException {
            byte[] mask = {7, 13, 21, 42};
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write((fin ? 0x80 : 0) | opcode);
            int maskBit = masked ? 0x80 : 0;
            if (payload.length < 126) {
                frame.write(maskBit | payload.length);
            } else if (payload.length < 65536) {
                frame.write(maskBit | 126);
                frame.write(payload.length >>> 8);
                frame.write(payload.length & 0xFF);
            } else {
                frame.write(maskBit | 127);
                for (int shift = 56; shift >= 0; shift -= 8) {
                    frame.write((int) ((long) payload.length >>> shift) & 0xFF);
                }
            }
            if (masked) {
                frame.writeBytes(mask);
            }
            for (int i = 0; i < payload.length; i++) {
                frame.write(masked ? payload[i] ^ mask[i % 4] : payload[i]);
            }
            out.write(frame.toByteArray());
            out.flush();
        }

        public void send(String text) throws IOException {
            sendFrame(0x1, true, true, text.getBytes(StandardCharsets.UTF_8));
        }

        public void sendJson(String... keyValues) throws IOException {
            JsonObject obj = new JsonObject();
            for (int i = 0; i < keyValues.length; i += 2) {
                obj.addProperty(keyValues[i], keyValues[i + 1]);
            }
            send(obj.toString());
        }

        public void sendChat(String text) throws IOException {
            sendJson("type", "message", "text", text);
        }

        /** One raw frame: {opcode, payload}. Returns null at end of stream. */
        public Object[] readFrame(int timeoutMs) throws IOException {
            socket.setSoTimeout(timeoutMs);
            int b0 = in.read();
            if (b0 == -1) {
                return null;
            }
            int length = in.readUnsignedByte() & 0x7F;
            if (length == 126) {
                length = in.readUnsignedShort();
            } else if (length == 127) {
                length = (int) in.readLong();
            }
            byte[] payload = new byte[length];
            in.readFully(payload);
            return new Object[] {b0 & 0x0F, payload};
        }

        /** Next text frame as JSON, or null if the server closed the connection. */
        public JsonObject read(int timeoutMs) throws IOException {
            while (true) {
                Object[] frame = readFrame(timeoutMs);
                if (frame == null || (int) frame[0] == 0x8) {
                    return null;
                }
                if ((int) frame[0] == 0x1) {
                    return JsonParser.parseString(new String((byte[]) frame[1], StandardCharsets.UTF_8)).getAsJsonObject();
                }
            }
        }

        public JsonObject read() throws IOException {
            return read(WAIT_MS);
        }

        /** Reads frames until a non-history one arrives (skips the opening history). */
        public JsonObject readSkippingHistory() throws IOException {
            JsonObject frame = read();
            while (frame != null && "history".equals(frame.get("type").getAsString())) {
                frame = read();
            }
            return frame;
        }

        /** True if nothing at all arrives for QUIET_MS. */
        public boolean isQuiet() throws IOException {
            try {
                read(QUIET_MS);
                return false;
            } catch (SocketTimeoutException e) {
                return true;
            }
        }

        /** True once the server has closed this connection (close frame or EOF). */
        public boolean isClosedByServer() throws IOException {
            try {
                return read() == null;
            } catch (SocketTimeoutException e) {
                return false;
            } catch (IOException e) {
                return true;                                         // reset
            }
        }

        @Override public void close() {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }
}