package com.goldhealth.platform.db;

import ca.uhn.fhir.jpa.migrate.DriverTypeEnum;
import ca.uhn.fhir.jpa.migrate.HapiMigrator;
import ca.uhn.fhir.jpa.migrate.tasks.HapiFhirJpaMigrationTasks;
import ca.uhn.fhir.util.VersionEnum;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Offline deployment entry point. Never invoked by web startup. */
public final class DatabaseMigration {
    private DatabaseMigration() {}

    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    public static void run(Map<String, String> env) {
        String url = required(env, "GH_DB_URL");
        if (!url.matches("jdbc:postgresql://[a-zA-Z0-9.-]+(:[0-9]+)?/[a-zA-Z0-9_-]+(\\?sslmode=verify-full)?")) {
            throw new IllegalArgumentException("Expected single database URL without credentials");
        }
        if (!url.startsWith("jdbc:postgresql://127.0.0.1:") && !url.endsWith("?sslmode=verify-full"))
            throw new IllegalArgumentException("Remote migration requires verified TLS");
        String base = url + (url.contains("?") ? "&" : "?") + "currentSchema=";
        var hapi = new DriverManagerDataSource(base + "hapi", "gh_hapi_owner", required(env, "GH_HAPI_PASSWORD"));
        var platform = new DriverManagerDataSource(base + "platform", "gh_platform_owner", required(env, "GH_PLATFORM_PASSWORD"));
        var provisioner = new DriverManagerDataSource(base + "hapi", "gh_provisioner", required(env, "GH_PROVISION_PASSWORD"));
        var tenants = PartitionProvisioning.parse(required(env, "GH_PARTITIONS"));
        migrate(hapi, platform, provisioner, tenants);
    }

    public static int migrate(DataSource hapi, DataSource platform, DataSource provisioner, Map<String,Integer> tenants) {
        // Session lock spans both native migration engines, which own separate transactions.
        try (var lock = hapi.getConnection(); var stmt = lock.createStatement();
             var rs = stmt.executeQuery("select pg_try_advisory_lock(10792481)")) {
            if (!rs.next() || !rs.getBoolean(1)) throw new IllegalStateException("Migration already running");
            for (var entry : Map.of("hapi", hapi, "platform", platform).entrySet()) {
                var jdbc = new JdbcTemplate(entry.getValue());
                Boolean valid = jdbc.queryForObject("""
                    select current_setting('server_version_num')::int / 10000 = 17
                    and current_schema = ? and current_user = pg_get_userbyid(nspowner)
                    from pg_namespace where nspname = current_schema
                    """, Boolean.class, entry.getKey());
                if (!Boolean.TRUE.equals(valid)) throw new IllegalStateException("Check schema owner and PostgreSQL version");
            }
            var migrator = new HapiMigrator("HFJ_MIGRATION", hapi, DriverTypeEnum.POSTGRES_9_4);
            migrator.addTasks(new HapiFhirJpaMigrationTasks(Set.of()).getAllTasks(VersionEnum.values()));
            migrator.createMigrationTableIfRequired();
            var result = migrator.migrate();
            if (!result.failedTasks.isEmpty()) throw new IllegalStateException(result.summary());
            new ResourceDatabasePopulator(new ClassPathResource("db/bootstrap/hapi-grants.sql")).execute(hapi);
            var flyway = Flyway.configure().dataSource(platform).schemas("platform").defaultSchema("platform")
                    .createSchemas(false).cleanDisabled(true).locations("classpath:db/platform").load();
            int applied = flyway.migrate().migrationsExecuted;
            PartitionProvisioning.sync(provisioner, tenants);
            return result.changes + applied;
        } catch (SQLException e) {
            throw new IllegalStateException("Migration lock failed", e);
        }
    }
}
