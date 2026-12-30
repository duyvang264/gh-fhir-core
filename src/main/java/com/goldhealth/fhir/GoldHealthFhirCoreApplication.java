package com.goldhealth.fhir;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "com.goldhealth")
public class GoldHealthFhirCoreApplication {

    public static void main(String[] args) {
        if (args.length == 1 && "migrate".equals(args[0])) {
            com.goldhealth.platform.db.DatabaseMigration.run(System.getenv());
            return;
        }
        SpringApplication.run(GoldHealthFhirCoreApplication.class, args);
    }
}
