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
        if (args.length == 1 && "verify-storage".equals(args[0])) {
            try (var context = new org.springframework.boot.builder.SpringApplicationBuilder(
                    GoldHealthFhirCoreApplication.class).profiles("storage")
                    .web(org.springframework.boot.WebApplicationType.NONE).run()) {
                context.getBean(StorageConfiguration.class);
            }
            return;
        }
        SpringApplication.run(GoldHealthFhirCoreApplication.class, args);
    }
}
