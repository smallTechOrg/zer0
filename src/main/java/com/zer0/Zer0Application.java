package com.zer0;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class Zer0Application {

    public static void main(String[] args) {
        SpringApplication.run(Zer0Application.class, args);
    }
}
