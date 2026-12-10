package com.hotel.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class BeProjectApplication {

    public static void main(String[] args) {
        SpringApplication.run(BeProjectApplication.class, args);
    }
}
