import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Message rules without the real database (MessageTest covers real Supabase).
 * Persistence goes through TestSupport.FakeDb.
 */
public class MessageUnitTest {

    private User alice;
    private final String rideId = UUID.randomUUID().toString();

    @BeforeEach
    void setUp() throws Exception {
        TestSupport.FakeDb.reset();
        alice = TestSupport.loggedInUser("alice");
    }

    @Test
    void createFillsIdTimestampAndFields() {
        Message m = Message.create(rideId, alice, "hi");
        assertNotNull(m.getMessageId());
        assertEquals(rideId, m.getRideId());
        assertEquals(alice, m.getSender());
        assertEquals("alice", m.getSenderName());
        assertEquals("hi", m.getText());
        assertEquals(m.getTimestamp(), m.getTimestamp().truncatedTo(ChronoUnit.MICROS), "Postgres precision");
        assertNotEquals(m.getMessageId(), Message.create(rideId, alice, "hi").getMessageId());
    }

    @Test
    void textMustBePresentAndAtMostTheLimit() {
        assertThrows(IllegalArgumentException.class, () -> Message.create(rideId, alice, null));
        assertThrows(IllegalArgumentException.class, () -> Message.create(rideId, alice, "   "));
        assertThrows(IllegalArgumentException.class,
                () -> Message.create(rideId, alice, "x".repeat(Message.MAX_TEXT_LENGTH + 1)));
        assertDoesNotThrow(() -> Message.create(rideId, alice, "x".repeat(Message.MAX_TEXT_LENGTH)));
    }

    @Test
    void requiredFieldsAreChecked() {
        Instant now = Instant.now();
        assertThrows(IllegalArgumentException.class, () -> new Message(null, rideId, alice, "t", now));
        assertThrows(IllegalArgumentException.class, () -> new Message("id", " ", alice, "t", now));
        assertThrows(IllegalArgumentException.class, () -> new Message("id", rideId, null, "t", now));
        assertThrows(IllegalArgumentException.class, () -> new Message("id", rideId, alice, "t", null));
    }

    @Test
    void isSentByComparesUsers() {
        Message m = Message.create(rideId, alice, "hi");
        assertTrue(m.isSentBy(alice));
        assertFalse(m.isSentBy(TestSupport.loggedInUser("bob")));
        assertFalse(m.isSentBy(null));
    }

    @Test
    void messagesSortOldestFirstThenById() {
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        Message late = new Message("b", rideId, alice, "late", t.plusSeconds(5));
        Message earlyB = new Message("b2", rideId, alice, "early b", t);
        Message earlyA = new Message("a2", rideId, alice, "early a", t);
        List<Message> list = new ArrayList<>(List.of(late, earlyB, earlyA));
        Collections.sort(list);
        assertEquals(List.of(earlyA, earlyB, late), list);
    }

    @Test
    void equalityIsById() {
        Instant now = Instant.now();
        assertEquals(new Message("same", rideId, alice, "one", now), new Message("same", rideId, alice, "two", now));
        assertEquals(new Message("same", rideId, alice, "one", now).hashCode(),
                new Message("same", rideId, alice, "two", now).hashCode());
    }

    @Test
    void saveAndLoadRoundTripPreservesEverything() throws Exception {
        User sender = TestSupport.register("roundtrip", "roundtrip@usc.edu", "password123");
        Message m = Message.create(rideId, sender, "round trip");
        m.save();
        m.save();                                               // retry doesn't duplicate
        List<Message> loaded = Message.loadForRide(rideId);
        assertEquals(1, loaded.size());
        Message back = loaded.get(0);
        assertEquals(m, back);
        assertEquals(m.getText(), back.getText());
        assertEquals(m.getTimestamp(), back.getTimestamp());
        assertEquals(sender.getUserID(), back.getSender().getUserID());
    }

    @Test
    void messagesFromDeletedAccountsAreSkipped() throws Exception {
        User ghost = TestSupport.loggedInUser("ghost");           // never saved to the users table
        Message.create(rideId, ghost, "boo").save();
        assertTrue(Message.loadForRide(rideId).isEmpty());
    }

    @Test
    void loadForRideNeedsARideId() {
        assertThrows(IllegalArgumentException.class, () -> Message.loadForRide(" "));
    }
}