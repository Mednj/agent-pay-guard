package dev.agentpay.iso;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;

/** Sends and receives messages over TCP, each preceded by its length in two bytes. */
final class IsoChannel implements AutoCloseable {
    private static final int MAX_LENGTH = 4096;

    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;

    IsoChannel(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new DataInputStream(socket.getInputStream());
        this.out = new DataOutputStream(socket.getOutputStream());
    }

    void send(IsoMessage message) throws IOException {
        byte[] bytes = message.encode();
        byte[] frame = new byte[bytes.length + 2];
        frame[0] = (byte) (bytes.length >> 8);
        frame[1] = (byte) bytes.length;
        System.arraycopy(bytes, 0, frame, 2, bytes.length);
        out.write(frame);
        out.flush();
    }

    IsoMessage receive() throws IOException {
        int length = in.readUnsignedShort();
        if (length > MAX_LENGTH) {
            throw new IOException("Message too long");
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        try {
            return IsoMessage.decode(bytes);
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage());
        }
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
