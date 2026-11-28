package com.example.busbooking.gateway.support;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A loopback TCP relay to a target address that can be cut at once: {@link #cut()} closes every
 * relayed connection and the listening socket, so connected clients see the connection end and new
 * connections are refused until {@link #resume()}. Used to make a Redis that the gateway already
 * talks to go away.
 */
public final class TcpProxy {

    private final int port;
    private final String targetHost;
    private final int targetPort;
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final AtomicInteger accepted = new AtomicInteger();
    private volatile ServerSocket server;

    private TcpProxy(ServerSocket server, String targetHost, int targetPort) {
        this.server = server;
        this.port = server.getLocalPort();
        this.targetHost = targetHost;
        this.targetPort = targetPort;
    }

    public static TcpProxy start(String targetHost, int targetPort) {
        try {
            TcpProxy proxy = new TcpProxy(new ServerSocket(0, 50, InetAddress.getLoopbackAddress()),
                    targetHost, targetPort);
            proxy.startAcceptor();
            return proxy;
        }
        catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public int port() {
        return port;
    }

    /** Connections accepted so far. */
    public int acceptedConnections() {
        return accepted.get();
    }

    /** Closes the listening socket and every relayed connection, in both directions. */
    public void cut() {
        try {
            server.close();
        }
        catch (IOException ignored) {
            // already closed
        }
        for (Socket socket : sockets) {
            try {
                socket.close();
            }
            catch (IOException ignored) {
                // already closed
            }
        }
    }

    /** Listens again on the same port after {@link #cut()}, so clients can reconnect. */
    public void resume() {
        try {
            ServerSocket again = new ServerSocket();
            again.setReuseAddress(true);
            again.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 50);
            server = again;
            startAcceptor();
        }
        catch (IOException ex) {
            throw new IllegalStateException("cannot listen again on port " + port, ex);
        }
    }

    private void startAcceptor() {
        ServerSocket listening = server;
        Thread acceptor = new Thread(() -> acceptLoop(listening), "tcp-proxy");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    private void acceptLoop(ServerSocket server) {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                Socket target = new Socket(targetHost, targetPort);
                sockets.add(client);
                sockets.add(target);
                accepted.incrementAndGet();
                pipe(client, target);
                pipe(target, client);
            }
            catch (IOException ex) {
                // closed by cut(), or the target refused: the client connection is dropped
            }
        }
    }

    private void pipe(Socket from, Socket to) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[8192];
            try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            }
            catch (IOException ignored) {
                // one side closed
            }
            finally {
                try {
                    from.close();
                    to.close();
                }
                catch (IOException ignored) {
                    // already closed
                }
            }
        }, "tcp-proxy-pipe");
        thread.setDaemon(true);
        thread.start();
    }
}
