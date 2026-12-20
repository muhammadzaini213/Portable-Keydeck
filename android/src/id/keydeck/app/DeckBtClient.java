package id.keydeck.app;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Bluetooth RFCOMM (Serial Port Profile) client for KeyDeck.
 * Sends the same JSON messages as the Wi-Fi client, one per line.
 */
final class DeckBtClient implements DeckTransport {

    private static final UUID SPP_UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private final Listener listener;
    private final Object writeLock = new Object();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "keydeck-bt-writer");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running = false;
    private volatile boolean silentClose = false;
    private BluetoothSocket socket;
    private OutputStream out;

    DeckBtClient(Listener listener) {
        this.listener = listener;
    }

    void connect(final BluetoothDevice device, final int channel) {
        close();
        running = true;
        silentClose = false;
        Thread thread = new Thread(() -> runLoop(device, channel), "keydeck-bt-socket");
        thread.setDaemon(true);
        thread.start();
    }

    private void runLoop(BluetoothDevice device, int channel) {
        String reason = "closed";
        try {
            BluetoothSocket sock = openSocket(device, channel);
            socket = sock;
            out = sock.getOutputStream();
            InputStream in = sock.getInputStream();
            listener.onSocketOpen();

            byte[] buffer = new byte[4096];
            ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream();
            while (running) {
                int read = in.read(buffer);
                if (read < 0) {
                    reason = "server closed";
                    break;
                }
                for (int i = 0; i < read; i++) {
                    byte value = buffer[i];
                    if (value == '\n') {
                        if (lineBuffer.size() > 0) {
                            String line = new String(lineBuffer.toByteArray(),
                                    StandardCharsets.UTF_8).trim();
                            lineBuffer.reset();
                            if (line.startsWith("{")) {
                                try {
                                    listener.onServerMessage(line);
                                } catch (RuntimeException ignored) {
                                }
                            }
                        }
                    } else if (value != '\r') {
                        lineBuffer.write(value);
                    }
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
     * Try the direct RFCOMM channel first (the PC listens on one channel, so
     * no SDP record is needed), then fall back to the SPP UUID lookup.
     */
    private static BluetoothSocket openSocket(BluetoothDevice device, int channel)
            throws IOException {
        IOException firstError;
        try {
            BluetoothSocket sock = createChannelSocket(device, channel);
            sock.connect();
            return sock;
        } catch (Exception exc) {
            firstError = exc instanceof IOException
                    ? (IOException) exc
                    : new IOException(exc.toString());
        }

        BluetoothSocket sock = device.createRfcommSocketToServiceRecord(SPP_UUID);
        try {
            sock.connect();
            return sock;
        } catch (IOException exc) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
            throw firstError != null ? firstError : exc;
        }
    }

    private static BluetoothSocket createChannelSocket(BluetoothDevice device, int channel)
            throws Exception {
        Method method;
        try {
            method = BluetoothDevice.class.getMethod("createInsecureRfcommSocket", int.class);
        } catch (NoSuchMethodException ignored) {
            method = BluetoothDevice.class.getMethod("createRfcommSocket", int.class);
        }
        BluetoothSocket sock = (BluetoothSocket) method.invoke(device, channel);
        if (sock == null) {
            throw new IOException("cannot open RFCOMM channel " + channel);
        }
        return sock;
    }

    // ------------------------------------------------------------------
    // Protocol helpers (JSON lines)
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
    public void sendStream(boolean on) {
        sendText("{\"t\":\"s\",\"on\":" + (on ? 1 : 0) + "}");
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
    public void sendReset() {
        sendText("{\"t\":\"reset\"}");
    }

    @Override
    public void sendText(String text) {
        try {
            final byte[] payload = (text + "\n").getBytes(StandardCharsets.UTF_8);
            writer.execute(() -> writeLine(payload));
        } catch (RuntimeException ignored) {
            // Executor shut down while closing.
        }
    }

    private void writeLine(byte[] payload) {
        OutputStream stream = out;
        if (socket == null || stream == null) return;
        synchronized (writeLock) {
            try {
                stream.write(payload);
                stream.flush();
            } catch (IOException ignored) {
                // The reader thread will report the disconnect.
            }
        }
    }

    private void closeSocket() {
        BluetoothSocket sock = socket;
        socket = null;
        out = null;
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

    @Override
    public void shutdown() {
        close();
        writer.shutdownNow();
    }
}
