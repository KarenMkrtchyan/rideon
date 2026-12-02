import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class Chatroom {

    private final Ride ride;
    private final List<Message> messageList;
    private final Set<String> messageIds;
    private final Set<ClientHandler> connectedClients;
    private final ExecutorService threadManager;
    private volatile boolean closed;

    public Chatroom(Ride ride) {
        this.ride = Objects.requireNonNull(ride);
        this.messageList = new ArrayList<>();
        this.messageIds = new HashSet<>();
        this.connectedClients = ConcurrentHashMap.newKeySet();
        this.closed = false;

        try {
            List<Message> savedMessages =
                Message.loadForRide(ride.getRideId());

            for (Message msg : savedMessages) {
                if (messageIds.add(msg.getMessageId())) {
                    messageList.add(msg);
                }
            }

            Collections.sort(messageList);

        } catch (SQLException e) {
            throw new IllegalStateException(
                "Failed to load chat history.", e
            );
        }

        this.threadManager = Executors.newSingleThreadExecutor();
    }

    public synchronized void sendMessage(Message msg) {
        if (closed) {
            throw new IllegalStateException("Chatroom is closed.");
        }

        if (msg == null) {
            throw new IllegalArgumentException(
                "Message cannot be null."
            );
        }

        if (!ride.getRideId().equals(msg.getRideId())) {
            throw new IllegalArgumentException(
                "Message belongs to a different ride."
            );
        }

        if (!canAccess(msg.getSender())) {
            throw new SecurityException("Chat access denied.");
        }

        threadManager.execute(() -> processMessage(msg));
    }

    private void processMessage(Message msg) {
        synchronized (this) {
            if (closed || !canAccess(msg.getSender())) {
                return;
            }

            if (messageIds.contains(msg.getMessageId())) {
                return;
            }
        }

        try {
            msg.save();
        } catch (SQLException e) {
            System.err.println(
                "Failed to save message " + msg.getMessageId()
            );
            return;
        }

        synchronized (this) {
            messageIds.add(msg.getMessageId());
            messageList.add(msg);
        }

        if (!closed) {
            broadcastMessage(msg);
        }
    }

    public synchronized void sendMessage(
            ClientHandler client, Message msg) {

        if (client == null || msg == null) {
            throw new IllegalArgumentException(
                "Client and message are required."
            );
        }

        if (client.getChatroom() != this ||
            !connectedClients.contains(client)) {
            throw new SecurityException(
                "Client is not connected to this chatroom."
            );
        }

        if (!msg.isSentBy(client.getUser())) {
            throw new SecurityException("Invalid message sender.");
        }

        if (!canAccess(client.getUser())) {
            throw new SecurityException("Chat access denied.");
        }

        if (!getRideId().equals(msg.getRideId())) {
            throw new IllegalArgumentException(
                "Message belongs to a different ride."
            );
        }

        Message authenticatedMessage = Message.create(
            getRideId(),
            client.getUser(),
            msg.getText()
        );

        sendMessage(authenticatedMessage);
    }

    public synchronized List<Message> loadMessages() {
        List<Message> history = new ArrayList<>(messageList);
        Collections.sort(history);
        return history;
    }

    public synchronized List<Message> loadMessages(User user) {
        if (!canAccess(user)) {
            throw new SecurityException("Chat access denied.");
        }

        return loadMessages();
    }

    public boolean canAccess(User user) {
        if (closed || user == null) {
            return false;
        }

        // TODO: Unify Supabase token authentication
        // with User's session-based login state.

        if (!user.isLoggedIn()) {
            return false;
        }

        return ride.canAccessChat(user);
    }

    public synchronized void addClient(ClientHandler client) {
        if (closed) {
            throw new IllegalStateException("Chatroom is closed.");
        }

        if (client == null) {
            throw new IllegalArgumentException(
                "Client cannot be null."
            );
        }

        if (client.getChatroom() != this) {
            throw new IllegalArgumentException(
                "Incorrect chatroom."
            );
        }

        if (!canAccess(client.getUser())) {
            throw new SecurityException("Chat access denied.");
        }

        if (connectedClients.contains(client)) {
            return;
        }

        for (ClientHandler existingClient : connectedClients) {
            if (existingClient.getUser().equals(client.getUser())) {
                throw new IllegalStateException(
                    "User is already connected."
                );
            }
        }

        if (connectedClients.size() >= ride.getPassengerLimit()) {
            throw new IllegalStateException("Chatroom is full.");
        }

        connectedClients.add(client);
    }

    public void removeClient(ClientHandler client) {
        if (client != null) {
            connectedClients.remove(client);
        }
    }

    private void disconnectClient(ClientHandler client) {
        if (!connectedClients.remove(client)) {
            return;
        }

        try {
            client.close();
        } catch (RuntimeException e) {
            System.err.println(
                "Failed to close client: " + e.getMessage()
            );
        }
    }

    public void removeUser(User user) {
        if (user == null) {
            return;
        }

        for (ClientHandler client : connectedClients) {
            if (client.getUser().equals(user)) {
                disconnectClient(client);
            }
        }
    }

    public void removeUnauthorizedClients() {
        for (ClientHandler client : connectedClients) {
            if (!canAccess(client.getUser())) {
                disconnectClient(client);
            }
        }
    }

    private void broadcastMessage(Message msg) {
        for (ClientHandler client : connectedClients) {
            if (closed) {
                return;
            }

            if (!canAccess(client.getUser())) {
                disconnectClient(client);
                continue;
            }

            if (!connectedClients.contains(client)) {
                continue;
            }

            if (!client.isRunning()) {
                continue;
            }

            if (msg.isSentBy(client.getUser())) {
                continue;
            }

            try {
                client.sendMessages(msg);
            } catch (RuntimeException e) {
                disconnectClient(client);
            }
        }
    }

    public void closeRoom() {
        synchronized (this) {
            if (closed) {
                return;
            }

            closed = true;
            threadManager.shutdown();
        }

        for (ClientHandler client : connectedClients) {
            disconnectClient(client);
        }

        connectedClients.clear();
    }

    public boolean awaitTermination(long timeout, TimeUnit unit)
            throws InterruptedException {
        return threadManager.awaitTermination(timeout, unit);
    }

    public Ride getRide() {
        return ride;
    }

    public String getRideId() {
        return ride.getRideId();
    }

    public int getConnectedClientCount() {
        return connectedClients.size();
    }

    public synchronized int getMessageCount() {
        return messageList.size();
    }

    public boolean isClosed() {
        return closed;
    }

    public boolean isThreadManagerTerminated() {
        return threadManager.isTerminated();
    }
}