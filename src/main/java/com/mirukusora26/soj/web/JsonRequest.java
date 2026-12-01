package com.mirukusora26.soj.web;

import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

public final class JsonRequest {
    private JsonRequest() {}

    public static <T> T read(ObjectMapper mapper, InputStream input, int maxBytes, Class<T> type) throws IOException {
        byte[] bytes = input.readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "요청 본문이 너무 큽니다.");
        }
        try {
            T value = mapper.readerFor(type)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(bytes);
            if (value != null) {
                return value;
            }
        } catch (JacksonException ignored) {
            // 파서 예외에는 제출 소스나 비공개 테스트 데이터가 포함될 수 있다.
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "요청 본문의 JSON 형식을 확인하세요.");
    }
}
