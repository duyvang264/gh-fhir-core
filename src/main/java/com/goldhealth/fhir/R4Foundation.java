package com.goldhealth.fhir;

import ca.uhn.fhir.jpa.api.config.JpaStorageSettings;
import ca.uhn.fhir.jpa.config.r4.FhirContextR4Config;
import ca.uhn.fhir.jpa.model.config.PartitionSettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(FhirContextR4Config.class)
public class R4Foundation {
    @Bean
    JpaStorageSettings storageSettings() {
        var settings = new JpaStorageSettings();
        // Structured search uses transactional HAPI JPA indexes, never an in-memory Lucene fallback.
        settings.setAllowContainsSearches(true);
        settings.setSuppressUpdatesWithNoChange(false);
        settings.setHistoryCountMode(ca.uhn.fhir.jpa.api.model.HistoryCountModeEnum.COUNT_ACCURATE);
        settings.setDefaultTotalMode(ca.uhn.fhir.rest.api.SearchTotalModeEnum.ACCURATE);
        settings.setReuseCachedSearchResultsForMillis(null);
        settings.setMatchUrlCache(false);
        settings.setExpungeEnabled(false);
        settings.setDeleteEnabled(true);
        settings.setAllowMultipleDelete(false);
        settings.setResourceClientIdStrategy(JpaStorageSettings.ClientIdStrategyEnum.NOT_ALLOWED);
        settings.setResourceServerIdStrategy(JpaStorageSettings.IdStrategyEnum.UUID);
        return settings;
    }

    @Bean
    PartitionSettings partitionSettings() {
        var settings = new PartitionSettings();
        settings.setPartitioningEnabled(true);
        settings.setUnnamedPartitionMode(false);
        settings.setAllowReferencesAcrossPartitions(PartitionSettings.CrossPartitionReferenceMode.NOT_ALLOWED);
        return settings;
    }
}
