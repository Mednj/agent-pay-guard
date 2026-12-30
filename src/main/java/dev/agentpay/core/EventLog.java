package dev.agentpay.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Append-only audit log, and the only storage: the Guard rebuilds its state from it at start-up.
 * Each line is "hash TAB json", where hash = SHA-256(previous hash + json). Editing or removing a line in the
 * middle breaks the chain and the Guard refuses to start.
 */
public final class EventLog implements AutoCloseable {
    private static final String GENESIS = "0".repeat(64);

    private final FileChannel channel;
    private final List<ObjectNode> history = new ArrayList<>();
    private String lastHash = GENESIS;

    public EventLog(Path file) throws IOException {
        channel = FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            lock(file);
            load(file);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /** Events found at start-up. */
    public List<ObjectNode> history() {
        return List.copyOf(history);
    }

    /** Returns only once the event is on disk, so a payment is never started without a trace. */
    public synchronized void append(ObjectNode event) {
        String json = Json.write(event);
        String hash = hash(lastHash, json);
        try {
            long start = channel.size();
            try {
                ByteBuffer line = ByteBuffer.wrap((hash + "\t" + json + "\n").getBytes(StandardCharsets.UTF_8));
                long position = start;
                while (line.hasRemaining()) {
                    position += channel.write(line, position);
                }
                channel.force(true);
            } catch (IOException e) {
                channel.truncate(start);
                throw e;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write the audit log", e);
        }
        lastHash = hash;
    }

    private void lock(Path file) throws IOException {
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null;
        }
        if (lock == null) {
            throw new IOException("Another Guard already uses " + file);
        }
    }

    private void load(Path file) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(Math.toIntExact(channel.size()));
        while (buffer.hasRemaining() && channel.read(buffer, buffer.position()) >= 0) {
            // Keep reading until the whole file is in memory.
        }
        String content = new String(buffer.array(), StandardCharsets.UTF_8);
        int start = 0;
        int number = 1;
        for (int end; (end = content.indexOf('\n', start)) >= 0; start = end + 1, number++) {
            String line = content.substring(start, end);
            int tab = line.indexOf('\t');
            if (tab < 0 || !line.substring(0, tab).equals(hash(lastHash, line.substring(tab + 1)))) {
                throw new IOException("Audit log " + file + " was altered at line " + number);
            }
            history.add(Json.readObject(line.substring(tab + 1)));
            lastHash = line.substring(0, tab);
        }
        if (start < content.length()) {
            // A crash cut the last write short. append() never returned for it, so nothing relied on it.
            channel.truncate(content.substring(0, start).getBytes(StandardCharsets.UTF_8).length);
        }
    }

    private static String hash(String previous, String json) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest((previous + json).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
