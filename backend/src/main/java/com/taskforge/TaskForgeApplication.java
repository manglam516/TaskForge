package com.taskforge;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TaskForgeApplication {
    public static void main(String[] args) {
        SpringApplication.run(TaskForgeApplication.class, args);
    }
}
