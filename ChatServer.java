import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.Closeable;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.SQLException;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

/**
 * Multithreaded chat server: one thread per connected student.
 *
 * Protocol (WebSocket, JSON text messages):
 *   client -> {"type":"auth","token":"<Supabase access token from User.login>","rideId":"..."}
 *   server -> {"type":"ok"}, or {"type":"error","reason":"..."} and then closes
 * After "ok", the connection belongs to a ClientHandler.
 */
public class ChatServer {

    public static final int DEFAULT_PORT = 8081;   // Tomcat uses 8080
    private static final int AUTH_TIMEOUT_MS = 10_000;

    private final int port;
    private final Function<String, Ride> findRideById;

    private final Map<String, Chatroom> rooms = new ConcurrentHashMap<>();
    private final Set<ClientHandler> handlers = ConcurrentHashMap.newKeySet();
    private volatile ServerSocket serverSocket;
    private ExecutorService connectionThreads;
    private volatile boolean running;

    /**
     * @param findRideById looks up the live Ride object the rest of the app uses
     *                     (so membership changes show up in chat access right away)
     */
    public ChatServer(int port, Function<String, Ride> findRideById) {
        this.port = port;
        this.findRideById = Objects.requireNonNull(findRideById);
    }

    // =====================================================================
    // Core functions
    // =====================================================================

    /** Opens the server socket and accepts connections on a background thread. */
    public synchronized void start() throws IOException {
        if (running) {
            throw new IllegalStateException("Chat server is already running.");
        }
        serverSocket = new ServerSocket(port);
        connectionThreads = Executors.newCachedThreadPool();
        running = true;
        new Thread(this::acceptConnections, "ChatServer-accept").start();
    }

