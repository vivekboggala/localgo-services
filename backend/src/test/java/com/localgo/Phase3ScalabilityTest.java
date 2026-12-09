package com.localgo;

import com.google.api.core.ApiFutures;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.Transaction;
import com.google.cloud.firestore.WriteResult;
import com.google.firebase.auth.FirebaseAuth;
import com.localgo.config.FirebaseConfig;
import com.localgo.dto.response.BookingResponse;
import com.localgo.enums.BookingStatus;
import com.localgo.enums.NotificationType;
import com.localgo.exception.RateLimitExceededException;
import com.localgo.model.BookingDoc;
import com.localgo.model.ProviderDoc;
import com.localgo.service.AuthRateLimiterService;
import com.localgo.service.AuthRateLimiterService.LimitType;
import com.localgo.service.BookingService;
import com.localgo.service.NotificationService;
import com.localgo.service.ProviderDashboardService;
import com.localgo.service.ProviderService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Date;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "app.firebase.project-id=localgo-test-emulator",
        "app.dispatch.enabled=false",
        "app.stuck-monitor.enabled=false",
        "app.provider-stats.enabled=false",
        "app.seed.enabled=false"
})
@AutoConfigureMockMvc
class Phase3ScalabilityTest {

    @MockBean
    private FirebaseConfig firebaseConfig;

    @MockBean
    private Firestore firestore;

    @MockBean
    private FirebaseAuth firebaseAuth;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void twoClientIpsBehindProxyGetSeparateRateLimitBuckets() {
        AuthRateLimiterService limiter = new AuthRateLimiterService();

        MockHttpServletRequest reqClientA = new MockHttpServletRequest();
        reqClientA.setRemoteAddr("10.0.0.5"); // Render internal proxy IP
        reqClientA.addHeader("X-Forwarded-For", "203.0.113.10, 10.0.0.5");

        MockHttpServletRequest reqClientB = new MockHttpServletRequest();
        reqClientB.setRemoteAddr("10.0.0.5"); // Same Render proxy IP
        reqClientB.addHeader("X-Forwarded-For", "203.0.113.11, 10.0.0.5");

        // Exhaust IP bucket for client A (12 requests for OTP_SEND) using distinct emails
        for (int i = 0; i < 12; i++) {
            limiter.checkLimit(reqClientA, "user" + i + "@example.com", LimitType.OTP_SEND);
        }
        assertThrows(RateLimitExceededException.class,
                () -> limiter.checkLimit(reqClientA, "extra@example.com", LimitType.OTP_SEND));

        // Client B behind the same proxy still has its own fresh bucket
        assertDoesNotThrow(() -> limiter.checkLimit(reqClientB, "clientb@example.com", LimitType.OTP_SEND));
    }

