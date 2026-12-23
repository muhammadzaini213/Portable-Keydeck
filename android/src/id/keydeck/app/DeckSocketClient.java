package id.keydeck.app;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal RFC 6455 WebSocket client for KeyDeck.
 * After the pairing handshake (see {@link SecureChannel}) every JSON message
 * ({"t":"k",...}) travels as an encrypted binary frame, both ways.
 */
final class DeckSocketClient implements DeckTransport {

    private static final int CONNECT_TIMEOUT_MS = 3000;

    /** Close reason: the receiver does not know this pairing token. */
    static final String REASON_PAIRING_REJECTED = "pairing rejected";
    /** Close reason: another phone is connected to the receiver. */
    static final String REASON_BUSY = "receiver busy";
    /** Close reason: the receiver predates encryption (v1.0) and needs an update. */
    static final String REASON_OLD_RECEIVER = "receiver outdated";

    private final Listener listener;
    private final SecureRandom random = new SecureRandom();
    private final Object writeLock = new Object();
    // All socket writes run on this executor: Android forbids network I/O on
    // the main thread (NetworkOnMainThreadException).
    private final ExecutorService writer = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "keydeck-writer");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running = false;
    private volatile boolean silentClose = false;
    private Socket socket;
    private OutputStream out;
    /** Set once the handshake succeeded; data frames are sealed with it. */
    private volatile SecureChannel channel;

    DeckSocketClient(Listener listener) {
        this.listener = listener;
    }

    void connect(final String host, final int port, final String token) {
        close();
        running = true;
        silentClose = false;
        Thread thread = new Thread(() -> runLoop(host, port, token), "keydeck-socket");
        thread.setDaemon(true);
        thread.start();
    }

    private void runLoop(String host, int port, String token) {
        String reason = "closed";
        try {
            Socket sock = new Socket();
            sock.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            sock.setTcpNoDelay(true);
            socket = sock;
            out = sock.getOutputStream();
            InputStream in = sock.getInputStream();

            byte[] keyBytes = new byte[16];
            random.nextBytes(keyBytes);
            String key = Base64.encodeToString(keyBytes, Base64.NO_WRAP);

            // The token stays on the phone: it is proven in the handshake.
            String request = "GET /ws?v=2 HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "\r\n";
            out.write(request.getBytes("UTF-8"));
            out.flush();

            String headers = readHeaders(in);
            if (!headers.startsWith("HTTP/1.1 101")) {
                if (headers.startsWith("HTTP/1.1 401")) {
                    // Only v1.0 receivers answer 401: they want the token in the URL.
                    reason = REASON_OLD_RECEIVER;
                } else if (headers.startsWith("HTTP/1.1 409")) {
                    reason = REASON_BUSY;
                } else {
                    reason = "handshake rejected";
                }
                throw new IOException(reason);
            }

            reason = pair(in, SecureChannel.tokenBytes(token));
            if (reason != null) throw new IOException(reason);
            reason = "closed";

            listener.onSocketOpen();

            while (running) {
                int opcode = readServerFrame(in);
                if (opcode < 0 || opcode == 0x8) {
                    reason = "server closed";
                    break;
                }
            }
        } catch (Exception exc) {
            reason = exc.getMessage() != null ? exc.getMessage() : exc.toString();
        } finally {
            closeSocket();
            if (!silentClose) {
                listener.onSocketClosed(reason);
            }
        }
    }

    /**
     * Pairing handshake. Returns null when the session is set up, or the
     * close reason when the receiver refused or could not prove the token.
     */
    private String pair(InputStream in, byte[] token) throws IOException, java.security.GeneralSecurityException {
        Frame hello = readFrame(in);
        if (hello == null || hello.opcode != 0x2 || hello.payload.length != 4 + SecureChannel.NONCE_LEN
                || !SecureChannel.startsWith(hello.payload, SecureChannel.SERVER_HELLO)) {
            return "handshake rejected";
        }
        byte[] ns = java.util.Arrays.copyOfRange(hello.payload, 4, hello.payload.length);
        byte[] nc = new byte[SecureChannel.NONCE_LEN];
        random.nextBytes(nc);
        writeFrame(0x2, SecureChannel.clientAuth(token, ns, nc));

        Frame reply = readFrame(in);
        if (reply == null) return "connection closed during handshake";
        if (reply.opcode == 0x8) {
            int code = reply.closeCode();
            if (code == SecureChannel.CLOSE_BAD_TOKEN) return REASON_PAIRING_REJECTED;
            if (code == SecureChannel.CLOSE_BUSY) return REASON_BUSY;
            return "handshake rejected";
        }
        if (reply.opcode != 0x2 || !SecureChannel.serverProofValid(token, ns, nc, reply.payload)) {
            // Something answered that does not hold the token: not our receiver.
            return "receiver not verified";
        }
        channel = SecureChannel.phone(token, ns, nc);
        return null;
    }

    private static final class Frame {
        final int opcode;
        final byte[] payload;

        Frame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }

        int closeCode() {
            return payload.length >= 2 ? ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF) : 0;
        }
    }

    /** Reads one frame, skipping and answering pings. Null at end of stream. */
    private Frame readFrame(InputStream in) throws IOException {
        while (true) {
            int first = in.read();
            if (first < 0) return null;
            int second = in.read();
            if (second < 0) return null;
            int opcode = first & 0x0F;
            long length = second & 0x7F;
            if (length == 126) {
                length = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
            } else if (length == 127) {
                length = 0;
                for (int i = 0; i < 8; i++) {
                    length = (length << 8) | (in.read() & 0xFF);
                }
            }
            if (length < 0 || length > 16 * 1024 * 1024) throw new IOException("frame too large");
            byte[] payload = length > 0 ? readFully(in, (int) length) : new byte[0];
            if (opcode == 0x9) {
                submitFrame(0xA, payload);
                continue;
            }
            return new Frame(opcode, payload);
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4 && buffer.size() < 8192) {
            int value = in.read();
            if (value < 0) throw new IOException("connection closed during handshake");
            buffer.write(value);
            if ((matched == 0 || matched == 2) && value == '\r') matched++;
            else if ((matched == 1 || matched == 3) && value == '\n') matched++;
            else matched = (value == '\r') ? 1 : 0;
        }
        return buffer.toString("UTF-8");
    }

    /** Reads one server frame and decrypts data. Returns the opcode or -1. */
    private int readServerFrame(InputStream in) throws IOException {
        Frame frame = readFrame(in);
        if (frame == null) return -1;
        if (frame.opcode == 0x2) {
            String text;
            try {
                text = new String(channel.open(frame.payload), StandardCharsets.UTF_8);
            } catch (java.security.GeneralSecurityException exc) {
                // Modified, replayed or out of order: the session is not trustworthy.
                throw new IOException("bad frame from receiver");
            }
            try {
                listener.onServerMessage(text);
            } catch (RuntimeException ignored) {
            }
        }
        return frame.opcode;
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read < 0) throw new IOException("connection closed");
            offset += read;
        }
        return data;
    }

    // ------------------------------------------------------------------
    // Protocol helpers (JSON text frames)
    // ------------------------------------------------------------------
    @Override
    public void sendKey(int code, boolean down) {
        sendText("{\"t\":\"k\",\"c\":" + code + ",\"d\":" + (down ? 1 : 0) + "}");
    }

    @Override
    public void sendMove(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        sendText("{\"t\":\"m\",\"x\":" + dx + ",\"y\":" + dy + "}");
    }

    @Override
    public void sendButton(String name, boolean down) {
        sendText("{\"t\":\"b\",\"k\":\"" + name + "\",\"d\":" + (down ? 1 : 0) + "}");
    }

    @Override
    public void sendWheel(int steps) {
        if (steps == 0) return;
        sendText("{\"t\":\"w\",\"y\":" + steps + "}");
    }

    @Override
    public void sendPointer(float x, float y, int down) {
        String extra = down < 0 ? "" : (",\"d\":" + (down > 0 ? 1 : 0));
        sendText(String.format(Locale.US, "{\"t\":\"p\",\"x\":%.4f,\"y\":%.4f%s}", x, y, extra));
    }

    @Override
    public void sendStream(boolean on, boolean h264) {
        sendText("{\"t\":\"s\",\"on\":" + (on ? 1 : 0)
                + (on && h264 ? ",\"c\":[\"h264\",\"jpeg\"]" : "") + "}");
    }

    @Override
    public void sendAudio(boolean on) {
        sendText("{\"t\":\"au\",\"on\":" + (on ? 1 : 0) + "}");
    }

    @Override
    public void sendAudioPhoneOnly(boolean on) {
        sendText("{\"t\":\"ao\",\"phone\":" + (on ? 1 : 0) + "}");
    }

    @Override
    public void sendScreenFit(int width, int height) {
        sendText("{\"t\":\"v\",\"w\":" + width + ",\"h\":" + height + "}");
    }

    @Override
    public void sendGamepad(int mask, float analogX, float analogY) {
        sendText(String.format(Locale.US,
                "{\"t\":\"g\",\"m\":%d,\"x\":%.4f,\"y\":%.4f}",
                mask & 0x1FFF, analogX, analogY));
    }

    @Override
    public void sendActionList() {
        sendText("{\"t\":\"al\"}");
    }

    /** The ID was checked to be hexadecimal, so it needs no escaping. */
    @Override
    public void sendAction(String id) {
        sendText("{\"t\":\"x\",\"i\":\"" + id + "\"}");
    }

    @Override
    public void sendReset() {
        sendText("{\"t\":\"reset\"}");
    }

    @Override
    public void sendText(String text) {
        try {
            final byte[] payload = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            writer.execute(() -> writeSealed(payload));
        } catch (RuntimeException ignored) {
            // Executor shut down while closing.
        }
    }

    /** Queues a frame; the writer thread performs the actual socket write. */
    private void submitFrame(final int opcode, final byte[] payload) {
        try {
            writer.execute(() -> writeFrame(opcode, payload));
        } catch (RuntimeException ignored) {
            // Executor shut down while closing.
        }
    }

    /** Encrypts and writes one message; dropped before the handshake is done. */
    private void writeSealed(byte[] plaintext) {
        SecureChannel session = channel;
        if (session == null) return;
        synchronized (writeLock) {
            byte[] sealed;
            try {
                sealed = session.seal(plaintext);
            } catch (java.security.GeneralSecurityException exc) {
                return;
            }
            writeFrame(0x2, sealed);
        }
    }

    private void writeFrame(int opcode, byte[] payload) {
        Socket sock = socket;
        OutputStream stream = out;
        if (sock == null || stream == null || sock.isClosed()) return;

        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x80 | opcode);
        int length = payload.length;
        if (length < 126) {
            frame.write(0x80 | length);
        } else if (length < 65536) {
            frame.write(0x80 | 126);
            frame.write((length >> 8) & 0xFF);
            frame.write(length & 0xFF);
        } else {
            frame.write(0x80 | 127);
            for (int shift = 56; shift >= 0; shift -= 8) {
                frame.write((int) (((long) length >> shift) & 0xFF));
            }
        }
        byte[] maskKey = new byte[4];
        random.nextBytes(maskKey);
        frame.write(maskKey, 0, 4);
        for (int i = 0; i < length; i++) {
            frame.write(payload[i] ^ maskKey[i % 4]);
        }

        synchronized (writeLock) {
            try {
                stream.write(frame.toByteArray());
                stream.flush();
            } catch (IOException ignored) {
                // The reader thread will report the disconnect.
            }
        }
    }

    private void closeSocket() {
        Socket sock = socket;
        socket = null;
        out = null;
        channel = null;
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void close() {
        running = false;
        silentClose = true;
        closeSocket();
    }

    /** Releases the writer thread; call when the client is discarded. */
    @Override
    public void shutdown() {
        close();
        writer.shutdownNow();
    }
}
