import java.util.List;
import java.util.UUID;

/**
 * Checks Message.java on its own and against the Supabase database.
 * Run it after setting the three SUPABASE_DB_* environment variables and running
 * messages_table.sql in Supabase. Like UserTest, it uses the "testuser" account
 * (and creates it if it doesn't exist yet).
 */
public class MessageTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("1. Checking environment variables...");
        String url = System.getenv("SUPABASE_DB_URL");
        if (url == null || url.isBlank()) {
            System.out.println("   SUPABASE_DB_URL is not set. Set it (and the other SUPABASE_* variables) and run again.");
            return;
        }

        System.out.println("2. Getting the test user...");
        User sender = User.findByEmail("testuser@usc.edu");
        if (sender == null) {
            System.out.println("   No testuser@usc.edu account yet. Run UserTest first to create and verify it.");
            return;
        }
        System.out.println("   Using " + sender.getUsername());

        System.out.println("3. Creating messages...");
        String rideId = UUID.randomUUID().toString();
        Message m = Message.create(rideId, sender, "Meet at the Tommy Trojan statue");
        check("message has an id", m.getMessageId() != null);
        check("sender is kept", sender.equals(m.getSender()));
        check("text is kept", m.getText().equals("Meet at the Tommy Trojan statue"));
        check("ride id is kept", m.getRideId().equals(rideId));
        check("timestamp is set", m.getTimestamp() != null);
        check("two messages get different ids",
                !m.getMessageId().equals(Message.create(rideId, sender, "hi").getMessageId()));

        System.out.println("4. Rejecting bad messages...");
        final User s = sender;
        checkThrows("empty text is rejected", () -> Message.create(rideId, s, ""));
        checkThrows("blank text is rejected", () -> Message.create(rideId, s, "   "));
        checkThrows("text over 1000 characters is rejected",
                () -> Message.create(rideId, s, "a".repeat(Message.MAX_TEXT_LENGTH + 1)));
        checkThrows("missing sender is rejected", () -> Message.create(rideId, null, "hi"));
        checkThrows("missing ride is rejected", () -> Message.create(null, s, "hi"));

        System.out.println("5. Saving to Supabase and loading back...");
        Message second = Message.create(rideId, sender, "I'm 5 minutes away");
        m.save();
        second.save();
        m.save(); // saving twice must not create a duplicate
        List<Message> history = Message.loadForRide(rideId);
        check("both messages come back, no duplicate", history.size() == 2);
        if (history.size() == 2) {
            Message first = history.get(0);
            check("oldest message is first", first.equals(m));
            check("text survives the database", first.getText().equals(m.getText()));
            check("sender survives the database", sender.equals(first.getSender()));
            check("timestamp survives the database", first.getTimestamp().equals(m.getTimestamp()));
        }

        System.out.println("6. Keeping chats separate...");
        List<Message> otherRide = Message.loadForRide(UUID.randomUUID().toString());
        check("another ride's chat doesn't see these messages", otherRide.isEmpty());

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed == 0) {
            System.out.println("All good! Refresh the messages table in Supabase to see the 2 rows.");
        }
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("   PASS " + name);
        } else {
            failed++;
            System.out.println("   FAIL " + name);
        }
    }

    private static void checkThrows(String name, Runnable action) {
        try {
            action.run();
            check(name, false);
        } catch (IllegalArgumentException expected) {
            check(name, true);
        }
    }
}