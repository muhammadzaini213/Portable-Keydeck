package id.keydeck.app;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Finds a paired receiver on the LAN after its address changed (spec/protocol.md,
 * "Discovery"). Broadcasts {@code KDD1 || nonce || padding} to the receiver's
 * UDP port and accepts the first answer whose proof matches the saved token.
 * Plain java.net, so it also runs in desktop tests. Blocking: call it off the
 * main thread.
 */
final class ReceiverFinder {
    static final byte[] REQUEST_MAGIC = {'K', 'D', 'D', '1'};
    static final byte[] REPLY_MAGIC = {'K', 'D', 'D', '2'};
    static final int REQUEST_LEN = 64;
    static final int REPLY_LEN = 4 + 16 + 2;

    static final class Found {
        final String host;
        final int port;

        Found(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    private ReceiverFinder() {
    }

    /**
     * @param token raw 16-byte pairing token
     * @param port  the receiver's last known port (TCP and UDP use the same number)
     * @return the receiver's address, or null when none answered in time
     */
    static Found find(byte[] token, int port, int timeoutMs) {
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        byte[] request = new byte[REQUEST_LEN];
        System.arraycopy(REQUEST_MAGIC, 0, request, 0, 4);
        System.arraycopy(nonce, 0, request, 4, 16);
        byte[] expected;
        try {
            expected = SecureChannel.discoveryProof(token, nonce);
        } catch (Exception exc) {
            return null;
        }

        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            List<InetAddress> targets = broadcastAddresses();
            long deadline = System.currentTimeMillis() + timeoutMs;
            long nextSend = 0;
            byte[] buf = new byte[256];
            while (true) {
                long now = System.currentTimeMillis();
                if (now >= deadline) return null;
                if (now >= nextSend) {
                    // Resend a few times: Wi-Fi drops broadcast packets easily.
                    for (InetAddress target : targets) {
                        try {
                            socket.send(new DatagramPacket(request, request.length, target, port));
                        } catch (Exception ignored) {
                        }
                    }
                    nextSend = now + 500;
                }
                socket.setSoTimeout((int) Math.max(1, Math.min(nextSend, deadline) - now));
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException timeout) {
                    continue;
                }
                Found found = check(packet, expected);
                if (found != null) return found;
            }
        } catch (Exception exc) {
            return null;
        } finally {
            if (socket != null) socket.close();
        }
    }

    private static Found check(DatagramPacket packet, byte[] expected) {
        byte[] data = packet.getData();
        int offset = packet.getOffset();
        if (packet.getLength() != REPLY_LEN) return null;
        for (int i = 0; i < 4; i++) {
            if (data[offset + i] != REPLY_MAGIC[i]) return null;
        }
        byte[] proof = new byte[16];
        System.arraycopy(data, offset + 4, proof, 0, 16);
        if (!SecureChannel.equal(proof, expected)) return null;
        int port = ((data[offset + 20] & 0xFF) << 8) | (data[offset + 21] & 0xFF);
        if (port <= 0) return null;
        return new Found(packet.getAddress().getHostAddress(), port);
    }

    /** Every IPv4 broadcast address of the interfaces that are up, plus 255.255.255.255. */
    static List<InetAddress> broadcastAddresses() {
        List<InetAddress> out = new ArrayList<>();
        try {
            for (NetworkInterface iface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!iface.isUp() || iface.isLoopback()) continue;
                for (InterfaceAddress address : iface.getInterfaceAddresses()) {
                    InetAddress broadcast = address.getBroadcast();
                    if (broadcast != null && !out.contains(broadcast)) out.add(broadcast);
                }
            }
        } catch (Exception ignored) {
        }
        try {
            InetAddress all = InetAddress.getByName("255.255.255.255");
            if (!out.contains(all)) out.add(all);
        } catch (Exception ignored) {
        }
        return out;
    }
}