    private void acceptConnections() {
        while (running) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (running) {
                    System.err.println("Accept failed: " + e.getMessage());
                }
                continue;
            }
            try {
                connectionThreads.execute(() -> handleConnection(socket));
            } catch (RejectedExecutionException e) {
                closeQuietly(socket);   // stop() is shutting the pool down
            }
        }
    }

    /** Sends the message to its ride's chatroom. */
    public void broadcast(Message msg) {
        Objects.requireNonNull(msg, "Message cannot be null.");
        Chatroom room = getRoom(msg.getRideId()); // Depends on Message.getRideId() -> String
        if (room == null) {
            throw new IllegalStateException("Ride has no open chatroom.");
        }
        room.sendMessage(msg);
    }

    /** Returns the ride's chatroom, creating it (or replacing a closed one) if needed. */
    public Chatroom getOrCreateRoom(Ride ride) {
        Objects.requireNonNull(ride, "Ride cannot be null.");
        if (Ride.STATUS_CANCELLED.equals(ride.getStatus())) {
            throw new IllegalStateException("Cancelled rides don't have a chatroom.");
        }
        // compute() is atomic per key, so two threads can't create two rooms for one ride
        return rooms.compute(ride.getRideId(), (id, existing) ->
                (existing == null || existing.isClosed()) ? new Chatroom(ride) : existing);
    }

    /** Closes the ride's chatroom and disconnects everyone in it. */
    public void closeRoom(Ride ride) {
        if (ride == null) {
            return;
        }
        Chatroom room = rooms.remove(ride.getRideId());
        if (room != null) {
            room.closeRoom();
        }
    }

    /** Called by ClientHandler.close(). Safe to call more than once. */
    public void removeHandler(ClientHandler handler) {
        if (handler == null) {
            return;
        }
        handlers.remove(handler);
        handler.getChatroom().removeClient(handler);
    }

    /** Stops accepting, closes every room, and disconnects every client. */
    public void stop() {
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
        }
        closeQuietly(serverSocket);
        for (Chatroom room : rooms.values()) {
            room.closeRoom();
        }
        rooms.clear();
        for (ClientHandler handler : handlers) {
            closeHandler(handler);
        }
        connectionThreads.shutdownNow();
    }

    // =====================================================================
    // Per-connection work (runs on the connection's own thread)
    // =====================================================================

    private void handleConnection(Socket socket) {
        ClientHandler handler = admit(socket);
        if (handler == null) {
            return;
        }
        try {
            handler.run();
        } catch (RuntimeException e) {
            System.err.println("Chat handler failed: " + e.getMessage());
        } finally {
            // Cleans up even if ClientHandler.run() or close() throws
            closeHandler(handler);
            closeQuietly(socket);
        }
    }

    /** WebSocket upgrade + auth. Returns null (and closes the socket) if rejected. */
    private ClientHandler admit(Socket socket) {
        try {
            socket.setSoTimeout(AUTH_TIMEOUT_MS);
            WebSocketConnection conn = new WebSocketConnection(socket);
            conn.upgrade();

            String first = conn.readText();
            if (first == null) {
                closeQuietly(socket);
                return null;
            }
            JsonObject auth = JsonParser.parseString(first).getAsJsonObject();
            if (!"auth".equals(field(auth, "type"))) {
                return reject(conn, "First message must be auth.");
            }

            // Verified with Supabase Auth; the returned User is marked logged in,
            // so Chatroom.canAccess() accepts it.
            User user = User.fromAccessToken(field(auth, "token"));
            if (user == null) {
                return reject(conn, "Not logged in.");
            }
            return join(conn, socket, user, field(auth, "rideId"));
        } catch (IOException | SQLException | RuntimeException e) {
            closeQuietly(socket);   // timeout, bad request, or malformed JSON
            return null;
        }
    }

    /** Adds the user to the ride's chatroom and replies "ok". */
    private ClientHandler join(WebSocketConnection conn, Socket socket, User user, String rideId)
            throws IOException {
        ClientHandler handler;
        try {
            Chatroom room = findRoom(rideId);
            if (room == null) {
                return reject(conn, "This ride has no chat.");
            }
            handler = new ClientHandler(socket, user, room, this);
            room.addClient(handler);   // checks membership, capacity, and duplicate connections
        } catch (SecurityException | IllegalStateException | IllegalArgumentException e) {
            return reject(conn, e.getMessage());
        }

        handlers.add(handler);
        try {
            socket.setSoTimeout(0);    // chats can stay idle indefinitely
            conn.sendText(json("type", "ok"));
        } catch (IOException e) {
            removeHandler(handler);
            throw e;
        }
        return handler;
    }

    /** Existing room, or one rebuilt from the database (rooms are lost when the server restarts). */
    private Chatroom findRoom(String rideId) {
        if (rideId == null) {
            return null;
        }
        Chatroom room = getRoom(rideId);
        if (room != null) {
            return room;
        }
        Ride ride = findRideById.apply(rideId);
        return (ride == null) ? null : getOrCreateRoom(ride);
    }

    // =====================================================================
    // Helpers
    // =====================================================================

    private static ClientHandler reject(WebSocketConnection conn, String reason) {
        JsonObject msg = new JsonObject();
        msg.addProperty("type", "error");
        msg.addProperty("reason", reason);
        try {
            conn.sendText(msg.toString());
        } catch (IOException ignored) {
            // client already gone
        }
        conn.close();
        return null;
    }

    private void closeHandler(ClientHandler handler) {
        try {
            handler.close();
        } catch (RuntimeException e) {
            System.err.println("Failed to close handler: " + e.getMessage());
        }
        removeHandler(handler);
    }

    private static String field(JsonObject obj, String name) {
        JsonElement value = obj.get(name);
        return (value != null && value.isJsonPrimitive()) ? value.getAsString() : null;
    }

    private static String json(String key, String value) {
        JsonObject obj = new JsonObject();
        obj.addProperty(key, value);
        return obj.toString();
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // closing anyway
        }
    }

    // =====================================================================
    // Getters
    // =====================================================================

    public int getPort() {
        ServerSocket current = serverSocket;
        return (current == null) ? -1 : current.getLocalPort();
    }

    public boolean isRunning() {
        return running;
    }

    /** Returns the ride's open chatroom, or null. */
    public Chatroom getRoom(String rideId) {
        Chatroom room = (rideId == null) ? null : rooms.get(rideId);
        return (room == null || room.isClosed()) ? null : room;
    }

    public int getRoomCount() {
        return rooms.size();
    }

    public int getHandlerCount() {
        return handlers.size();
    }
}