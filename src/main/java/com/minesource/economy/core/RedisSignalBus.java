package com.minesource.economy.core;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Optional Redis Pub/Sub wake-up transport. SQL outbox rows remain authoritative:
 * dropped, duplicated, or delayed Redis messages cannot lose an economic operation.
 */
final class RedisSignalBus implements Closeable {
    private final SourceEconomyPlugin plugin;
    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int database;
    private final boolean tls;
    private final String channel;
    private final Runnable onSignal;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Socket subscriberSocket;
    private volatile Socket publisherSocket;
    private InputStream publisherInput;
    private OutputStream publisherOutput;
    private Thread subscriberThread;

    RedisSignalBus(SourceEconomyPlugin plugin, Runnable onSignal) {
        this.plugin = plugin;
        this.onSignal = onSignal;
        this.host = plugin.getConfig().getString("database.redis.host", "127.0.0.1");
        int configuredPort = plugin.getConfig().getInt("database.redis.port", 6379);
        this.port = configuredPort;
        this.username = plugin.getConfig().getString("database.redis.username", "");
        this.password = plugin.getConfig().getString("database.redis.password", "");
        int configuredDatabase = plugin.getConfig().getInt("database.redis.database", 0);
        this.database = configuredDatabase;
        this.tls = plugin.getConfig().getBoolean("database.redis.tls", false);
        this.channel = plugin.getConfig().getString("database.redis.channel", "sourceeconomy:cluster");
        if (host == null || host.isBlank() || host.length() > 255
                || host.chars().anyMatch(ch -> Character.isWhitespace(ch))
                || configuredPort < 1 || configuredPort > 65535
                || configuredDatabase < 0 || configuredDatabase > 15
                || username != null && username.length() > 256
                || password != null && password.length() > 1024
                || channel == null || !channel.matches("[A-Za-z0-9:_-]{1,128}")) {
            throw new IllegalArgumentException("Invalid Redis signal configuration");
        }
    }

    void start() {
        if (!running.compareAndSet(false, true)) return;
        subscriberThread = new Thread(this::subscribeLoop, "SourceEconomy-Redis-Subscriber");
        subscriberThread.setDaemon(true);
        subscriberThread.start();
    }

    synchronized void publish(String eventId) throws IOException {
        if (!running.get() || eventId == null || eventId.isBlank() || eventId.length() > 128) return;
        try {
            ensurePublisher();
            writeCommand(publisherOutput, "PUBLISH", channel, eventId);
            Object response = readResponse(publisherInput);
            if (!(response instanceof Long)) throw new IOException("Unexpected Redis PUBLISH response");
        } catch (IOException failure) {
            closePublisher();
            throw failure;
        }
    }

