import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * Reads and writes WebSocket (RFC 6455) text messages over a socket.
 * ChatServer calls upgrade() once; ClientHandler can then wrap the same socket
 * with new WebSocketConnection(socket). Streams are unbuffered so no bytes are
 * lost when the socket is handed over.
 */
public class WebSocketConnection {
    private static final String ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_HEADER_BYTES = 8 * 1024;
    private static final int MAX_MESSAGE_BYTES = 64 * 1024;
    private static final int OP_CONTINUATION = 0x0;
    private static final int OP_TEXT = 0x1;
    private static final int OP_CLOSE = 0x8;
    private static final int OP_PING = 0x9;
    private static final int OP_PONG = 0xA;

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private boolean closed;

    public WebSocketConnection(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new DataInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
    }

    /** Reads the browser's HTTP upgrade request and accepts it. */
    public void upgrade() throws IOException {
        String key = null;
        for (String line : readHeaderLines()) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Sec-WebSocket-Key")) {
                key = line.substring(colon + 1).trim();
            }
        }
        if (key == null) {
            writeAscii("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            throw new IOException("Not a WebSocket request.");
        }
        writeAscii("HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + acceptKey(key) + "\r\n\r\n");
    }

    /** Returns the next text message, or null once the client disconnects. */
    public String readText() throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        while (true) {
            int b0 = in.read();
            if (b0 == -1) {
                return null;
            }
            int b1 = in.readUnsignedByte();
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            if ((b1 & 0x80) == 0) {
                throw new IOException("Client frames must be masked.");
            }

            long length = b1 & 0x7F;
            if (length == 126) {
                length = in.readUnsignedShort();
            } else if (length == 127) {
                length = in.readLong();
            }
            if (length < 0 || message.size() + length > MAX_MESSAGE_BYTES) {
                throw new IOException("Message too large.");
            }

            byte[] mask = new byte[4];
            in.readFully(mask);
            byte[] payload = new byte[(int) length];
            in.readFully(payload);
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i % 4];
            }

            switch (opcode) {
                case OP_TEXT:
                case OP_CONTINUATION:
                    message.writeBytes(payload);
                    if (fin) {
                        return message.toString(StandardCharsets.UTF_8);
                    }
                    break;
                case OP_PING:
                    sendFrame(OP_PONG, payload);
                    break;
                case OP_PONG:
                    break;
                case OP_CLOSE:
                    close();
                    return null;
                default:
                    throw new IOException("Unsupported frame type: " + opcode);
            }
        }
    }

    public void sendText(String text) throws IOException {
        sendFrame(OP_TEXT, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Sends a close frame and closes the socket. Safe to call more than once. */
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            try {
                sendFrame(OP_CLOSE, new byte[0]);
            } catch (IOException ignored) {
                // client already gone
            }
            closed = true;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing anyway
        }
    }

    // Synchronized so two threads' frames never interleave on the wire
    private synchronized void sendFrame(int opcode, byte[] payload) throws IOException {
        if (closed) {
            throw new IOException("Connection is closed.");
        }
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 10);
        frame.write(0x80 | opcode);
        if (payload.length < 126) {
            frame.write(payload.length);
        } else if (payload.length < 65536) {
            frame.write(126);
            frame.write(payload.length >>> 8);
            frame.write(payload.length & 0xFF);
        } else {
            frame.write(127);
            for (int shift = 56; shift >= 0; shift -= 8) {
                frame.write((int) ((long) payload.length >>> shift) & 0xFF);
            }
        }
        frame.writeBytes(payload);
        out.write(frame.toByteArray());
        out.flush();
    }

    // Reads until the blank line that ends the HTTP headers
    private String[] readHeaderLines() throws IOException {
        ByteArrayOutputStream headers = new ByteArrayOutputStream();
        String end = "\r\n\r\n";
        int matched = 0;
        while (matched < end.length()) {
            int b = in.read();
            if (b == -1) {
                throw new EOFException("Connection closed during upgrade.");
            }
            if (headers.size() >= MAX_HEADER_BYTES) {
                throw new IOException("Headers too large.");
            }
            headers.write(b);
            matched = (b == end.charAt(matched)) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return headers.toString(StandardCharsets.ISO_8859_1).split("\r\n");
    }

    private void writeAscii(String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String acceptKey(String key) {
        try {
            byte[] sha1 = MessageDigest.getInstance("SHA-1")
                    .digest((key + ACCEPT_GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(sha1);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 is unavailable.", e);
        }
    }
}
