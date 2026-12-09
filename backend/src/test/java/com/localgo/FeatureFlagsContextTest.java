package com.localgo;

import com.google.cloud.firestore.Firestore;
import com.google.firebase.auth.FirebaseAuth;
import com.localgo.config.FirebaseConfig;
import com.localgo.seed.DataSeeder;
import com.localgo.service.BookingService;
import com.localgo.service.DispatchService;
import com.localgo.service.ProviderStatsService;
import com.localgo.service.StuckBookingMonitorService;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Scheduled;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "app.firebase.project-id=localgo-test-emulator",
        "app.dispatch.enabled=false",
        "app.stuck-monitor.enabled=false",
        "app.provider-stats.enabled=false",
        "app.seed.enabled=false"
})
class FeatureFlagsContextTest {

    @MockBean
    private FirebaseConfig firebaseConfig;

    @MockBean
    private Firestore firestore;

    @MockBean
    private FirebaseAuth firebaseAuth;

    @Autowired
    private ApplicationContext applicationContext;

    @Test
    void contextStartsWithDormantSchedulersDisabledAndOnlyBookingExpiryScheduled() {
        assertTrue(applicationContext.getBeansOfType(DispatchService.class).isEmpty(),
                "DispatchService must not be registered when app.dispatch.enabled=false");
        assertTrue(applicationContext.getBeansOfType(StuckBookingMonitorService.class).isEmpty(),
                "StuckBookingMonitorService must not be registered when app.stuck-monitor.enabled=false");
        assertTrue(applicationContext.getBeansOfType(ProviderStatsService.class).isEmpty(),
                "ProviderStatsService must not be registered when app.provider-stats.enabled=false");
        assertTrue(applicationContext.getBeansOfType(DataSeeder.class).isEmpty(),
                "DataSeeder must not be registered when app.seed.enabled=false");

        assertNotNull(applicationContext.getBean(BookingService.class));

        List<String> scheduledMethods = new ArrayList<>();
        for (String beanName : applicationContext.getBeanDefinitionNames()) {
            Object bean;
            try {
                bean = applicationContext.getBean(beanName);
            } catch (Exception e) {
                continue;
            }
            Class<?> targetClass = AopUtils.getTargetClass(bean);
            for (Method method : targetClass.getDeclaredMethods()) {
                if (AnnotatedElementUtils.hasAnnotation(method, Scheduled.class)) {
                    scheduledMethods.add(targetClass.getSimpleName() + "." + method.getName());
                }
            }
        }

        assertEquals(List.of("BookingService.expireStaleRequestedBookings"), scheduledMethods,
                "Only BookingService.expireStaleRequestedBookings should be @Scheduled when feature flags are off");
    }
}
