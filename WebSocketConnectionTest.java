import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The hand-written WebSocket layer: handshake and frame handling (RFC 6455). */
public class WebSocketConnectionTest {

    private TestSupport.WsClient client;
    private Socket serverSide;
    private WebSocketConnection conn;

    @BeforeEach
    void setUp() throws Exception {
        Socket[] pair = TestSupport.socketPair();
        client = new TestSupport.WsClient(pair[0]);
        serverSide = pair[1];
        serverSide.setSoTimeout(TestSupport.WAIT_MS);
        conn = new WebSocketConnection(serverSide);
    }

    @AfterEach
    void tearDown() throws Exception {
        client.close();
        serverSide.close();
    }

    private void handshake() throws IOException {
        client.writeAscii("GET /chat HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "sec-websocket-key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n");
        conn.upgrade();
        assertTrue(client.readHttpResponse().contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="));
    }

    @Test
    void upgradeAcceptsAndComputesTheRfcKey() throws Exception {
        handshake();
    }

    @Test
    void requestWithoutAKeyGets400() throws Exception {
        client.writeAscii("GET / HTTP/1.1\r\nHost: x\r\n\r\n");
        assertThrows(IOException.class, conn::upgrade);
        assertTrue(client.readHttpResponse().startsWith("HTTP/1.1 400"));
    }

    @Test
    void textRoundTripIncludingUnicodeAndLongMessages() throws Exception {
        handshake();
        client.send("héllo 🚗");
        assertEquals("héllo 🚗", conn.readText());

        String longText = "x".repeat(5000);                     // needs the 16-bit length form
        client.send(longText);
        assertEquals(longText, conn.readText());

        conn.sendText("from server " + longText);
        Object[] frame = client.readFrame(TestSupport.WAIT_MS);
        assertEquals(0x1, frame[0]);
        assertEquals("from server " + longText, new String((byte[]) frame[1], StandardCharsets.UTF_8));
    }

    @Test
    void fragmentedMessagesAreReassembled() throws Exception {
        handshake();
        client.sendFrame(0x1, false, true, "car".getBytes(StandardCharsets.UTF_8));
        client.sendFrame(0x0, false, true, "pool".getBytes(StandardCharsets.UTF_8));
        client.sendFrame(0x0, true, true, "!".getBytes(StandardCharsets.UTF_8));
        assertEquals("carpool!", conn.readText());
    }

    @Test
    void pingIsAnsweredWithPongAndReadingContinues() throws Exception {
        handshake();
        client.sendFrame(0x9, true, true, "are you there".getBytes(StandardCharsets.UTF_8));
        client.send("after ping");
        assertEquals("after ping", conn.readText());
        Object[] pong = client.readFrame(TestSupport.WAIT_MS);
        assertEquals(0xA, pong[0]);
        assertEquals("are you there", new String((byte[]) pong[1], StandardCharsets.UTF_8));
    }

    @Test
    void unmaskedClientFramesAreRejected() throws Exception {
        handshake();
        client.sendFrame(0x1, true, false, "naked".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, conn::readText);
    }

    @Test
    void oversizedMessagesAreRejected() throws Exception {
        handshake();
        client.sendFrame(0x1, true, true, new byte[70 * 1024]);
        assertThrows(IOException.class, conn::readText);
    }

    @Test
    void closeFrameEndsTheStreamAndCloseIsIdempotent() throws Exception {
        handshake();
        client.sendFrame(0x8, true, true, new byte[0]);
        assertNull(conn.readText());
        conn.close();
        assertThrows(IOException.class, () -> conn.sendText("too late"));
    }

    @Test
    void clientDisconnectReadsAsNull() throws Exception {
        handshake();
        client.close();
        assertNull(conn.readText());
    }
}
