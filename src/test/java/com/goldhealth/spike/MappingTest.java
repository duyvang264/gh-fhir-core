package com.goldhealth.spike;

import ca.uhn.fhir.jpa.model.entity.ResourceTable;
import com.goldhealth.fhir.R4Foundation;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.search.mapper.orm.Search;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import javax.sql.DataSource;
import static org.junit.jupiter.api.Assertions.*;

class MappingTest {
    @Test
    void disposableDatabaseOnly() {
        String name = "gh_spike_" + "a".repeat(24);
        assertEquals("jdbc:postgresql://127.0.0.1:54321/" + name, PostgresIT.isolatedUrl(name, 54321));
        for (String invalid : new String[]{"postgres", "goldhealth", name + "?currentSchema=public", null}) {
            assertThrows(IllegalArgumentException.class, () -> PostgresIT.isolatedUrl(invalid, 54321));
        }
        assertThrows(IllegalArgumentException.class, () -> PostgresIT.isolatedUrl(name, 0));
    }

    @Test
    void availableMigrationInputs() throws Exception {
        assertTrue(PostgresIT.tasks().size() > 0);
        assertNotNull(getClass().getResource("/db/spike/V1__probe.sql"));
        assertTrue(java.sql.DriverManager.getDriver("jdbc:postgresql://127.0.0.1/spike") instanceof org.postgresql.Driver);
        assertEquals("platform", org.flywaydb.core.Flyway.configure()
                .defaultSchema("platform").locations("classpath:db/spike").getDefaultSchema());
    }

    @Test
    void nativeEntityAndSearchMetadataWithoutDatabase() {
        try (var app = new AnnotationConfigApplicationContext()) {
            app.getEnvironment().setActiveProfiles("spike");
            // No URL, credentials or connection. Any attempt to use JDBC fails.
            app.registerBean(DataSource.class, () -> new DriverManagerDataSource());
            app.register(R4Foundation.class, SpikeJpa.class);
            app.refresh();
            var emf = app.getBean(EntityManagerFactory.class);
            assertNotNull(emf.getMetamodel().entity(ResourceTable.class));
            assertFalse(Search.mapping(emf).allIndexedEntities().isEmpty());
        }
    }
}
