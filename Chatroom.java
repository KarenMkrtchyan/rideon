import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class Chatroom {
    private final Ride ride;
    private final List<Message> messageList;
    private final Set<ClientHandler> connectedClients;
    private final ExecutorService threadManager;
    private volatile boolean closed;

    public Chatroom(Ride ride) {
        this.ride = Objects.requireNonNull(ride);
        this.messageList = Collections.synchronizedList(new ArrayList<>());
        this.connectedClients = ConcurrentHashMap.newKeySet();
        this.threadManager = Executors.newSingleThreadExecutor();
        this.closed = false;

        // TODO: Initialize message history from Supabase.
    }

    public synchronized void sendMessage(Message msg) {
        if (closed) 
        {
            throw new IllegalStateException("Chatroom is closed.");
        }

        if (msg == null) 
        {
            throw new IllegalArgumentException("Message cannot be null.");
        }

        // TODO: Confirm getter signatures once Message.java is implemented.

        if (msg.getText() == null || msg.getText().isBlank()) 
        {
            throw new IllegalArgumentException("Message cannot be empty.");
        }

        if (!canAccess(msg.getSender())) 
        {
            throw new SecurityException("Chat access denied.");
        }

        // TODO: ClientHandler must verify that the sender matches
        // the authenticated user before calling this method.

        threadManager.execute(() -> {
            if (!canAccess(msg.getSender())) 
            {
                return;
            }

            // TODO: Save message to Supabase with the associated ride ID.

            messageList.add(msg);
            broadcastMessage(msg);
        });
    }

    public List<Message> loadMessages() {
        // TODO: Retrieve persisted message history from Supabase.
        // Internal use only: callers must verify access before calling.

        synchronized (messageList) {
            return new ArrayList<>(messageList);
        }
    }

    public List<Message> loadMessages(User user) {
        if (!canAccess(user)) 
        {
            throw new SecurityException("Chat access denied.");
        }

        return loadMessages();
    }

    public boolean canAccess(User user) {
        if (closed || user == null) 
        {
            return false;
        }

        if (!user.isLoggedIn()) 
        {
            return false;
        }

        return ride.canAccessChat(user);
    }

    public synchronized void addClient(ClientHandler client) {
        if (closed) 
        {
            throw new IllegalStateException("Chatroom is closed.");
        }

        if (client == null) 
        {
            throw new IllegalArgumentException("Client cannot be null.");
        }

        if (client.getChatroom() != this) 
        {
            throw new IllegalArgumentException("Incorrect chatroom.");
        }

        if (!canAccess(client.getUser())) 
        {
            throw new SecurityException("Chat access denied.");
        }

        if (connectedClients.contains(client)) 
        {
            return;
        }

        if (connectedClients.size() >= ride.getPassengerLimit()) 
        {
            throw new IllegalStateException("Chatroom is full.");
        }

        for (ClientHandler existingClient : connectedClients) 
        {
            if (existingClient.getUser().equals(client.getUser())) 
            {
                throw new IllegalStateException("User is already connected.");
            }
        }
        connectedClients.add(client);
    }

    public void removeClient(ClientHandler client) 
    {
        if (client != null) 
        {
            connectedClients.remove(client);
        }
    }

    private void disconnectClient(ClientHandler client) {
        removeClient(client);
        try {
            // TODO: ClientHandler.close() implementation pending.
            client.close();
        } catch (RuntimeException e) {
            System.err.println("Failed to close client: " + e.getMessage());
        }
    }

    public void removeUser(User user) {
        if (user == null) 
        {
            return;
        }

        for (ClientHandler client : connectedClients) 
        {
            if (client.getUser().equals(user)) 
            {
                disconnectClient(client);
            }
        }
    }

    private void broadcastMessage(Message msg) {
        for (ClientHandler client : connectedClients) 
        {
            if (closed) 
            {
                return;
            }

            if (!canAccess(client.getUser())) 
            {
                disconnectClient(client);
                continue;
            }

            try {
                // TODO: ClientHandler.sendMessages() implementation pending.
                client.sendMessages(msg);
            } catch (RuntimeException e) {
                disconnectClient(client);
            }
        }
    }

    public void closeRoom() {
        synchronized (this) {
            if (closed) 
            {
                return;
            }

            closed = true;
            threadManager.shutdownNow();
        }

        for (ClientHandler client : connectedClients) 
        {
            disconnectClient(client);
        }

        connectedClients.clear();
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

    public int getMessageCount() {
        return messageList.size();
    }

    public boolean isClosed() {
        return closed;
    }

    public boolean isThreadManagerTerminated() {
        return threadManager.isTerminated();
    }
}