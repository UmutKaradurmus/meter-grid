package dev.karadurmus.metergrid;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A wire between the server and the broker that a test can cut, which no client library offers to do. */
final class Proxy {

    private final ServerSocket listener;
    /** Each open socket with the CONNECT packet of its connection. */
    private final Map<Socket, String> open = new ConcurrentHashMap<>();
    /** Connections whose CONNECT contains this are refused; {@code null} refuses none, "" every one. */
    private volatile String blocked;

    Proxy(String host, int port) {
        try {
            listener = new ServerSocket(0, 100, InetAddress.getLoopbackAddress());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        Thread.ofPlatform().daemon().start(() -> {
            while (!listener.isClosed()) {
                try {
                    Socket near = listener.accept();
                    Thread.ofVirtual().start(() -> connect(near, host, port));
                } catch (IOException e) {
                    // The next connection may fare better.
                }
            }
        });
    }

    private void connect(Socket near, String host, int port) {
        try {
            byte[] first = new byte[4096];
            int length = near.getInputStream().read(first);
            String hello = length < 0 ? "" : new String(first, 0, length, StandardCharsets.ISO_8859_1);
            String refused = blocked;
            if (length < 0 || refused != null && hello.contains(refused)) {
                near.close();
                return;
            }
            Socket far = new Socket(host, port);
            open.put(near, hello);
            open.put(far, hello);
            far.getOutputStream().write(first, 0, length);
            pump(near, far);
            pump(far, near);
        } catch (IOException e) {
            close(near);
        }
    }

    int port() {
        return listener.getLocalPort();
    }

    /** Drops every connection, as a pulled cable would: no goodbye in either direction. */
    void cut() {
        cut("");
    }

    void cut(String client) {
        open.forEach((socket, hello) -> {
            if (hello.contains(client)) {
                close(socket);
                open.remove(socket);
            }
        });
    }

    void block(boolean on) {
        this.blocked = on ? "" : null;
    }

    void block(String client) {
        this.blocked = client;
    }

    private static void pump(Socket from, Socket to) {
        Thread.ofVirtual().start(() -> {
            try {
                from.getInputStream().transferTo(to.getOutputStream());
            } catch (IOException e) {
                // Cut.
            }
            close(from);
            close(to);
        });
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // Already gone.
        }
    }
}
