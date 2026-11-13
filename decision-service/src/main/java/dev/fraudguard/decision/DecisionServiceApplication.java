package dev.fraudguard.decision;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class DecisionServiceApplication {
  public static void main(String[] args) {
    SpringApplication.run(DecisionServiceApplication.class, args);
  }
}
