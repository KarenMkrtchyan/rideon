import static org.junit.jupiter.api.Assertions.*;

import java.net.Socket;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Chatroom rules: who may join, what may be sent, history, cleanup. */
public class ChatroomTest {

    private ChatServer server;
    private User alice;
    private User bob;
    private User outsider;
    private Ride ride;
    private Chatroom room;
    private final List<Socket> sockets = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        TestSupport.FakeDb.reset();
        server = new ChatServer(0, "http://localhost", "key", id -> null, id -> null);
        alice = TestSupport.loggedInUser("alice");
        bob = TestSupport.loggedInUser("bob");
        outsider = TestSupport.loggedInUser("outsider");
        ride = TestSupport.ride(alice, 3);
        ride.addRider(bob);
        room = new Chatroom(ride);
    }

    @AfterEach
    void tearDown() throws Exception {
        room.closeRoom();
        for (Socket s : sockets) {
            s.close();
        }
    }

    private ClientHandler handler(User user) throws Exception {
        Socket[] pair = TestSupport.socketPair();
        sockets.add(pair[0]);
        sockets.add(pair[1]);
        return new ClientHandler(pair[1], user, room, server);
    }

    private static void saveRow(String rideId, User sender, String text, Instant at) {
        Map<String, Object> row = new HashMap<>();
        row.put("message_id", UUID.randomUUID().toString());
        row.put("ride_id", rideId);
        row.put("sender_id", sender.getUserID());
        row.put("text", text);
        row.put("sent_at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC));
        TestSupport.FakeDb.messages.add(row);
    }

    // ---------- access ----------

    @Test
    void onlyLoggedInMembersCanAccess() {
        assertTrue(room.canAccess(alice));
        assertTrue(room.canAccess(bob));
        assertFalse(room.canAccess(outsider));
        assertFalse(room.canAccess(null));
        TestSupport.setLoggedIn(bob, false);
        assertFalse(room.canAccess(bob), "logged-out members are refused");
    }

    @Test
    void nobodyCanAccessACancelledRideOrAClosedRoom() {
        ride.cancelRide();
        assertFalse(room.canAccess(alice));
        Chatroom other = new Chatroom(TestSupport.ride(bob, 2));
        other.closeRoom();
        assertFalse(other.canAccess(bob));
    }

    @Test
    void addClientEnforcesMembershipDuplicatesAndRoom() throws Exception {
        room.addClient(handler(alice));
        assertEquals(1, room.getConnectedClientCount());
        assertThrows(SecurityException.class, () -> room.addClient(handler(outsider)));
        assertThrows(IllegalStateException.class, () -> room.addClient(handler(alice)), "same user twice");
        assertThrows(IllegalArgumentException.class, () -> room.addClient(null));

        Chatroom otherRoom = new Chatroom(TestSupport.ride(alice, 2));
        Socket[] pair = TestSupport.socketPair();
        sockets.add(pair[0]);
        sockets.add(pair[1]);
        ClientHandler wrongRoom = new ClientHandler(pair[1], alice, otherRoom, server);
        assertThrows(IllegalArgumentException.class, () -> room.addClient(wrongRoom));
        otherRoom.closeRoom();
    }

    @Test
    void addingTheSameHandlerTwiceIsANoOp() throws Exception {
        ClientHandler h = handler(alice);
        room.addClient(h);
        room.addClient(h);
        assertEquals(1, room.getConnectedClientCount());
    }

    @Test
    void closedRoomRefusesClientsAndMessages() throws Exception {
        room.closeRoom();
        assertTrue(room.isClosed());
        assertThrows(IllegalStateException.class, () -> room.addClient(handler(alice)));
        assertThrows(IllegalStateException.class,
                () -> room.sendMessage(Message.create(ride.getRideId(), alice, "hi")));
        assertTrue(room.awaitTermination(1, TimeUnit.SECONDS));
        assertTrue(room.isThreadManagerTerminated());
        room.closeRoom();                                       // safe twice
    }

    // ---------- sending ----------

    @Test
    void sendMessageValidatesRideSenderAndNull() {
        assertThrows(IllegalArgumentException.class, () -> room.sendMessage(null));
        assertThrows(IllegalArgumentException.class,
                () -> room.sendMessage(Message.create(UUID.randomUUID().toString(), alice, "wrong ride")));
        assertThrows(SecurityException.class,
                () -> room.sendMessage(Message.create(ride.getRideId(), outsider, "let me in")));
    }

    @Test
    void sentMessagesAreSavedAndAddedToHistoryExactlyOnce() throws Exception {
        Message msg = Message.create(ride.getRideId(), alice, "hello");
        room.sendMessage(msg);
        room.sendMessage(msg);                                  // duplicate id is ignored
        TestSupport.waitUntil(() -> room.getMessageCount() == 1);
        Thread.sleep(100);
        assertEquals(1, room.getMessageCount());
        assertEquals(List.of(msg), room.loadMessages());
        assertTrue(TestSupport.FakeDb.messageSaved(msg.getMessageId()));
    }

    @Test
    void clientCannotSendAsSomeoneElse() throws Exception {
        ClientHandler aliceClient = handler(alice);
        room.addClient(aliceClient);
        Message pretendingToBeBob = Message.create(ride.getRideId(), bob, "it's bob");
        assertThrows(SecurityException.class, () -> room.sendMessage(aliceClient, pretendingToBeBob));
    }

    @Test
    void clientNotInTheRoomCannotSend() throws Exception {
        ClientHandler notAdded = handler(alice);
        assertThrows(SecurityException.class,
                () -> room.sendMessage(notAdded, Message.create(ride.getRideId(), alice, "hi")));
    }

    // ---------- history ----------

    @Test
    void historyIsLoadedFromTheDatabaseOldestFirst() throws Exception {
        // FakeDb resolves senders with User.findByID, so register real (fake-DB) accounts
        User a = User.register("histA", "hista@usc.edu", "password123");
        User b = User.register("histB", "histb@usc.edu", "password123");
        Ride r = TestSupport.ride(a, 3);
        r.addRider(b);
        Instant now = Instant.now();
        saveRow(r.getRideId(), b, "second", now);
        saveRow(r.getRideId(), a, "first", now.minusSeconds(60));
        saveRow(UUID.randomUUID().toString(), a, "other ride", now);

        Chatroom restored = new Chatroom(r);
        List<Message> history = restored.loadMessages();
        assertEquals(2, history.size());
        assertEquals("first", history.get(0).getText());
        assertEquals("second", history.get(1).getText());
        restored.closeRoom();
    }

    @Test
    void historyIsOnlyForMembers() {
        assertThrows(SecurityException.class, () -> room.loadMessages(outsider));
        assertNotNull(room.loadMessages(bob));
    }

    // ---------- cleanup ----------

    @Test
    void leavingTheRideAndCleaningUpDisconnectsThatMember() throws Exception {
        ClientHandler a = handler(alice);
        ClientHandler b = handler(bob);
        room.addClient(a);
        room.addClient(b);
        ride.leaveRide(bob);
        room.removeUnauthorizedClients();
        assertEquals(1, room.getConnectedClientCount());
    }

    @Test
    void removeUserDisconnectsOnlyThatUser() throws Exception {
        room.addClient(handler(alice));
        room.addClient(handler(bob));
        room.removeUser(bob);
        room.removeUser(null);
        assertEquals(1, room.getConnectedClientCount());
    }

    @Test
    void closeRoomDisconnectsEveryone() throws Exception {
        room.addClient(handler(alice));
        room.addClient(handler(bob));
        room.closeRoom();
        assertEquals(0, room.getConnectedClientCount());
    }
}
