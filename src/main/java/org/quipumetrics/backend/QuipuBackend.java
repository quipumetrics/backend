package org.quipumetrics.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class QuipuBackend {

    public static void main(String[] args) {
        SpringApplication.run(QuipuBackend.class, args);
    }
}
