import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for ClientHandler with the real User, Ride, Chatroom, Message and
 * WebSocketConnection classes over real loopback sockets. No Supabase needed
 * (see TestSupport.FakeDb). Run with run-tests.sh.
 */
public class ClientHandlerTest {

    private static final int WAIT_MS = TestSupport.WAIT_MS;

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
    private final List<TestSupport.WsClient> clients = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        TestSupport.FakeDb.reset();
        listener = new ServerSocket(0);
        server = new ChatServer(0, "http://localhost", "key", id -> null, id -> null);

        alice = TestSupport.loggedInUser("alice");
        bob = TestSupport.loggedInUser("bob");
        carol = TestSupport.loggedInUser("carol");
        outsider = TestSupport.loggedInUser("outsider");

        ride = TestSupport.ride(alice, 6);
        ride.addRider(bob);
        ride.addRider(carol);
        room = new Chatroom(ride);
    }

    @AfterEach
    void tearDown() throws Exception {
        room.closeRoom();
        for (TestSupport.WsClient c : clients) {
            c.close();
        }
        for (Thread t : threads) {
            t.join(WAIT_MS);
        }
        listener.close();
    }

    /** Connects a student: socket pair, handler added to the room, handler.run() on its own thread. */
    private TestSupport.WsClient connect(User user) throws Exception {
        TestSupport.WsClient client = new TestSupport.WsClient(new Socket("localhost", listener.getLocalPort()));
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
    private TestSupport.WsClient connectAndOpen(User user) throws Exception {
        TestSupport.WsClient client = connect(user);
        JsonObject history = client.read();
        assertEquals("history", history.get("type").getAsString());
        return client;
    }

    // ---------- tests ----------

    @Test
    void sendsEmptyHistoryWhenChatOpens() throws Exception {
        TestSupport.WsClient client = connect(alice);
        JsonObject history = client.read();
        assertEquals("history", history.get("type").getAsString());
        assertEquals(0, history.getAsJsonArray("messages").size());
        TestSupport.waitUntil(() -> handlerOf(alice).isRunning());
        assertTrue(handlerOf(alice).isRunning());
    }

    @Test
    void messageIsBroadcastToOtherMembersButNotEchoedToSender() throws Exception {
        TestSupport.WsClient a = connectAndOpen(alice);
        TestSupport.WsClient b = connectAndOpen(bob);
        TestSupport.waitUntil(() -> handlerOf(bob).isRunning());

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
        TestSupport.WsClient a = connectAndOpen(alice);
        TestSupport.WsClient b = connectAndOpen(bob);
        TestSupport.waitUntil(() -> handlerOf(bob).isRunning());
        a.sendChat("saved?");
        JsonObject received = b.read();
        assertTrue(TestSupport.FakeDb.messageSaved(received.get("messageId").getAsString()));
    }

    @Test
    void lateJoinerReceivesHistory() throws Exception {
        TestSupport.WsClient a = connectAndOpen(alice);
        TestSupport.WsClient b = connectAndOpen(bob);
        TestSupport.waitUntil(() -> handlerOf(bob).isRunning());
        a.sendChat("first");
        b.read();                                   // wait until it has gone through the chatroom

        TestSupport.WsClient c = connect(carol);
        JsonObject history = c.read();
        assertEquals("history", history.get("type").getAsString());
        assertEquals(1, history.getAsJsonArray("messages").size());
        assertEquals("first", history.getAsJsonArray("messages").get(0).getAsJsonObject().get("text").getAsString());
    }

    @Test
    void senderIsTheAuthenticatedUserNotWhatTheClientClaims() throws Exception {
        TestSupport.WsClient a = connectAndOpen(alice);
        TestSupport.WsClient b = connectAndOpen(bob);
        TestSupport.waitUntil(() -> handlerOf(bob).isRunning());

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
        TestSupport.WsClient a = connectAndOpen(alice);
        TestSupport.WsClient b = connectAndOpen(bob);
        TestSupport.waitUntil(() -> handlerOf(bob).isRunning());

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
        TestSupport.WsClient client = new TestSupport.WsClient(new Socket("localhost", listener.getLocalPort()));
        clients.add(client);
        ClientHandler handler = new ClientHandler(listener.accept(), outsider, room, server);
        Thread thread = new Thread(handler::run);
        threads.add(thread);
        thread.start();

        JsonObject error = client.read();
        assertEquals("error", error.get("type").getAsString());
        assertNull(client.read(), "connection should be closed after the refusal");
        TestSupport.waitUntil(() -> !handler.isRunning());
        assertFalse(handler.isRunning());
    }

    @Test
    void clientDisconnectEndsOnlyThatHandler() throws Exception {
        TestSupport.WsClient a = connectAndOpen(alice);
        TestSupport.WsClient b = connectAndOpen(bob);
        TestSupport.waitUntil(() -> handlerOf(alice).isRunning() && handlerOf(bob).isRunning());
        assertEquals(2, room.getConnectedClientCount());

        b.close();

        TestSupport.waitUntil(() -> !handlerOf(bob).isRunning() && room.getConnectedClientCount() == 1);
        assertFalse(handlerOf(bob).isRunning());
        assertEquals(1, room.getConnectedClientCount());
        assertTrue(handlerOf(alice).isRunning());
        assertTrue(a.isQuiet());                    // alice's connection is still healthy
    }

    @Test
    void leavingTheCarpoolClosesTheSocketAndStopsTheThread() throws Exception {
        TestSupport.WsClient a = connectAndOpen(alice);
        TestSupport.WsClient b = connectAndOpen(bob);
        TestSupport.waitUntil(() -> handlerOf(bob).isRunning());

        ride.leaveRide(bob);
        room.removeUser(bob);

        assertNull(b.read(), "bob's socket should be closed");
        TestSupport.waitUntil(() -> !threads.get(1).isAlive());
        assertFalse(threads.get(1).isAlive());
        assertFalse(handlerOf(bob).isRunning());
        assertEquals(1, room.getConnectedClientCount());

        a.sendChat("bob can't see this");           // alice keeps working
        assertTrue(a.isQuiet());
    }

    @Test
    void closeIsSafeToCallMoreThanOnce() throws Exception {
        connectAndOpen(alice);
        TestSupport.waitUntil(() -> handlerOf(alice).isRunning());
        ClientHandler handler = handlerOf(alice);
        handler.close();
        assertDoesNotThrow(handler::close);
        assertFalse(handler.isRunning());
        assertEquals(0, room.getConnectedClientCount());
    }

    @Test
    void sendMessagesDoesNothingBeforeTheHandlerIsRunning() throws Exception {
        Socket serverSide;
        TestSupport.WsClient client = new TestSupport.WsClient(new Socket("localhost", listener.getLocalPort()));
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
        TestSupport.WsClient a = connectAndOpen(alice);
        TestSupport.WsClient b = connectAndOpen(bob);
        TestSupport.WsClient c = connectAndOpen(carol);
        TestSupport.waitUntil(() -> handlerOf(alice).isRunning() && handlerOf(bob).isRunning() && handlerOf(carol).isRunning());

        int perUser = 20;
        List<Thread> senders = new ArrayList<>();
        for (TestSupport.WsClient client : List.of(a, b, c)) {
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
        for (TestSupport.WsClient client : List.of(a, b, c)) {
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 2 * perUser; i++) {
                ids.add(client.read().get("messageId").getAsString());
            }
            assertEquals(2 * perUser, ids.stream().distinct().count());
            assertTrue(client.isQuiet());
        }
        assertEquals(3 * perUser, TestSupport.FakeDb.messages.size());
    }

}
