import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for ClientHandler with the real User, Ride, Chatroom, Message and
 * WebSocketConnection classes over real loopback sockets. No Supabase needed:
 * Message talks to an in-memory fake JDBC driver (registered below), and the
 * test users are built in memory with reflection, like RideTest does.
 *
 * Message reads SUPABASE_DB_URL from the environment, so run with it pointing
 * at the fake driver:
 *
 *   SUPABASE_DB_URL=jdbc:fake:chat java -jar junit-platform-console-standalone.jar \
 *       -cp "<compiled classes>:gson-2.11.0.jar" --select-class ClientHandlerTest
 */
public class ClientHandlerTest {

    private static final int WAIT_MS = 3000;
    private static final int QUIET_MS = 300;

    // ---------- fake database ----------

    /** ids of every message the fake database "saved" */
    private static final List<String> savedMessageIds = Collections.synchronizedList(new ArrayList<>());

    /** Accepts jdbc:fake: URLs. Saves are recorded and every query returns no rows. */
    private static class FakeDriver implements Driver {
        @Override public Connection connect(String url, Properties info) {
            if (!acceptsURL(url)) {
                return null;
            }
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement")) {
                            return statement((String) args[0]);
                        }
                        return defaultValue(method.getReturnType());
                    });
        }

        private static PreparedStatement statement(String sql) {
            Map<Integer, Object> params = new ConcurrentHashMap<>();
            return (PreparedStatement) Proxy.newProxyInstance(FakeDriver.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "setString":
                            case "setObject":
                                params.put((Integer) args[0], args[1]);
                                return null;
                            case "executeUpdate":
                                if (sql.startsWith("insert")) {
                                    savedMessageIds.add((String) params.get(1));
                                }
                                return 1;
                            case "executeQuery":
                                return emptyResultSet();
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private static ResultSet emptyResultSet() {
            return (ResultSet) Proxy.newProxyInstance(FakeDriver.class.getClassLoader(),
                    new Class<?>[] {ResultSet.class}, (proxy, method, args) -> defaultValue(method.getReturnType()));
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

    // ---------- test client (the "browser" side of a connection) ----------

    /** Speaks just enough WebSocket to talk to ClientHandler: masked text out, plain frames in. */
    private static class TestClient implements AutoCloseable {
        final Socket socket;
        private final DataInputStream in;
        private final OutputStream out;

        TestClient(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new DataInputStream(socket.getInputStream());
            this.out = socket.getOutputStream();
        }

        void send(String text) throws IOException {
            byte[] payload = text.getBytes(StandardCharsets.UTF_8);
            byte[] mask = {1, 2, 3, 4};
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write(0x81);                              // FIN + text
            if (payload.length < 126) {
                frame.write(0x80 | payload.length);
            } else {
                frame.write(0x80 | 126);
                frame.write(payload.length >>> 8);
                frame.write(payload.length & 0xFF);
            }
            frame.writeBytes(mask);
            for (int i = 0; i < payload.length; i++) {
                frame.write(payload[i] ^ mask[i % 4]);
            }
            out.write(frame.toByteArray());
            out.flush();
        }

        void sendChat(String text) throws IOException {
            JsonObject obj = new JsonObject();
            obj.addProperty("type", "message");
            obj.addProperty("text", text);
            send(obj.toString());
        }

        /** Next text frame as JSON, or null if the server closed the connection. */
        JsonObject read(int timeoutMs) throws IOException {
            socket.setSoTimeout(timeoutMs);
            while (true) {
                int b0 = in.read();
                if (b0 == -1) {
                    return null;
                }
                int opcode = b0 & 0x0F;
                int length = in.readUnsignedByte() & 0x7F;
                if (length == 126) {
                    length = in.readUnsignedShort();
                }
                byte[] payload = new byte[length];
                in.readFully(payload);
                if (opcode == 0x8) {
                    return null;                            // close frame
                }
                if (opcode == 0x1) {
                    return JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
                }
            }
        }

        JsonObject read() throws IOException {
            return read(WAIT_MS);
        }

        /** True if nothing arrives for QUIET_MS. */
        boolean isQuiet() throws IOException {
            try {
                read(QUIET_MS);
                return false;                               // a frame (or a close) arrived
            } catch (SocketTimeoutException e) {
                return true;
            }
        }

        @Override public void close() {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    // ---------- fixtures ----------

    private ServerSocket listener;
    private ChatServer server;
    private Ride ride;
    private Chatroom room;
    private User alice;
    private User bob;
    private User carol;
    private User outsider;
    private final List<ClientHandler> handlers = new ArrayList<>();
    private final List<TestClient> clients = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();

    @BeforeAll
    static void registerFakeDriver() throws Exception {
        assertNotNull(System.getenv("SUPABASE_DB_URL"),
                "Set SUPABASE_DB_URL=jdbc:fake:chat to run this test (see the class comment).");
        assertTrue(System.getenv("SUPABASE_DB_URL").startsWith("jdbc:fake:"),
                "SUPABASE_DB_URL must be jdbc:fake:... so the test never touches the real database.");
        DriverManager.registerDriver(new FakeDriver());
    }

    @BeforeEach
    void setUp() throws Exception {
        savedMessageIds.clear();
        listener = new ServerSocket(0);
        server = new ChatServer(0, "http://localhost", "key", id -> null, id -> null);

        alice = makeUser("alice");
        bob = makeUser("bob");
        carol = makeUser("carol");
        outsider = makeUser("outsider");

        ride = Ride.createRide(alice, new Coordinate(34.0224, -118.2851), new Coordinate(33.9416, -118.4085),
                LocalDateTime.now().plusDays(1), 6);
        ride.addRider(bob);
        ride.addRider(carol);
        room = new Chatroom(ride);
    }

    @AfterEach
    void tearDown() throws Exception {
        room.closeRoom();
        for (TestClient c : clients) {
            c.close();
        }
        for (Thread t : threads) {
            t.join(WAIT_MS);
        }
        listener.close();
    }

    /** Connects a student: socket pair, handler added to the room, handler.run() on its own thread. */
    private TestClient connect(User user) throws Exception {
        TestClient client = new TestClient(new Socket("localhost", listener.getLocalPort()));
        clients.add(client);
        Socket serverSide = listener.accept();
        ClientHandler handler = new ClientHandler(serverSide, user, room, server);
        handlers.add(handler);
        room.addClient(handler);
        Thread thread = new Thread(handler::run, "handler-" + user.getUsername());
        threads.add(thread);
        thread.start();
        return client;
    }

    private ClientHandler handlerOf(User user) {
        return handlers.stream().filter(h -> h.getUser().equals(user)).findFirst().orElseThrow();
    }

    /** Connects and consumes the opening history frame. */
    private TestClient connectAndOpen(User user) throws Exception {
        TestClient client = connect(user);
        JsonObject history = client.read();
        assertEquals("history", history.get("type").getAsString());
        return client;
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }

    // ---------- tests ----------

    @Test
    void sendsEmptyHistoryWhenChatOpens() throws Exception {
        TestClient client = connect(alice);
        JsonObject history = client.read();
        assertEquals("history", history.get("type").getAsString());
        assertEquals(0, history.getAsJsonArray("messages").size());
        waitUntil(() -> handlerOf(alice).isRunning());
        assertTrue(handlerOf(alice).isRunning());
    }

    @Test
    void messageIsBroadcastToOtherMembersButNotEchoedToSender() throws Exception {
        TestClient a = connectAndOpen(alice);
        TestClient b = connectAndOpen(bob);
        waitUntil(() -> handlerOf(bob).isRunning());

        a.sendChat("meet at the fountain");

        JsonObject received = b.read();
        assertEquals("message", received.get("type").getAsString());
        assertEquals("meet at the fountain", received.get("text").getAsString());
        assertEquals(alice.getUserID(), received.get("senderId").getAsString());
        assertEquals("alice", received.get("senderName").getAsString());
        assertEquals(ride.getRideId(), received.get("rideId").getAsString());
        assertTrue(a.isQuiet(), "sender should not get its own message back");
    }

    @Test
    void messageIsPersisted() throws Exception {
        TestClient a = connectAndOpen(alice);
        TestClient b = connectAndOpen(bob);
        waitUntil(() -> handlerOf(bob).isRunning());
        a.sendChat("saved?");
        JsonObject received = b.read();
        assertTrue(savedMessageIds.contains(received.get("messageId").getAsString()));
    }

    @Test
    void lateJoinerReceivesHistory() throws Exception {
        TestClient a = connectAndOpen(alice);
        TestClient b = connectAndOpen(bob);
        waitUntil(() -> handlerOf(bob).isRunning());
        a.sendChat("first");
        b.read();                                   // wait until it has gone through the chatroom

        TestClient c = connect(carol);
        JsonObject history = c.read();
        assertEquals("history", history.get("type").getAsString());
        assertEquals(1, history.getAsJsonArray("messages").size());
        assertEquals("first", history.getAsJsonArray("messages").get(0).getAsJsonObject().get("text").getAsString());
    }

    @Test
    void senderIsTheAuthenticatedUserNotWhatTheClientClaims() throws Exception {
        TestClient a = connectAndOpen(alice);
        TestClient b = connectAndOpen(bob);
        waitUntil(() -> handlerOf(bob).isRunning());

        JsonObject spoof = new JsonObject();
        spoof.addProperty("type", "message");
        spoof.addProperty("text", "I am carol");
        spoof.addProperty("senderId", carol.getUserID());
        spoof.addProperty("rideId", "some-other-ride");
        a.send(spoof.toString());

        JsonObject received = b.read();
        assertEquals(alice.getUserID(), received.get("senderId").getAsString());
        assertEquals(ride.getRideId(), received.get("rideId").getAsString());
    }

    @Test
    void malformedAndInvalidInputGetErrorsAndKeepTheConnectionOpen() throws Exception {
        TestClient a = connectAndOpen(alice);
        TestClient b = connectAndOpen(bob);
        waitUntil(() -> handlerOf(bob).isRunning());

        a.send("this is not json");
        assertEquals("error", a.read().get("type").getAsString());

        a.send("{\"type\":\"banana\"}");
        assertEquals("error", a.read().get("type").getAsString());

        a.sendChat("   ");
        JsonObject blank = a.read();
        assertEquals("error", blank.get("type").getAsString());
        assertTrue(blank.get("reason").getAsString().contains("empty"));

        a.sendChat("x".repeat(Message.MAX_TEXT_LENGTH + 1));
        assertEquals("error", a.read().get("type").getAsString());

        // still connected and still able to chat
        a.sendChat("still here");
        assertEquals("still here", b.read().get("text").getAsString());
    }

    @Test
    void nonMemberIsRefusedAndDisconnected() throws Exception {
        TestClient client = new TestClient(new Socket("localhost", listener.getLocalPort()));
        clients.add(client);
        ClientHandler handler = new ClientHandler(listener.accept(), outsider, room, server);
        Thread thread = new Thread(handler::run);
        threads.add(thread);
        thread.start();

        JsonObject error = client.read();
        assertEquals("error", error.get("type").getAsString());
        assertNull(client.read(), "connection should be closed after the refusal");
        waitUntil(() -> !handler.isRunning());
        assertFalse(handler.isRunning());
    }

    @Test
    void clientDisconnectEndsOnlyThatHandler() throws Exception {
        TestClient a = connectAndOpen(alice);
        TestClient b = connectAndOpen(bob);
        waitUntil(() -> handlerOf(alice).isRunning() && handlerOf(bob).isRunning());
        assertEquals(2, room.getConnectedClientCount());

        b.close();

        waitUntil(() -> !handlerOf(bob).isRunning() && room.getConnectedClientCount() == 1);
        assertFalse(handlerOf(bob).isRunning());
        assertEquals(1, room.getConnectedClientCount());
        assertTrue(handlerOf(alice).isRunning());
        assertTrue(a.isQuiet());                    // alice's connection is still healthy
    }

    @Test
    void leavingTheCarpoolClosesTheSocketAndStopsTheThread() throws Exception {
        TestClient a = connectAndOpen(alice);
        TestClient b = connectAndOpen(bob);
        waitUntil(() -> handlerOf(bob).isRunning());

        ride.leaveRide(bob);
        room.removeUser(bob);

        assertNull(b.read(), "bob's socket should be closed");
        waitUntil(() -> !threads.get(1).isAlive());
        assertFalse(threads.get(1).isAlive());
        assertFalse(handlerOf(bob).isRunning());
        assertEquals(1, room.getConnectedClientCount());

        a.sendChat("bob can't see this");           // alice keeps working
        assertTrue(a.isQuiet());
    }

    @Test
    void closeIsSafeToCallMoreThanOnce() throws Exception {
        connectAndOpen(alice);
        waitUntil(() -> handlerOf(alice).isRunning());
        ClientHandler handler = handlerOf(alice);
        handler.close();
        assertDoesNotThrow(handler::close);
        assertFalse(handler.isRunning());
        assertEquals(0, room.getConnectedClientCount());
    }

    @Test
    void sendMessagesDoesNothingBeforeTheHandlerIsRunning() throws Exception {
        Socket serverSide;
        TestClient client = new TestClient(new Socket("localhost", listener.getLocalPort()));
        clients.add(client);
        serverSide = listener.accept();
        ClientHandler handler = new ClientHandler(serverSide, bob, room, server);   // never run()

        assertFalse(handler.isRunning());
        assertDoesNotThrow(() -> handler.sendMessages(Message.create(ride.getRideId(), alice, "hello")));
        assertTrue(client.isQuiet());
        assertThrows(IllegalArgumentException.class, () -> handler.sendMessages(null));
        handler.close();
    }

    @Test
    void constructorRejectsMissingArguments() throws Exception {
        Socket socket = new Socket("localhost", listener.getLocalPort());
        listener.accept().close();
        socket.close();
        assertThrows(IllegalArgumentException.class, () -> new ClientHandler(null, alice, room, server));
        assertThrows(IllegalArgumentException.class, () -> new ClientHandler(socket, null, room, server));
        assertThrows(IllegalArgumentException.class, () -> new ClientHandler(socket, alice, null, server));
        assertThrows(IllegalArgumentException.class, () -> new ClientHandler(socket, alice, room, null));
    }

    @Test
    void manyUsersChattingAtOnceAllMessagesArriveExactlyOnce() throws Exception {
        TestClient a = connectAndOpen(alice);
        TestClient b = connectAndOpen(bob);
        TestClient c = connectAndOpen(carol);
        waitUntil(() -> handlerOf(alice).isRunning() && handlerOf(bob).isRunning() && handlerOf(carol).isRunning());

        int perUser = 20;
        List<Thread> senders = new ArrayList<>();
        for (TestClient client : List.of(a, b, c)) {
            Thread t = new Thread(() -> {
                try {
                    for (int i = 0; i < perUser; i++) {
                        client.sendChat("msg " + UUID.randomUUID());
                    }
                } catch (IOException e) {
                    fail(e);
                }
            });
            senders.add(t);
            t.start();
        }
        for (Thread t : senders) {
            t.join();
        }

        // each user hears the other two users' messages, and nothing else
        for (TestClient client : List.of(a, b, c)) {
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 2 * perUser; i++) {
                ids.add(client.read().get("messageId").getAsString());
            }
            assertEquals(2 * perUser, ids.stream().distinct().count());
            assertTrue(client.isQuiet());
        }
        assertEquals(3 * perUser, savedMessageIds.size());
    }

    // ---------- helpers ----------

    /** Builds a logged-in User in memory (the constructor is private, so reflection is used). */
    private static User makeUser(String name) throws Exception {
        Constructor<User> ctor = User.class.getDeclaredConstructor(
                String.class, String.class, String.class, String.class, String.class, int.class, long.class);
        ctor.setAccessible(true);
        User user = ctor.newInstance(UUID.randomUUID().toString(), name, name + "@usc.edu", "unused", "unused", 0, 0L);
        Field f = User.class.getDeclaredField("isLoggedIn");
        f.setAccessible(true);
        f.setBoolean(user, true);
        return user;
    }
}
