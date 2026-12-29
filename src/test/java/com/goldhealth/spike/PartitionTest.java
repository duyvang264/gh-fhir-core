package com.goldhealth.spike;

import ca.uhn.fhir.interceptor.executor.InterceptorService;
import ca.uhn.fhir.interceptor.model.ReadPartitionIdRequestDetails;
import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.jpa.entity.PartitionEntity;
import ca.uhn.fhir.jpa.partition.IPartitionLookupSvc;
import ca.uhn.fhir.jpa.partition.RequestPartitionHelperSvc;
import ca.uhn.fhir.rest.server.exceptions.ForbiddenOperationException;
import com.goldhealth.fhir.R4Foundation;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.lang.reflect.Proxy;
import static com.goldhealth.spike.SpikeTenant.*;
import static org.junit.jupiter.api.Assertions.*;

class PartitionTest {
    // Stand in for the partition directory only. The HAPI resolver and broadcaster are real.
    static IPartitionLookupSvc directory() {
        return (IPartitionLookupSvc) Proxy.newProxyInstance(IPartitionLookupSvc.class.getClassLoader(),
                new Class<?>[]{IPartitionLookupSvc.class}, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) return method.invoke(PartitionTest.class, args);
                    for (var tenant : SpikeTenant.values()) {
                        if (tenant.name().equals(args[0]) || Integer.valueOf(tenant.id).equals(args[0])) {
                            return new PartitionEntity().setName(tenant.name()).setId(tenant.id);
                        }
                    }
                    throw new IllegalArgumentException(method.getName());
                });
    }

    @Test
    void systemScopeAndRealPartitionHooks() {
        try (var app = new AnnotationConfigApplicationContext()) {
            app.registerBean(IPartitionLookupSvc.class, PartitionTest::directory);
            app.register(R4Foundation.class, RequestPartitionHelperSvc.class, InterceptorService.class);
            app.refresh();
            var hooks = app.getBean(InterceptorService.class);
            var identity = new ServletIdentity(ALPHA);
            hooks.registerInterceptor(identity);
            var guard = new Guard();
            hooks.registerInterceptor(guard);
            var helper = app.getBean(RequestPartitionHelperSvc.class);
            var read = ReadPartitionIdRequestDetails.forRead(new IdType("Patient", "synthetic"));
            for (var tenant : SpikeTenant.values()) {
                assertEquals(tenant.id, helper.determineReadPartitionForRequest(tenant.request(), read)
                        .getFirstPartitionIdOrNull());
                assertEquals(tenant.id, helper.determineCreatePartitionForRequest(tenant.request(),
                        new Patient(), "Patient").getFirstPartitionIdOrNull());
            }
            assertEquals(0, identity.calls);
            assertEquals(4, guard.selections);
            var servlet = new ca.uhn.fhir.rest.server.servlet.ServletRequestDetails();
            assertEquals(ALPHA.id, helper.determineReadPartitionForRequest(servlet, read)
                    .getFirstPartitionIdOrNull());
            assertEquals(1, identity.calls);
            assertEquals(5, guard.selections);
            var forged = ALPHA.request().setRequestPartitionId(BETA.request().getRequestPartitionId());
            assertThrows(ForbiddenOperationException.class, () -> helper.determineReadPartitionForRequest(forged, read));
            assertThrows(ForbiddenOperationException.class, () ->
                    helper.determineCreatePartitionForRequest(forged, new Patient(), "Patient"));
            forged.setRequestPartitionId(RequestPartitionId.allPartitions());
            assertThrows(ForbiddenOperationException.class, () -> helper.determineReadPartitionForRequest(forged, read));
        }
    }
}
