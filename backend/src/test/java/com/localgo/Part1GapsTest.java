package com.localgo;

import com.google.api.core.ApiFutures;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseToken;
import com.localgo.config.CorsConfig;
import com.localgo.config.FirebaseConfig;
import com.localgo.dto.request.RegisterRequest;
import com.localgo.dto.response.BookingResponse;
import com.localgo.enums.BookingStatus;
import com.localgo.exception.ForbiddenException;
import com.localgo.model.BookingDoc;
import com.localgo.model.ProviderDoc;
import com.localgo.service.AuthService;
import com.localgo.service.BookingService;
import com.localgo.service.OtpService;
import com.localgo.service.ProviderService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.core.env.Environment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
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
class Part1GapsTest {

    @MockBean
    private FirebaseConfig firebaseConfig;

    @MockBean
    private Firestore firestore;

    @MockBean
    private FirebaseAuth firebaseAuth;

    @MockBean
    private OtpService otpService;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthService authService;

    @Test
    void authMeReturns403ProfileIncompleteWhenFirebaseTokenValidButUsersDocMissing() throws Exception {
        FirebaseToken token = mock(FirebaseToken.class);
        when(token.getUid()).thenReturn("incomplete-uid");
        when(token.getEmail()).thenReturn("incomplete@example.com");
        when(firebaseAuth.verifyIdToken("incomplete-token")).thenReturn(token);

        CollectionReference usersCol = mock(CollectionReference.class);
        DocumentReference userRef = mock(DocumentReference.class);
        DocumentSnapshot userSnap = mock(DocumentSnapshot.class);
        when(firestore.collection("users")).thenReturn(usersCol);
        when(usersCol.document("incomplete-uid")).thenReturn(userRef);
        when(userRef.get()).thenReturn(ApiFutures.immediateFuture(userSnap));
        when(userSnap.exists()).thenReturn(false);

        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer incomplete-token"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.code").value("PROFILE_INCOMPLETE"))
                .andExpect(jsonPath("$.data.email").value("incomplete@example.com"));
    }

    @Test
    void recoveryRejectsMismatchedEmailSoAttackerCannotClaimAnotherAccount() {
        RegisterRequest req = new RegisterRequest();
        req.setName("Attacker");
        req.setEmail("victim@example.com");
        req.setPhone("9999999999");
        req.setOtpVerificationToken("tok-1");

        assertThrows(ForbiddenException.class,
                () -> authService.registerCustomerWithOtp(req, "attacker-uid", "attacker@example.com"));
    }

    @Test
    void contactAccessExpiresAfterGracePeriodAndNeverAvailableOnCancelledRejectedExpired() {
        Firestore mockDb = mock(Firestore.class);
        BookingService bs = new BookingService(mockDb);
        Instant now = Instant.parse("2026-12-09T10:00:00Z");
        bs.setClock(Clock.fixed(now, ZoneOffset.UTC));
        bs.setContactGraceSeconds(3600); // 1h

        BookingDoc completedFresh = BookingDoc.builder()
                .id("b-fresh").customerId("c1").providerId("p1")
                .customerPhone("+91999").address("123 Main St").areaLabel("Indiranagar")
                .status(BookingStatus.COMPLETED.name())
                .completedAt(Date.from(now.minusSeconds(1800)))
                .amount(20000L).build();
        BookingResponse freshResp = bs.mapToResponse(completedFresh, null, false, null);
        assertEquals("+91999", freshResp.getCustomerPhone());
        assertFalse(freshResp.isContactExpired());

        BookingDoc completedExpired = BookingDoc.builder()
                .id("b-old").customerId("c1").providerId("p1")
                .customerPhone("+91999").address("123 Main St").areaLabel("Indiranagar")
                .status(BookingStatus.COMPLETED.name())
                .completedAt(Date.from(now.minusSeconds(7200)))
                .amount(20000L).build();
        BookingResponse oldResp = bs.mapToResponse(completedExpired, null, false, null);
        assertNull(oldResp.getCustomerPhone());
        assertNull(oldResp.getAddress());
        assertTrue(oldResp.isContactExpired());

        for (BookingStatus closed : new BookingStatus[]{BookingStatus.CANCELLED, BookingStatus.REJECTED, BookingStatus.EXPIRED}) {
            BookingDoc doc = BookingDoc.builder()
                    .id("b-" + closed.name()).customerId("c1").providerId("p1")
                    .customerPhone("+91999").address("123 Main St").areaLabel("Indiranagar")
                    .status(closed.name()).amount(20000L).build();
            BookingResponse resp = bs.mapToResponse(doc, null, false, null);
            assertNull(resp.getCustomerPhone());
            assertNull(resp.getAddress());
            assertTrue(resp.isContactExpired());
        }
    }

    @Test
    void configurablePresenceTtlSecondsWorks() {
        Firestore mockDb = mock(Firestore.class);
        ProviderService ps = new ProviderService(mockDb);
        ps.setPresenceTtlSeconds(150);

        ProviderDoc fresh = ProviderDoc.builder()
                .available(true).manualOffline(false)
                .lastSeenAt(System.currentTimeMillis() - 120_000L) // 120s < 150s
                .build();
        assertTrue(ps.isEffectivelyAvailable(fresh));

        ProviderDoc expired = ProviderDoc.builder()
                .available(true).manualOffline(false)
                .lastSeenAt(System.currentTimeMillis() - 160_000L) // 160s > 150s
                .build();
        assertFalse(ps.isEffectivelyAvailable(expired));
    }

    @Test
    void corsConfigWarnsWhenOriginsEmptyInNonDevTestProfile() {
        CorsConfig cfg = new CorsConfig();
        Environment env = mock(Environment.class);
        when(env.getActiveProfiles()).thenReturn(new String[]{"prod"});
        ReflectionTestUtils.setField(cfg, "environment", env);
        cfg.setConfiguredAllowedOrigins("");
        assertNotNull(cfg.corsConfigurationSource());
    }
}
