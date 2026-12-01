import java.time.Instant;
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
 * {@code Chatroom.canAccess(User)}, not here; a Message only holds data.
 */
public final class Message implements Comparable<Message> {

    /** Longest message text allowed, in characters. */
    public static final int MAX_TEXT_LENGTH = 1000;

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
     */
    public static Message create(String rideId, User sender, String text) {
        return new Message(UUID.randomUUID().toString(), rideId, sender, text, Instant.now());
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