    private void ensurePublisher() throws IOException {
        if (publisherSocket != null && !publisherSocket.isClosed() && publisherSocket.isConnected()) return;
        closePublisher();
        Socket socket = openSocket(3_000);
        try {
            socket.setSoTimeout(3_000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            authenticate(in, out);
            publisherSocket = socket;
            publisherInput = in;
            publisherOutput = out;
        } catch (IOException | RuntimeException failure) {
            try { socket.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            if (failure instanceof IOException ioFailure) throw ioFailure;
            throw failure;
        }
    }

    private void closePublisher() {
        Socket socket = publisherSocket;
        publisherSocket = null;
        publisherInput = null;
        publisherOutput = null;
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void subscribeLoop() {
        long delay = 1_000L;
        while (running.get()) {
            try (Socket socket = openSocket(5_000)) {
                subscriberSocket = socket;
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                authenticate(in, out);
                writeCommand(out, "SUBSCRIBE", channel);
                readResponse(in);
                socket.setSoTimeout(0);
                delay = 1_000L;
                while (running.get()) {
                    Object response = readResponse(in);
                    if (response instanceof List<?> parts && parts.size() >= 3
                            && "message".equals(parts.get(0)) && channel.equals(parts.get(1))) {
                        try { onSignal.run(); }
                        catch (RuntimeException failure) {
                            plugin.getLogger().log(Level.WARNING, "Redis wake-up callback failed", failure);
                        }
                    }
                }
            } catch (IOException failure) {
                if (running.get()) {
                    plugin.getLogger().log(Level.FINE, "Redis Pub/Sub disconnected; SQL outbox polling remains active.", failure);
                }
            } finally {
                subscriberSocket = null;
            }
            if (running.get()) {
                try { Thread.sleep(delay); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                delay = Math.min(30_000L, delay * 2L);
            }
        }
    }

    private Socket openSocket(int timeoutMillis) throws IOException {
        Socket socket = tls ? SSLSocketFactory.getDefault().createSocket() : new Socket();
        socket.connect(new InetSocketAddress(host, port), 3_000);
        socket.setSoTimeout(5_000);
        if (socket instanceof SSLSocket ssl) {
            javax.net.ssl.SSLParameters parameters = ssl.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(parameters);
            ssl.startHandshake();
        }
        socket.setKeepAlive(true);
        socket.setSoTimeout(timeoutMillis);
        return socket;
    }

    private void authenticate(InputStream in, OutputStream out) throws IOException {
        if (password != null && !password.isEmpty()) {
            if (username != null && !username.isBlank()) writeCommand(out, "AUTH", username, password);
            else writeCommand(out, "AUTH", password);
            readResponse(in);
        }
        if (database > 0) {
            writeCommand(out, "SELECT", Integer.toString(database));
            readResponse(in);
        }
    }

    private static void writeCommand(OutputStream out, String... args) throws IOException {
        out.write(("*" + args.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (String arg : args) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            out.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(bytes);
            out.write('\r');
            out.write('\n');
        }
        out.flush();
    }

    private static Object readResponse(InputStream in) throws IOException {
        return readResponse(in, 0);
    }

    private static Object readResponse(InputStream in, int depth) throws IOException {
        if (depth > 8) throw new IOException("Redis response nesting exceeds 8 levels");
        int marker = in.read();
        if (marker < 0) throw new IOException("Redis connection closed");
        String line = readLine(in);
        return switch (marker) {
            case '+' -> line;
            case '-' -> throw new IOException("Redis error: " + line);
            case ':' -> parseLong(line);
            case '$' -> {
                int length = parseInt(line);
                if (length == -1) yield null;
                if (length < -1) throw new IOException("Invalid Redis bulk response length");
                if (length > 1_048_576) throw new IOException("Redis bulk response exceeds 1 MiB");
                byte[] bytes = in.readNBytes(length);
                if (bytes.length != length || in.read() != '\r' || in.read() != '\n') {
                    throw new IOException("Invalid Redis bulk response");
                }
                yield new String(bytes, StandardCharsets.UTF_8);
            }
            case '*' -> {
                int count = parseInt(line);
                if (count == -1) yield null;
                if (count < -1) throw new IOException("Invalid Redis array response length");
                if (count > 1024) throw new IOException("Redis array response exceeds 1024 elements");
                List<Object> values = new ArrayList<>(count);
                for (int i = 0; i < count; i++) values.add(readResponse(in, depth + 1));
                yield values;
            }
            default -> throw new IOException("Unsupported Redis response marker: " + marker);
        };
    }

    private static int parseInt(String value) throws IOException {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException invalid) { throw new IOException("Invalid Redis integer response", invalid); }
    }

    private static long parseLong(String value) throws IOException {
        try { return Long.parseLong(value); }
        catch (NumberFormatException invalid) { throw new IOException("Invalid Redis integer response", invalid); }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
        int previous = -1;
        for (;;) {
            int current = in.read();
            if (current < 0) throw new IOException("Unexpected end of Redis response");
            if (previous == '\r' && current == '\n') {
                byte[] value = bytes.toByteArray();
                return new String(value, 0, Math.max(0, value.length - 1), StandardCharsets.UTF_8);
            }
            bytes.write(current);
            previous = current;
            if (bytes.size() > 16_384) throw new IOException("Redis response line exceeds limit");
        }
    }

    @Override
    public void close() {
        running.set(false);
        Socket socket = subscriberSocket;
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
        }
        if (subscriberThread != null) subscriberThread.interrupt();
        Socket publisher = publisherSocket;
        if (publisher != null) {
            try { publisher.close(); } catch (IOException ignored) {}
        }
        synchronized (this) { closePublisher(); }
    }
}
