package com.smg.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "com.smg")
public class SmgApplication {
  public static void main(String[] args) {
    SpringApplication.run(SmgApplication.class, args);
  }
}
