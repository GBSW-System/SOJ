package com.mirukusora26.soj.judge;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/** DMOJ v5 uses a big-endian length, followed by zlib-compressed UTF-8 JSON. */
final class DmojProtocol {
    private static final int MAX_FRAME_BYTES = 1_048_576;
    private static final int MAX_JSON_BYTES = 2_097_152;

    private final DataInputStream input;
    private final DataOutputStream output;
    private final ObjectMapper mapper;
    private final ObjectReader packetReader;

    DmojProtocol(Socket socket, ObjectMapper mapper) throws IOException {
        this.input = new DataInputStream(socket.getInputStream());
        this.output = new DataOutputStream(socket.getOutputStream());
        this.mapper = mapper;
        this.packetReader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    JsonNode receive() throws IOException {
        int length = input.readInt();
        if (length < 1 || length > MAX_FRAME_BYTES) {
            throw new IOException("Invalid DMOJ frame length");
        }
        byte[] frame = new byte[length];
        input.readFully(frame);
        try {
            JsonNode packet = packetReader.readTree(inflate(frame));
            if (packet == null || !packet.isObject() || !packet.path("name").isString()) {
                throw new IOException("Invalid DMOJ packet structure");
            }
            return packet;
        } catch (JacksonException ignored) {
            throw new IOException("Invalid DMOJ JSON");
        }
    }

    private static byte[] inflate(byte[] frame) throws IOException {
        Inflater inflater = new Inflater();
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        try {
            inflater.setInput(frame);
            while (!inflater.finished()) {
                int count = inflater.inflate(buffer);
                if ((count == 0 && !inflater.finished()) || decoded.size() + count > MAX_JSON_BYTES) {
                    throw new IOException("Invalid DMOJ compressed payload");
                }
                decoded.write(buffer, 0, count);
            }
            if (inflater.getRemaining() != 0) {
                throw new IOException("Invalid DMOJ frame trailer");
            }
            return decoded.toByteArray();
        } catch (DataFormatException ignored) {
            throw new IOException("Invalid DMOJ compression");
        } finally {
            inflater.end();
        }
    }

    void send(Map<String, ?> packet) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DeflaterOutputStream stream = new DeflaterOutputStream(compressed)) {
            stream.write(mapper.writeValueAsBytes(packet));
        }
        byte[] frame = compressed.toByteArray();
        if (frame.length > MAX_FRAME_BYTES) {
            throw new IOException("DMOJ frame exceeds the size limit");
        }
        output.writeInt(frame.length);
        output.write(frame);
        output.flush();
    }
}
