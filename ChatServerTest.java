import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end tests of the chat backend exactly as the frontend will use it:
 * a real ChatServer on a real port, a real WebSocket handshake, Supabase-token
 * auth, Chatroom, ClientHandler and Message persistence.
 *
 * Supabase Auth is replaced by a tiny local HTTP server that answers
 * GET /auth/v1/user the way Supabase does (200 + {"id":...} for a known token,
 * 401 otherwise). The database is TestSupport.FakeDb.
 */
public class ChatServerTest {

    private HttpServer fakeAuth;
    private ChatServer server;
    private final Map<String, String> tokenToUserId = new ConcurrentHashMap<>();
    private final Map<String, User> usersById = new ConcurrentHashMap<>();
    private final Map<String, Ride> ridesById = new ConcurrentHashMap<>();
    private final List<TestSupport.WsClient> clients = new ArrayList<>();

    private User alice;
    private User bob;
    private User outsider;
    private Ride ride;

    @BeforeEach
    void setUp() throws Exception {
        TestSupport.FakeDb.reset();

        fakeAuth = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        fakeAuth.createContext("/auth/v1/user", exchange -> {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            String token = header == null ? "" : header.replaceFirst("^Bearer ", "");
            String userId = tokenToUserId.get(token);
            byte[] body = (userId == null ? "{\"msg\":\"invalid JWT\"}" : "{\"id\":\"" + userId + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(userId == null ? 401 : 200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        fakeAuth.start();

        alice = addUser(TestSupport.loggedInUser("alice"), "alice-token");
        bob = addUser(TestSupport.loggedInUser("bob"), "bob-token");
        outsider = addUser(TestSupport.loggedInUser("outsider"), "outsider-token");

        ride = TestSupport.ride(alice, 4);
        ride.addRider(bob);
        ridesById.put(ride.getRideId(), ride);

        server = new ChatServer(0, "http://localhost:" + fakeAuth.getAddress().getPort(), "anon-key",
                usersById::get, ridesById::get);
        server.start();
    }

    @AfterEach
    void tearDown() {
        for (TestSupport.WsClient c : clients) {
            c.close();
        }
        server.stop();
        fakeAuth.stop(0);
    }

    private User addUser(User user, String token) {
        usersById.put(user.getUserID(), user);
        tokenToUserId.put(token, user.getUserID());
        return user;
    }

    private TestSupport.WsClient connect() throws IOException {
        TestSupport.WsClient c = TestSupport.WsClient.connect(server.getPort());
        clients.add(c);
        return c;
    }

    /** Connects, authenticates, and returns the server's first reply. */
    private JsonObject auth(TestSupport.WsClient c, String token, String rideId) throws IOException {
        c.sendJson("type", "auth", "token", token, "rideId", rideId);
        return c.read();
    }

    /** A fully joined client (ok + history consumed). */
    private TestSupport.WsClient join(String token) throws Exception {
        TestSupport.WsClient c = connect();
        JsonObject reply = auth(c, token, ride.getRideId());
        assertEquals("ok", reply.get("type").getAsString(), "join failed: " + reply);
        assertEquals("history", c.read().get("type").getAsString());
        return c;
    }

    // ---------- handshake and auth ----------

    @Test
    void handshakeReturns101WithTheRfcAcceptKey() throws Exception {
        TestSupport.WsClient c = new TestSupport.WsClient(new Socket("localhost", server.getPort()));
        clients.add(c);
        c.writeAscii("GET /chat HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n");
        String response = c.readHttpResponse();
        assertTrue(response.startsWith("HTTP/1.1 101"), response);
        // the example from RFC 6455 section 1.3
        assertTrue(response.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="), response);
    }

    @Test
    void plainHttpRequestIsRefusedWith400() throws Exception {
        TestSupport.WsClient c = new TestSupport.WsClient(new Socket("localhost", server.getPort()));
        clients.add(c);
        c.writeAscii("GET / HTTP/1.1\r\nHost: x\r\n\r\n");
        assertTrue(c.readHttpResponse().startsWith("HTTP/1.1 400"));
    }

    @Test
    void firstMessageMustBeAuth() throws Exception {
        TestSupport.WsClient c = connect();
        c.sendChat("hello?");
        JsonObject reply = c.read();
        assertEquals("error", reply.get("type").getAsString());
        assertTrue(c.isClosedByServer());
    }

    @Test
    void invalidTokenIsRejected() throws Exception {
        TestSupport.WsClient c = connect();
        JsonObject reply = auth(c, "forged-token", ride.getRideId());
        assertEquals("error", reply.get("type").getAsString());
        assertEquals("Not logged in.", reply.get("reason").getAsString());
        assertTrue(c.isClosedByServer());
    }

    @Test
    void missingTokenIsRejected() throws Exception {
        TestSupport.WsClient c = connect();
        c.sendJson("type", "auth", "rideId", ride.getRideId());
        assertEquals("error", c.read().get("type").getAsString());
    }

    @Test
    void unknownRideIsRejected() throws Exception {
        TestSupport.WsClient c = connect();
        JsonObject reply = auth(c, "alice-token", "no-such-ride");
        assertEquals("error", reply.get("type").getAsString());
        assertEquals("This ride has no chat.", reply.get("reason").getAsString());
    }

    @Test
    void nonMemberIsRejected() throws Exception {
        TestSupport.WsClient c = connect();
        JsonObject reply = auth(c, "outsider-token", ride.getRideId());
        assertEquals("error", reply.get("type").getAsString());
        assertEquals("Chat access denied.", reply.get("reason").getAsString());
        assertTrue(c.isClosedByServer());
        assertEquals(0, server.getHandlerCount());
    }

    @Test
    void sameUserCannotConnectTwiceToOneRoom() throws Exception {
        join("alice-token");
        TestSupport.WsClient second = connect();
        JsonObject reply = auth(second, "alice-token", ride.getRideId());
        assertEquals("error", reply.get("type").getAsString());
        assertEquals("User is already connected.", reply.get("reason").getAsString());
    }

    @Test
    void malformedAuthJsonClosesTheConnection() throws Exception {
        TestSupport.WsClient c = connect();
        c.send("{not json");
        assertTrue(c.isClosedByServer());
    }

    // ---------- chatting ----------

    @Test
    void membersChatEndToEnd() throws Exception {
        TestSupport.WsClient a = join("alice-token");
        TestSupport.WsClient b = join("bob-token");
        TestSupport.waitUntil(() -> server.getHandlerCount() == 2);

        a.sendChat("leaving in 10");
        JsonObject atBob = b.read();
        assertEquals("message", atBob.get("type").getAsString());
        assertEquals("leaving in 10", atBob.get("text").getAsString());
        assertEquals(alice.getUserID(), atBob.get("senderId").getAsString());
        assertTrue(TestSupport.FakeDb.messageSaved(atBob.get("messageId").getAsString()));

        b.sendChat("omw");
        assertEquals("omw", a.read().get("text").getAsString());
        assertTrue(a.isQuiet() && b.isQuiet(), "nobody receives their own message");
    }

    @Test
    void historySurvivesAServerRestart() throws Exception {
        TestSupport.FakeDb.addUser(alice);                     // history only shows senders that still exist
        TestSupport.FakeDb.addUser(bob);
        TestSupport.WsClient a = join("alice-token");
        TestSupport.WsClient b = join("bob-token");
        a.sendChat("before restart");
        b.read();

        server.stop();
        server = new ChatServer(0, "http://localhost:" + fakeAuth.getAddress().getPort(), "anon-key",
                usersById::get, ridesById::get);
        server.start();

        TestSupport.WsClient c = connect();
        assertEquals("ok", auth(c, "bob-token", ride.getRideId()).get("type").getAsString());
        JsonObject history = c.read();
        assertEquals(1, history.getAsJsonArray("messages").size());
        assertEquals("before restart",
                history.getAsJsonArray("messages").get(0).getAsJsonObject().get("text").getAsString());
    }

    @Test
    void clientDisconnectIsCleanedUpAndServerKeepsRunning() throws Exception {
        TestSupport.WsClient a = join("alice-token");
        TestSupport.WsClient b = join("bob-token");
        TestSupport.waitUntil(() -> server.getHandlerCount() == 2);

        b.close();
        TestSupport.waitUntil(() -> server.getHandlerCount() == 1);
        assertEquals(1, server.getHandlerCount());
        assertEquals(1, server.getRoom(ride.getRideId()).getConnectedClientCount());
        assertTrue(server.isRunning());

        // bob can come back
        TestSupport.WsClient b2 = join("bob-token");
        a.sendChat("welcome back");
        assertEquals("welcome back", b2.read().get("text").getAsString());
    }

    @Test
    void closingTheRoomDisconnectsEveryone() throws Exception {
        TestSupport.WsClient a = join("alice-token");
        TestSupport.WsClient b = join("bob-token");
        TestSupport.waitUntil(() -> server.getHandlerCount() == 2);

        server.closeRoom(ride);
        assertTrue(a.isClosedByServer());
        assertTrue(b.isClosedByServer());
        TestSupport.waitUntil(() -> server.getHandlerCount() == 0);
        assertEquals(0, server.getHandlerCount());
        assertNull(server.getRoom(ride.getRideId()));
    }

    @Test
    void cancelledRideHasNoChat() throws Exception {
        ride.cancelRide();
        assertThrows(IllegalStateException.class, () -> server.getOrCreateRoom(ride));
        TestSupport.WsClient c = connect();
        assertEquals("error", auth(c, "alice-token", ride.getRideId()).get("type").getAsString());
    }

    @Test
    void leavingTheRideRevokesChatAccess() throws Exception {
        TestSupport.WsClient a = join("alice-token");
        TestSupport.WsClient b = join("bob-token");
        TestSupport.waitUntil(() -> server.getHandlerCount() == 2);

        ride.leaveRide(bob);
        server.getRoom(ride.getRideId()).removeUnauthorizedClients();
        assertTrue(b.isClosedByServer());

        a.sendChat("bob left");
        assertTrue(a.isQuiet());
        TestSupport.WsClient again = connect();
        assertEquals("error", auth(again, "bob-token", ride.getRideId()).get("type").getAsString());
    }

    @Test
    void stopDisconnectsEveryoneAndRefusesNewConnections() throws Exception {
        TestSupport.WsClient a = join("alice-token");
        int port = server.getPort();
        server.stop();
        assertFalse(server.isRunning());
        assertTrue(a.isClosedByServer());
        assertThrows(IOException.class, () -> TestSupport.WsClient.connect(port));
        server.stop();                                        // safe to call again
    }

    @Test
    void startTwiceIsRejected() {
        assertThrows(IllegalStateException.class, () -> server.start());
    }

    @Test
    void getOrCreateRoomReturnsOneRoomPerRide() {
        Chatroom first = server.getOrCreateRoom(ride);
        assertSame(first, server.getOrCreateRoom(ride));
        assertEquals(1, server.getRoomCount());
    }

    @Test
    void broadcastNeedsAnOpenRoom() {
        Message msg = Message.create(ride.getRideId(), alice, "hi");
        assertThrows(IllegalStateException.class, () -> server.broadcast(msg));
        assertThrows(NullPointerException.class, () -> server.broadcast(null));
    }

    @Test
    void serverSideBroadcastReachesConnectedMembers() throws Exception {
        TestSupport.WsClient b = join("bob-token");
        TestSupport.waitUntil(() -> server.getHandlerCount() == 1);
        server.broadcast(Message.create(ride.getRideId(), alice, "from the server"));
        assertEquals("from the server", b.read().get("text").getAsString());
    }

    // ---------- integration with the real login flow ----------

    /**
     * In production ChatServer gets its users from the database (User.findByID),
     * and a User loaded that way starts logged out. Chatroom.canAccess() requires
     * isLoggedIn(), so a real student with a valid Supabase token is refused.
     * This test registers a real account and wires findUserById the way
     * production would, and expects that student to be able to chat.
     */
    @Test
    void studentLoadedFromTheDatabaseWithAValidTokenCanChat() throws Exception {
        User registered = User.register("dbstudent", "dbstudent@usc.edu", "password123");
        User creatorCopy = User.findByID(registered.getUserID());
        TestSupport.setLoggedIn(creatorCopy, true);              // the creator made the ride in their session
        Ride dbRide = TestSupport.ride(creatorCopy, 3);
        ridesById.put(dbRide.getRideId(), dbRide);
        tokenToUserId.put("db-token", registered.getUserID());

        server.stop();
        server = new ChatServer(0, "http://localhost:" + fakeAuth.getAddress().getPort(), "anon-key",
                id -> {
                    try {
                        return User.findByID(id);               // what production would do
                    } catch (java.sql.SQLException e) {
                        return null;
                    }
                },
                ridesById::get);
        server.start();

        TestSupport.WsClient c = connect();
        JsonObject reply = auth(c, "db-token", dbRide.getRideId());
        assertEquals("ok", reply.get("type").getAsString(),
                "a student with a valid Supabase token was refused: " + reply);
    }
}
