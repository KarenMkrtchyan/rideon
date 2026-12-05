import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A single chat message sent in a carpool group's chatroom.
 *
 * <p>Design doc requirements this class enforces:
 * <ul>
 *   <li>Every message has a unique messageId.</li>
 *   <li>Every message has a sender, text content, and a timestamp.</li>
 *   <li>Once created, a message's sender and timestamp never change.</li>
 * </ul>
 *
 * <p><b>Thread safety:</b> this class is immutable (every field is {@code final}
 * and there are no setters), so one Message object can be shared safely by the
 * ChatServer, the Chatroom, and many ClientHandler threads at the same time with
 * no locking.
 *
 * <p>Access control (only carpool members may read a message) is handled by
 * {@code Chatroom.canAccess(User)}, not here.
 *
 * <p><b>Storage:</b> messages live in the Supabase Postgres "messages" table
 * (see messages_table.sql). {@link #save()} writes one message and
 * {@link #loadForRide(String)} reads a ride's chat history. Connection settings come
 * from the same environment variables User.java uses:
 * SUPABASE_DB_URL, SUPABASE_DB_USER and SUPABASE_DB_PASSWORD.
 */
public final class Message implements Comparable<Message> {

    /** Longest message text allowed, in characters. */
    public static final int MAX_TEXT_LENGTH = 1000;

    private static final String DB_URL_ENV = "SUPABASE_DB_URL";
    private static final String DB_USER_ENV = "SUPABASE_DB_USER";
    private static final String DB_PASSWORD_ENV = "SUPABASE_DB_PASSWORD";

    private final String messageId;
    private final String rideId;
    private final User sender;
    private final String text;
    private final Instant sentAtTimestamp;

    /**
     * Builds a Message from existing values, for example a row loaded from the
     * messages table in Supabase. To send a brand-new message, use
     * {@link #create(String, User, String)} instead.
     *
     * @param messageId       unique id of this message (Supabase uuid)
     * @param rideId          id of the carpool whose chatroom this message belongs to
     * @param sender          the student who sent it
     * @param text            the message contents
     * @param sentAtTimestamp when the message was sent
     * @throws IllegalArgumentException if any value is missing or the text is
     *                                  blank or longer than {@link #MAX_TEXT_LENGTH}
     */
    public Message(String messageId, String rideId, User sender,
                   String text, Instant sentAtTimestamp) {
        this.messageId = requireNonBlank(messageId, "messageId");
        this.rideId = requireNonBlank(rideId, "rideId");
        if (sender == null) {
            throw new IllegalArgumentException("sender is required");
        }
        this.sender = sender;
        this.text = validateText(text);
        if (sentAtTimestamp == null) {
            throw new IllegalArgumentException("sentAtTimestamp is required");
        }
        this.sentAtTimestamp = sentAtTimestamp;
    }

    /**
     * Creates a new message being sent right now. A fresh unique id and the
     * current time are filled in automatically.
     *
     * <p>The time is rounded to microseconds because that is what Postgres stores, so a
     * message has exactly the same timestamp before and after a trip through the database.
     */
    public static Message create(String rideId, User sender, String text) {
        return new Message(UUID.randomUUID().toString(), rideId, sender, text,
                Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    // ----- database (Supabase) -----

    /**
     * Saves this message to the messages table. Saving the same message twice is
     * ignored, so a retry can't create a duplicate.
     *
     * @throws SQLException if the database can't be reached or rejects the row
     */
    public void save() throws SQLException {
        String sql = "insert into messages (message_id, ride_id, sender_id, text, sent_at) "
                + "values (?::uuid, ?::uuid, ?::uuid, ?, ?) "
                + "on conflict (message_id) do nothing";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, messageId);
            stmt.setString(2, rideId);
            stmt.setString(3, sender.getUserID());
            stmt.setString(4, text);
            stmt.setObject(5, OffsetDateTime.ofInstant(sentAtTimestamp, ZoneOffset.UTC));
            stmt.executeUpdate();
        }
    }

    /**
     * Loads every saved message for one ride's chatroom, oldest first.
     * Chatroom can call this when it is created to fill in its history.
     *
     * @param rideId the ride whose chat history to load
     * @return the messages, oldest first (empty if there are none)
     * @throws SQLException if the database can't be reached
     */
    public static List<Message> loadForRide(String rideId) throws SQLException {
        if (rideId == null || rideId.isBlank()) {
            throw new IllegalArgumentException("rideId is required");
        }
        String sql = "select message_id, ride_id, sender_id, text, sent_at from messages "
                + "where ride_id = ?::uuid order by sent_at, message_id";
        List<Message> messages = new ArrayList<>();
        // Look each sender up once, even if they sent many messages.
        Map<String, User> senders = new HashMap<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, rideId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    String senderId = rs.getString("sender_id");
                    User sender = senders.get(senderId);
                    if (sender == null) {
                        sender = User.findByID(senderId);
                        if (sender == null) {
                            continue; // sender's account was deleted; skip the message
                        }
                        senders.put(senderId, sender);
                    }
                    messages.add(new Message(
                            rs.getString("message_id"),
                            rs.getString("ride_id"),
                            sender,
                            rs.getString("text"),
                            rs.getObject("sent_at", OffsetDateTime.class).toInstant()));
                }
            }
        }
        return messages;
    }

    private static Connection getConnection() throws SQLException {
        String url = System.getenv(DB_URL_ENV);
        if (url == null || url.isBlank()) {
            throw new SQLException("Environment variable " + DB_URL_ENV + " is not set.");
        }
        if (url.startsWith("jdbc:postgresql:")) {
            // Inside Tomcat, Java's DriverManager starts before the app's jars are loaded, so it
            // doesn't find the PostgreSQL driver by itself ("No suitable driver found").
            // Loading the class registers it.
            try {
                Class.forName("org.postgresql.Driver");
            } catch (ClassNotFoundException e) {
                throw new SQLException("postgresql-42.7.15.jar is missing from the classpath.", e);
            }
        }
        return DriverManager.getConnection(url, System.getenv(DB_USER_ENV), System.getenv(DB_PASSWORD_ENV));
    }

    // ----- getters (design doc core functions) -----

    public String getMessageId() {
        return messageId;
    }

    public String getText() {
        return text;
    }

    /** @return the student who sent this message (Chatroom passes this to canAccess) */
    public User getSender() {
        return sender;
    }

    /** @return the sender's username, shown next to the message in the chat box */
    public String getSenderName() {
        return sender.getUsername();
    }

    public Instant getTimestamp() {
        return sentAtTimestamp;
    }

    /** @return the id of the carpool (ride) this message was sent in */
    public String getRideId() {
        return rideId;
    }

    // ----- helpers -----

    /** @return true if the given user is the one who sent this message */
    public boolean isSentBy(User user) {
        return sender.equals(user);
    }

    /**
     * Orders messages oldest first, so a chatroom's message list can be sorted
     * for display. Messages sent at the same instant are ordered by id so the
     * order is always the same.
     */
    @Override
    public int compareTo(Message other) {
        int byTime = sentAtTimestamp.compareTo(other.sentAtTimestamp);
        return byTime != 0 ? byTime : messageId.compareTo(other.messageId);
    }

    /** Two Message objects are the same message if they have the same id. */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Message)) {
            return false;
        }
        return messageId.equals(((Message) o).messageId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(messageId);
    }

    @Override
    public String toString() {
        return "Message{id=" + messageId + ", ride=" + rideId + ", sender=" + sender.getUsername()
                + ", sentAt=" + sentAtTimestamp + ", text='" + text + "'}";
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }

    private static String validateText(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Message text cannot be empty");
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            throw new IllegalArgumentException(
                    "Message text cannot be longer than " + MAX_TEXT_LENGTH + " characters");
        }
        return text;
    }
}