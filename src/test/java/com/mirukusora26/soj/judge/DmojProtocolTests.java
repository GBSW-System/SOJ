package com.mirukusora26.soj.judge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DmojProtocolTests {
    @Test
    void acceptsOneJsonObjectAndRejectsAmbiguousFrames() throws IOException {
        assertThat(protocol("{\"name\":\"ping\"}").receive().path("name").asString()).isEqualTo("ping");
        for (String malformed : new String[]{
                "{\"name\":\"ping\",\"name\":\"pong\"}", "{\"name\":\"ping\"} {}"}) {
            assertThatThrownBy(() -> protocol(malformed).receive())
                    .isInstanceOf(IOException.class).hasMessage("Invalid DMOJ JSON");
        }
    }

    private static DmojProtocol protocol(String json) throws IOException {
        var compressed = new ByteArrayOutputStream();
        try (var zlib = new DeflaterOutputStream(compressed)) {
            zlib.write(json.getBytes(StandardCharsets.UTF_8));
        }
        var frame = new ByteArrayOutputStream();
        try (var bytes = new DataOutputStream(frame)) {
            bytes.writeInt(compressed.size());
            compressed.writeTo(bytes);
        }
        var socket = mock(Socket.class);
        when(socket.getInputStream()).thenReturn(new ByteArrayInputStream(frame.toByteArray()));
        when(socket.getOutputStream()).thenReturn(new ByteArrayOutputStream());
        return new DmojProtocol(socket, JsonMapper.builder().build());
    }
}
