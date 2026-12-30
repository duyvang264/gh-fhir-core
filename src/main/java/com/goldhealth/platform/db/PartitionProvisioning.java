package com.goldhealth.platform.db;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.interceptor.executor.InterceptorService;
import ca.uhn.fhir.jpa.api.config.JpaStorageSettings;
import ca.uhn.fhir.jpa.dao.data.IPartitionDao;
import ca.uhn.fhir.jpa.entity.PartitionEntity;
import ca.uhn.fhir.jpa.model.config.PartitionSettings;
import ca.uhn.fhir.jpa.partition.PartitionLookupSvcImpl;
import ca.uhn.fhir.jpa.util.MemoryCacheService;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;

final class PartitionProvisioning {
    static Map<String,Integer> parse(String spec) {
        var tenants = new LinkedHashMap<String,Integer>();
        for (String pair : spec.split(",", -1)) {
            if (!pair.matches("[a-zA-Z0-9_-]{1,200}:[1-9][0-9]*"))
                throw new IllegalArgumentException("Expected NAME:positiveId");
            String[] parts = pair.split(":");
            int id = Integer.parseInt(parts[1]);
            if (tenants.containsValue(id) || tenants.putIfAbsent(parts[0], id) != null)
                throw new IllegalArgumentException("Duplicate partition");
        }
        return tenants;
    }

    // A short-lived native HAPI partition service, without web routes, schedulers or Patient providers.
    static void sync(DataSource source, Map<String,Integer> tenants) {
        var factory = new LocalContainerEntityManagerFactoryBean();
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setDataSource(source);
        factory.setManagedTypes(PersistenceManagedTypes.of(PartitionEntity.class.getName()));
        factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none", "hibernate.search.enabled", false));
        factory.afterPropertiesSet();
        try (var context = new AnnotationConfigApplicationContext()) {
            var emf = factory.getObject();
            var tx = new JpaTransactionManager(emf);
            context.registerBean(JpaTransactionManager.class, () -> tx);
            context.registerBean(FhirContext.class, FhirContext::forR4Cached);
            context.registerBean(PartitionSettings.class, () -> {
                var settings = new PartitionSettings();
                settings.setPartitioningEnabled(true);
                settings.setUnnamedPartitionMode(false);
                return settings;
            });
            context.registerBean(InterceptorService.class, () -> new InterceptorService());
            context.registerBean(MemoryCacheService.class, () -> new MemoryCacheService(new JpaStorageSettings()));
            context.registerBean(IPartitionDao.class, () -> new JpaRepositoryFactory(
                    org.springframework.orm.jpa.SharedEntityManagerCreator.createSharedEntityManager(emf))
                    .getRepository(IPartitionDao.class));
            context.registerBean(PartitionLookupSvcImpl.class);
            context.refresh();
            var service = context.getBean(PartitionLookupSvcImpl.class);
            var sql = new JdbcTemplate(source);
            new TransactionTemplate(tx).executeWithoutResult(status -> {
                var existing = service.listPartitions();
                for (var partition : existing) {
                    if (!partition.getId().equals(tenants.get(partition.getName())))
                        throw new IllegalStateException("Partition manifest conflicts with HAPI");
                }
                var registered = new LinkedHashMap<String,Integer>();
                sql.query("select tenant_id, partition_id from platform.tenant_registry",
                        row -> { registered.put(row.getString(1), row.getInt(2)); });
                for (var entry : registered.entrySet()) {
                    if (existing.stream().noneMatch(p -> p.getName().equals(entry.getKey()) && p.getId().equals(entry.getValue())))
                        throw new IllegalStateException("Registry points to a missing HAPI partition");
                }
                tenants.forEach((name, id) -> {
                    if (existing.stream().noneMatch(p -> p.getName().equals(name))) {
                        service.createPartition(new PartitionEntity().setId(id).setName(name), new SystemRequestDetails());
                    }
                    if (!registered.containsKey(name))
                        sql.update("insert into platform.tenant_registry values (?,?)", name, id);
                });
            });
        } finally {
            factory.destroy();
        }
    }
}
