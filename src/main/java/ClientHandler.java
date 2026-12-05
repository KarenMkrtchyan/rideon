import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ClientHandler: manages the connection between the chat server and ONE
 * logged-in student, so every student's messages are handled at the same time
 * without blocking other users.
 *
 * Lifecycle:
 *   ChatServer upgrades and authenticates a socket -> creates one ClientHandler
 *   -> Chatroom.addClient(handler) -> run() on the connection's own thread ->
 *   run() loops until the student disconnects, logs out or leaves the carpool
 *   -> close() ends the socket and removes the handler.
 *
 * Wire protocol (WebSocket text frames, JSON), after ChatServer's "ok":
 *   client -> {"type":"message","text":"..."}
 *   server -> {"type":"history","messages":[<message>, ...]}   once, when the chat opens
 *   server -> <message>                                        for each live message
 *   server -> {"type":"error","reason":"..."}                  rejected input
 *   where <message> is {"type":"message","messageId","rideId","senderId",
 *                       "senderName","text","sentAt"} (sentAt is ISO-8601).
 *
 * The sender of a message is always the authenticated user, never a value the
 * client supplies. Chatroom re-checks access on every message.
 */
public class ClientHandler implements Runnable {

    private final Socket socket;
    private final User user;
    private final Chatroom chatroom;
    private final ChatServer server;

    // Wraps the already-upgraded socket (WebSocketConnection keeps no read-ahead
    // buffer, so it is safe to wrap again after ChatServer's upgrade/auth).
    private final WebSocketConnection connection;

    // volatile: close() runs on other threads (Chatroom, ChatServer)
    private volatile boolean running;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    // =====================================================================
    // Construction
    // =====================================================================

    /**
     * @param socket   the connection to this student's client (already upgraded to WebSocket)
     * @param user     the authenticated student on the other end
     * @param chatroom the chatroom of the carpool this student is chatting in
     * @param server   the ChatServer that created this handler
     * @throws UncheckedIOException if the socket's streams are unavailable
     */
    public ClientHandler(Socket socket, User user, Chatroom chatroom, ChatServer server) {
        if (socket == null || user == null || chatroom == null || server == null) {
            throw new IllegalArgumentException("socket, user, chatroom and server are required.");
        }
        this.socket = socket;
        this.user = user;
        this.chatroom = chatroom;
        this.server = server;
        try {
            this.connection = new WebSocketConnection(socket);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // =====================================================================
    // Core functions
    // =====================================================================

    /**
     * Runs on its own thread for as long as the student is connected. Listens
     * on the socket for incoming messages and passes each one to the
     * student's chatroom. Always ends by calling close().
     */
    @Override
    public void run() {
        try {
            if (closed.get()) {
                return;
            }
            if (!chatroom.canAccess(user)) {
                sendError("Chat access denied.");
                return;
            }
            running = true;
            sendHistory();
            while (running) {
                String frame = connection.readText();
                if (frame == null) {
                    break;                  // client disconnected or sent a close frame
                }
                handleIncoming(frame);
            }
        } catch (IOException | RuntimeException e) {
            // socket failed or was closed under us: the student is gone
        } finally {
            close();
        }
    }

    /**
     * Sends a message out through the socket to this student. Used when
     * another member of the carpool posts in the chatroom. If the write fails
     * the student is treated as disconnected and the handler closes itself.
     *
     * @param msg the message to deliver
     */
    public void sendMessages(Message msg) {
        if (msg == null) {
            throw new IllegalArgumentException("Message cannot be null.");
        }
        if (!running) {
            return;
        }
        send(toJson(msg).toString());
    }

    /**
     * Ends the connection: stops the run() loop, closes the socket and tells
     * the ChatServer to remove this handler. Safe to call more than once and
     * from any thread. Called on logout, disconnect, or when the student
     * leaves the carpool.
     */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running = false;
        connection.close();     // close frame, then socket; unblocks readText()
        server.removeHandler(this);
    }

    // =====================================================================
    // Helpers
    // =====================================================================

    // Sends the chatroom's past messages when the chat opens
    private void sendHistory() throws IOException {
        JsonArray messages = new JsonArray();
        for (Message msg : chatroom.loadMessages(user)) {
            messages.add(toJson(msg));
        }
        JsonObject history = new JsonObject();
        history.addProperty("type", "history");
        history.add("messages", messages);
        connection.sendText(history.toString());
    }

    // Handles one frame from the student: validates it and hands it to the chatroom
    private void handleIncoming(String frame) throws IOException {
        String text;
        try {
            JsonObject obj = JsonParser.parseString(frame).getAsJsonObject();
            if (!obj.has("type") || !"message".equals(obj.get("type").getAsString())) {
                sendError("Unknown message type.");
                return;
            }
            text = obj.get("text").getAsString();
        } catch (RuntimeException e) {
            sendError("Malformed message.");
            return;
        }

        try {
            Message msg = Message.create(chatroom.getRideId(), user, text);
            chatroom.sendMessage(this, msg);
        } catch (IllegalArgumentException e) {
            sendError(e.getMessage());          // blank or too long
        } catch (SecurityException | IllegalStateException e) {
            sendError(e.getMessage());          // lost access, or room closed
            running = false;                    // end the session
        }
    }

    private void sendError(String reason) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "error");
        obj.addProperty("reason", reason);
        send(obj.toString());
    }

    // Writes one frame; a failed write means the student is gone
    private void send(String json) {
        try {
            connection.sendText(json);
        } catch (IOException e) {
            close();
        }
    }

    private static JsonObject toJson(Message msg) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "message");
        obj.addProperty("messageId", msg.getMessageId());
        obj.addProperty("rideId", msg.getRideId());
        obj.addProperty("senderId", msg.getSender().getUserID());
        obj.addProperty("senderName", msg.getSenderName());
        obj.addProperty("text", msg.getText());
        obj.addProperty("sentAt", msg.getTimestamp().toString());
        return obj;
    }

    // =====================================================================
    // Accessors
    // =====================================================================

    public User getUser() {
        return user;
    }

    public Chatroom getChatroom() {
        return chatroom;
    }

    public boolean isRunning() {
        return running;
    }
}
