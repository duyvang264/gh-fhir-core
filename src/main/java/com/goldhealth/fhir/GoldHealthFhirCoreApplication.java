package com.goldhealth.fhir;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "com.goldhealth")
public class GoldHealthFhirCoreApplication {

    public static void main(String[] args) {
        SpringApplication.run(GoldHealthFhirCoreApplication.class, args);
    }
}
