package dev.webhookinbox;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@ConfigurationPropertiesScan
@SpringBootApplication
public class WebhookInboxApplication {

    public static void main(String[] args) {
        SpringApplication.run(WebhookInboxApplication.class, args);
    }
}
