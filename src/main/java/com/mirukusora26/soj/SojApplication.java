package com.mirukusora26.soj;

import com.mirukusora26.sbe.starter.LoopbackHttpPolicy;
import com.mirukusora26.sbe.starter.SubBackend;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@Import(LoopbackHttpPolicy.class)
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class SojApplication {

    public static void main(String[] args) {
        SpringApplication.run(SojApplication.class, args);
    }

    @Bean
    SubBackend subBackend() {
        return new SubBackend("soj");
    }
}
