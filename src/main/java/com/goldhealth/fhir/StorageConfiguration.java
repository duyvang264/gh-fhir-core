package com.goldhealth.fhir;

import ca.uhn.fhir.batch2.api.IJobPersistence;
import ca.uhn.fhir.batch2.jobs.config.BatchCommonCtx;
import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.api.config.JpaStorageSettings;
import ca.uhn.fhir.jpa.api.config.ThreadPoolFactoryConfig;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.batch2.JpaBatch2Config;
import ca.uhn.fhir.jpa.config.HapiJpaConfig;
import ca.uhn.fhir.jpa.config.r4.JpaR4Config;
import ca.uhn.fhir.jpa.config.util.HapiEntityManagerFactoryUtil;
import ca.uhn.fhir.jpa.subscription.channel.config.SubscriptionChannelConfig;
import ca.uhn.fhir.jpa.subscription.channel.impl.RetryPolicyProvider;
import ca.uhn.fhir.jpa.validation.JpaValidationSupportChain;
import ca.uhn.fhir.rest.server.util.ISearchParamRegistry;
import com.goldhealth.platform.db.MrnAllocator;
import com.zaxxer.hikari.HikariDataSource;
import java.util.Map;
import javax.sql.DataSource;
import org.hl7.fhir.common.hapi.validation.support.ValidationSupportChain.CacheConfiguration;
import org.hl7.fhir.r4.model.Patient;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@Profile("storage")
@Import({HapiJpaConfig.class, JpaR4Config.class, ThreadPoolFactoryConfig.class,
        JpaBatch2Config.class, SubscriptionChannelConfig.class, BatchCommonCtx.class})
class StorageConfiguration {
    // addValidationSupport invalidates every module during @PostConstruct.
    // TermReadSvcImpl then looks up this same chain. Do the initial invalidation
    // once the native chain is published, keeping later invalidations unchanged.
    static final class StorageValidationChain extends JpaValidationSupportChain implements SmartInitializingSingleton {
        private volatile boolean ready;

        StorageValidationChain(FhirContext context, CacheConfiguration cache) {
            super(context, cache);
        }

        @Override
        public void invalidateCaches() {
            if (ready) super.invalidateCaches();
        }

        @Override
        public void afterSingletonsInstantiated() {
            ready = true;
            invalidateCaches();
        }
    }

    @Bean
    static BeanFactoryPostProcessor storageBootstrap() {
        return beans -> {
            var registry = (AbstractBeanDefinition) beans.getBeanDefinition("searchParamRegistry");
            registry.setInstanceSupplier(() -> new PatientSearchParameters(
                    beans.getBean(ca.uhn.fhir.jpa.searchparam.registry.SearchParameterCanonicalizer.class)));
            var definition = (AbstractBeanDefinition) beans.getBeanDefinition("myJpaValidationSupportChain");
            definition.setInstanceSupplier(() -> new StorageValidationChain(
                    beans.getBean(FhirContext.class), beans.getBean(CacheConfiguration.class)));
        };
    }

    // HAPI 8.2 self-injects the first two factory products. The matcher and
    // registry also depend on each other. Defer only these injection edges.
    @Bean
    @Primary
    IJobPersistence lazyJobPersistence(@Lazy @Qualifier("batch2JobInstancePersister") IJobPersistence target) {
        return target;
    }

    @Bean
    @Primary
    RetryPolicyProvider lazyRetryPolicy(@Lazy @Qualifier("retryPolicyProvider") RetryPolicyProvider target) {
        return target;
    }

    @Bean
    @Primary
    ISearchParamRegistry lazySearchRegistry(@Lazy @Qualifier("searchParamRegistry") ISearchParamRegistry target) {
        return target;
    }

    @Bean
    LocalContainerEntityManagerFactoryBean entityManagerFactory(ConfigurableListableBeanFactory beans,
            FhirContext context, JpaStorageSettings settings, DataSource source) {
        var sql = new JdbcTemplate(source);
        // Pinned first-install history from HAPI 8.2.0, reviewed again on upgrade.
        var compatible = sql.queryForObject("""
                select current_schema = 'hapi' and current_user = 'gh_runtime'
                and current_setting('server_version_num')::int / 10000 = 17
                and (select array_agg(version::text order by version) = array['1','2','3','4'] and bool_and(success)
                     from platform.flyway_schema_history)
                and (select bool_and(success) and count(*) = 729 and max(version) = '8.2.0.20250408.1'
                     from hapi."HFJ_MIGRATION")
                and to_regclass('hapi.hfj_resource') is not null
                and to_regclass('platform.tenant_membership') is not null
                and to_regclass('platform.gh_audit_event') is not null
                and to_regprocedure('platform.next_mrn(integer)') is not null
                and exists(select 1 from platform.tenant_registry)
                and not exists(select 1 from platform.tenant_registry t full join hapi.hfj_partition p
                    on p.part_id=t.partition_id and p.part_name=t.tenant_id
                    where t.tenant_id is null or p.part_id is null)
                """, Boolean.class);
        if (!Boolean.TRUE.equals(compatible)) throw new IllegalStateException("Incompatible storage baseline");
        var factory = HapiEntityManagerFactoryUtil.newEntityManagerFactory(beans, context, settings);
        factory.setDataSource(source);
        factory.setJpaPropertyMap(Map.of(
                "hibernate.dialect", "ca.uhn.fhir.jpa.model.dialect.HapiFhirPostgresDialect",
                "hibernate.default_schema", "hapi",
                "hibernate.hbm2ddl.auto", "none",
                "hibernate.search.enabled", false));
        return factory;
    }

    @Bean
    MrnAllocator mrnAllocator(DataSource source) {
        return new MrnAllocator(source);
    }

    @Bean
    ApplicationRunner verifyStorage(DaoRegistry registry, JpaStorageSettings settings,
            Map<String, DataSource> sources, Map<String, PlatformTransactionManager> managers) {
        return args -> {
            if (sources.size() != 1 || managers.size() != 1
                    || !(sources.values().iterator().next() instanceof HikariDataSource pool)
                    || !(managers.values().iterator().next() instanceof JpaTransactionManager jpa)
                    || jpa.getDataSource() != pool || settings.isExpungeEnabled()
                    || registry.getResourceDao(Patient.class) == null) {
                throw new IllegalStateException("Unexpected storage configuration");
            }
        };
    }
}
