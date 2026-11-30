import java.io.IOException;
import java.net.Socket;

/**
 * ClientHandler: manages the connection between the chat server and ONE
 * logged-in student, so every student's messages are handled at the same time
 * without blocking other users. This is a SKELETON: it defines the interface,
 * fields and lifecycle only. The algorithm bodies are still to be written.
 *
 * Lifecycle:
 *   ChatServer accepts a socket -> creates one ClientHandler -> runs it on its
 *   own thread -> run() loops until the student disconnects, logs out or
 *   leaves the carpool -> close() ends the socket and removes the handler.
 *
 * Behaviors (from the detailed design):
 *   - ChatServer creates one ClientHandler thread per connected student.
 *   - Only approved carpool members can join the chatroom (Chatroom.canAccess(user)).
 *   - Messages the student sends are saved and broadcast to the other members.
 *   - Past messages load when the student opens the chat.
 *   - On logout, disconnect or leaving the carpool, the socket closes and the
 *     thread ends. The server and the other clients keep running.
 *
 * Members used from the other classes (names taken from the detailed design,
 * not final until those classes land):
 *   User:     getUserID(), isLoggedIn()
 *   Chatroom: canAccess(User), loadMessages(), sendMessage(Message)
 *   Message:  the unit of text exchanged over the socket
 *   ChatServer: removeHandler(ClientHandler), the callback used on shutdown
 */
public class ClientHandler implements Runnable {

    // Variables from the detailed design
    private final Socket socket;
    private final User user;
    private final Chatroom chatroom;

    // The server that owns this handler; told to drop us when we end
    private final ChatServer server;

    // Set to false by close() so the run() loop can exit; volatile because
    // close() may be called from a different thread than run()
    private volatile boolean running;

    // =====================================================================
    // Construction
    // =====================================================================

    /**
     * @param socket   the connection to this student's client
     * @param user     the authenticated student on the other end
     * @param chatroom the chatroom of the carpool this student is chatting in
     * @param server   the ChatServer that created this handler
     */
    public ClientHandler(Socket socket, User user, Chatroom chatroom, ChatServer server) {
        this.socket = socket;
        this.user = user;
        this.chatroom = chatroom;
        this.server = server;
        this.running = false;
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
        // TODO: check chatroom.canAccess(user) before accepting any traffic
        // TODO: send chat history to the student (see loadHistory())
        // TODO: loop while running: read a message from the socket, then
        //       forward it with chatroom.sendMessage(...)
        // TODO: on IOException / end of stream treat the student as disconnected
        // TODO: finally -> close()
        throw new UnsupportedOperationException("not implemented yet");
    }

    /**
     * Sends a message out through the socket to this student. Used when
     * another member of the carpool posts in the chatroom.
     *
     * @param msg the message to deliver
     */
    public void sendMessages(Message msg) {
        // TODO: serialize msg and write it to the socket's output stream
        // TODO: if the write fails, treat the student as disconnected -> close()
        throw new UnsupportedOperationException("not implemented yet");
    }

    /**
     * Ends the connection: stops the run() loop, closes the socket and tells
     * the ChatServer to remove this handler. Safe to call more than once.
     * Called on logout, disconnect, or when the student leaves the carpool.
     */
    public void close() {
        // TODO: set running = false
        // TODO: close the socket (swallow/log IOException)
        // TODO: server.removeHandler(this)
        throw new UnsupportedOperationException("not implemented yet");
    }

    // =====================================================================
    // Helpers (private, to be filled in)
    // =====================================================================

    // Sends the chatroom's past messages to the student when the chat opens
    private void loadHistory() throws IOException {
        // TODO: for each message from chatroom.loadMessages(): sendMessages(msg)
        throw new UnsupportedOperationException("not implemented yet");
    }

    // Reads the next message the student sent, or null if the student disconnected
    private Message readMessage() throws IOException {
        // TODO: read and deserialize one Message from the socket's input stream
        throw new UnsupportedOperationException("not implemented yet");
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
