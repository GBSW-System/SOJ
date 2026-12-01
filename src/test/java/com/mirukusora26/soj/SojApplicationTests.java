package com.mirukusora26.soj;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {"server.address=127.0.0.1", "sbe.core.allow-loopback-http=true"})
class SojApplicationTests {

    @Test
    void contextLoads() {
    }

}