    @Test
    void presenceWritesGoToProviderPresenceAndDebounceWithin45sAndExpireAt90s() throws Exception {
        Firestore mockDb = mock(Firestore.class);
        CollectionReference provCol = mock(CollectionReference.class);
        CollectionReference presCol = mock(CollectionReference.class);
        DocumentReference provRef = mock(DocumentReference.class);
        DocumentReference presRef = mock(DocumentReference.class);
        DocumentSnapshot provSnap = mock(DocumentSnapshot.class);
        DocumentSnapshot presSnap = mock(DocumentSnapshot.class);

        when(mockDb.collection("providers")).thenReturn(provCol);
        when(mockDb.collection("provider_presence")).thenReturn(presCol);
        when(provCol.document("prov-1")).thenReturn(provRef);
        when(presCol.document("prov-1")).thenReturn(presRef);
        when(provRef.get()).thenReturn(ApiFutures.immediateFuture(provSnap));
        when(presRef.get()).thenReturn(ApiFutures.immediateFuture(presSnap));
        when(provSnap.exists()).thenReturn(true);
        when(presRef.set(anyMap())).thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)));

        ProviderService ps = new ProviderService(mockDb);
        BookingService bs = new BookingService(mockDb);
        ProviderDashboardService pds = new ProviderDashboardService(mockDb, bs, ps);

        // Fresh presence write within 45s with unchanged state should be debounced (0 writes)
        long tenSecondsAgo = System.currentTimeMillis() - 10_000L;
        when(presSnap.exists()).thenReturn(true);
        when(presSnap.contains("available")).thenReturn(true);
        when(presSnap.getBoolean("available")).thenReturn(true);
        when(presSnap.contains("manualOffline")).thenReturn(true);
        when(presSnap.getBoolean("manualOffline")).thenReturn(false);
        when(presSnap.contains("lastActiveAt")).thenReturn(true);
        when(presSnap.getLong("lastActiveAt")).thenReturn(tenSecondsAgo);

        assertTrue(pds.updatePresence("prov-1", true, false));
        verify(presRef, never()).set(anyMap());
        verify(provRef, never()).update(anyMap());

        // Stale timestamp (50s old) writes ONLY to provider_presence
        when(presSnap.getLong("lastActiveAt")).thenReturn(System.currentTimeMillis() - 50_000L);
        assertTrue(pds.updatePresence("prov-1", true, false));
        verify(presRef, times(1)).set(anyMap());
        verify(provRef, never()).update(anyMap());

        // Server-side availability drops off after 150s default TTL without extra writes
        ProviderDoc doc = ProviderDoc.builder().id("prov-1").available(true).manualOffline(false).build();
        when(presSnap.getLong("lastActiveAt")).thenReturn(System.currentTimeMillis() - 30_000L);
        assertTrue(ps.isEffectivelyAvailable(doc));

        when(presSnap.getLong("lastActiveAt")).thenReturn(System.currentTimeMillis() - 155_000L);
        assertFalse(ps.isEffectivelyAvailable(doc));
    }

    @Test
    void lazyExpiryTransitionsStaleRequestedBookingOnRead() throws Exception {
        Firestore mockDb = mock(Firestore.class);
        NotificationService notifSvc = mock(NotificationService.class);
        BookingService bs = new BookingService(mockDb, notifSvc);

        CollectionReference bookingsCol = mock(CollectionReference.class);
        DocumentReference bRef = mock(DocumentReference.class);
        DocumentSnapshot bSnap = mock(DocumentSnapshot.class);
        Transaction tx = mock(Transaction.class);

        BookingDoc stale = BookingDoc.builder()
                .id("b-stale-read")
                .customerId("cust-1")
                .providerId("prov-1")
                .serviceName("Electrician")
                .status(BookingStatus.REQUESTED.name())
                .amount(24900L)
                .createdAt(new Date(System.currentTimeMillis() - 12 * 60_000L))
                .build();

        when(mockDb.collection("bookings")).thenReturn(bookingsCol);
        when(bookingsCol.document("b-stale-read")).thenReturn(bRef);
        when(bRef.get()).thenReturn(ApiFutures.immediateFuture(bSnap));
        when(bSnap.exists()).thenReturn(true);
        when(bSnap.toObject(BookingDoc.class)).thenReturn(stale);
        when(mockDb.runTransaction(any())).thenAnswer(inv -> {
            Transaction.Function<?> fn = inv.getArgument(0);
            return ApiFutures.immediateFuture(fn.updateCallback(tx));
        });
        when(tx.get(bRef)).thenReturn(ApiFutures.immediateFuture(bSnap));

        BookingResponse resp = bs.getBookingById("b-stale-read", "cust-1");
        assertEquals(BookingStatus.EXPIRED, resp.getStatus());
        verify(tx).set(eq(bRef), any(BookingDoc.class));
        verify(notifSvc).createNotification(eq("cust-1"), eq(NotificationType.BOOKING_EXPIRED), anyString(), anyString(), eq("b-stale-read"));
    }

    @Test
    void actuatorExposesOnlyHealthWithoutDetails() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components").doesNotExist());

        mockMvc.perform(get("/actuator/env"))
                .andExpect(status().isUnauthorized());
    }
}
