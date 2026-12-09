package com.localgo;

import com.google.api.core.ApiFutures;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.Query;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.cloud.firestore.QuerySnapshot;
import com.google.cloud.firestore.Transaction;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.FirebaseToken;
import com.localgo.config.FirebaseConfig;
import com.localgo.dto.request.BookingRequest;
import com.localgo.dto.request.ForgotPasswordRequest;
import com.localgo.dto.request.ProviderRegisterRequest;
import com.localgo.dto.request.RegisterRequest;
import com.localgo.dto.request.ResendOtpRequest;
import com.localgo.dto.request.ReviewRequest;
import com.localgo.dto.response.AuthResponse;
import com.localgo.enums.BookingStatus;
import com.localgo.enums.OtpPurpose;
import com.localgo.enums.PaymentStatus;
import com.localgo.enums.Role;
import com.localgo.exception.BadRequestException;
import com.localgo.exception.RateLimitExceededException;
import com.localgo.model.BookingDoc;
import com.localgo.model.ProviderDoc;
import com.localgo.model.ProviderServiceItem;
import com.localgo.service.AuthService;
import com.localgo.service.BookingService;
import com.localgo.service.OtpService;
import com.localgo.service.ReviewService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "app.firebase.project-id=localgo-test-emulator",
        "app.dispatch.enabled=false",
        "app.stuck-monitor.enabled=false",
        "app.provider-stats.enabled=false",
        "app.seed.enabled=false"
})
@AutoConfigureMockMvc
class Phase1AbuseAndAuthTest {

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
    void firebaseAccountWithoutUsersDocReceives401OnProtectedEndpoints() throws Exception {
        FirebaseToken token = mock(FirebaseToken.class);
        when(token.getUid()).thenReturn("raw-firebase-uid");
        when(firebaseAuth.verifyIdToken("raw-token")).thenReturn(token);

        CollectionReference usersCol = mock(CollectionReference.class);
        DocumentReference userRef = mock(DocumentReference.class);
        DocumentSnapshot userSnap = mock(DocumentSnapshot.class);
        when(firestore.collection("users")).thenReturn(usersCol);
        when(usersCol.document("raw-firebase-uid")).thenReturn(userRef);
        when(userRef.get()).thenReturn(ApiFutures.immediateFuture(userSnap));
        when(userSnap.exists()).thenReturn(false);

        mockMvc.perform(get("/api/bookings/my").header("Authorization", "Bearer raw-token"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/favorites").header("Authorization", "Bearer raw-token"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/notifications").header("Authorization", "Bearer raw-token"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void registerEndpointsAlwaysAssignEndpointRoleAndNeverAdmin() throws Exception {
        CollectionReference usersCol = mock(CollectionReference.class);
        CollectionReference providersCol = mock(CollectionReference.class);
        CollectionReference privateCol = mock(CollectionReference.class);
        CollectionReference servicesCol = mock(CollectionReference.class);
        DocumentReference docRef = mock(DocumentReference.class);
        DocumentSnapshot snap = mock(DocumentSnapshot.class);

        when(firestore.collection("users")).thenReturn(usersCol);
        when(firestore.collection("providers")).thenReturn(providersCol);
        when(firestore.collection("provider_private")).thenReturn(privateCol);
        when(firestore.collection("services")).thenReturn(servicesCol);
        when(usersCol.document(anyString())).thenReturn(docRef);
        when(providersCol.document(anyString())).thenReturn(docRef);
        when(privateCol.document(anyString())).thenReturn(docRef);
        when(servicesCol.document(anyString())).thenReturn(docRef);
        when(docRef.get()).thenReturn(ApiFutures.immediateFuture(snap));
        when(snap.exists()).thenReturn(false);
        lenient().when(docRef.set(any(Object.class))).thenReturn(ApiFutures.immediateFuture(null));
        lenient().when(docRef.set(anyMap())).thenReturn(ApiFutures.immediateFuture(null));

        RegisterRequest custReq = new RegisterRequest();
        custReq.setName("Alice");
        custReq.setEmail("alice@example.com");
        custReq.setPhone("9999999999");
        AuthResponse custResp = authService.registerCustomer(custReq, "uid-cust");
        assertEquals(Role.CUSTOMER, custResp.getUser().getRole());

        ProviderRegisterRequest provReq = new ProviderRegisterRequest();
        provReq.setName("Bob");
        provReq.setEmail("bob@example.com");
        provReq.setPhone("9999999998");
        provReq.setDescription("Plumber");
        provReq.setExperienceYears(5);
        provReq.setLatitude(12.97);
        provReq.setLongitude(77.59);
        provReq.setPrimaryServiceId("plumber");
        provReq.setStartingPrice(299.0);
        AuthResponse provResp = authService.registerProvider(provReq, "uid-prov");
        assertEquals(Role.PROVIDER, provResp.getUser().getRole());
    }

    @Test
    void sendOtpAndForgotPasswordReturnUniformResponseRegardlessOfEmailExistence() throws Exception {
        CollectionReference usersCol = mock(CollectionReference.class);
        Query query = mock(Query.class);
        QuerySnapshot snap = mock(QuerySnapshot.class);
        when(firestore.collection("users")).thenReturn(usersCol);
        when(usersCol.whereEqualTo(eq("email"), anyString())).thenReturn(query);
        when(query.limit(1)).thenReturn(query);
        when(query.get()).thenReturn(ApiFutures.immediateFuture(snap));

        // Case 1: unregistered email
        when(firebaseAuth.getUserByEmail(anyString())).thenThrow(mock(FirebaseAuthException.class));
        when(snap.isEmpty()).thenReturn(true);

        ResendOtpRequest otpReq = new ResendOtpRequest();
        otpReq.setEmail("unknown@example.com");
        otpReq.setPurpose(OtpPurpose.EMAIL_VERIFICATION);
        assertDoesNotThrow(() -> authService.sendOtp(otpReq));

        ForgotPasswordRequest fpReq = new ForgotPasswordRequest();
        fpReq.setEmail("unknown@example.com");
        String msgUnknown = authService.forgotPassword(fpReq);

        // Case 2: existing verified email
        QueryDocumentSnapshot existingDoc = mock(QueryDocumentSnapshot.class);
        when(snap.isEmpty()).thenReturn(false);
        when(snap.getDocuments()).thenReturn(List.of(existingDoc));
        when(existingDoc.getBoolean("emailVerified")).thenReturn(true);

        otpReq.setEmail("existing@example.com");
        assertDoesNotThrow(() -> authService.sendOtp(otpReq));
        fpReq.setEmail("existing@example.com");
        String msgExisting = authService.forgotPassword(fpReq);

        assertEquals(msgUnknown, msgExisting);
    }

    @Test
    void rejectsSelfBookingOfflineProviderOutOfRadiusAndPerUserCaps() throws Exception {
        BookingService bs = new BookingService(firestore);
        BookingRequest req = new BookingRequest();
        req.setProviderId("prov-1");
        req.setServiceId("plumber");
        req.setDescription("Fix tap");
        req.setLatitude(12.97);
        req.setLongitude(77.59);
        req.setAddress("123 Main St");
        req.setScheduledDate(LocalDate.now().plusDays(1));
        req.setScheduledTime(LocalTime.of(10, 0));

        // Self booking
        assertThrows(BadRequestException.class, () -> bs.createBooking(req, "prov-1"));

        // Per-user concurrent REQUESTED cap (default 3)
        CollectionReference bookingsCol = mock(CollectionReference.class);
        when(firestore.collection("bookings")).thenReturn(bookingsCol);
        Query reqQuery = mock(Query.class);
        QuerySnapshot reqSnap = mock(QuerySnapshot.class);
        when(bookingsCol.whereEqualTo("customerId", "cust-1")).thenReturn(reqQuery);
        when(reqQuery.whereEqualTo("status", BookingStatus.REQUESTED.name())).thenReturn(reqQuery);
        when(reqQuery.get()).thenReturn(ApiFutures.immediateFuture(reqSnap));
        when(reqSnap.size()).thenReturn(3);
        assertThrows(RateLimitExceededException.class, () -> bs.createBooking(req, "cust-1"));

        // Offline / out-of-radius provider inside tx
        when(reqSnap.size()).thenReturn(0);
        Query cancelQuery = mock(Query.class);
        QuerySnapshot emptyQs = mock(QuerySnapshot.class);
        when(bookingsCol.whereEqualTo("cancelledBy", "cust-1")).thenReturn(cancelQuery);
        when(cancelQuery.whereEqualTo("status", BookingStatus.CANCELLED.name())).thenReturn(cancelQuery);
        when(cancelQuery.get()).thenReturn(ApiFutures.immediateFuture(emptyQs));
        when(emptyQs.isEmpty()).thenReturn(true);

        Transaction tx = mock(Transaction.class);
        when(firestore.runTransaction(any())).thenAnswer(inv -> {
            Transaction.Function<?> fn = inv.getArgument(0);
            return ApiFutures.immediateFuture(fn.updateCallback(tx));
        });
        Query conflictQ = mock(Query.class);
        when(bookingsCol.whereEqualTo("providerId", "prov-1")).thenReturn(conflictQ);
        when(conflictQ.whereEqualTo(anyString(), any())).thenReturn(conflictQ);
        when(conflictQ.whereIn(anyString(), any())).thenReturn(conflictQ);
        when(tx.get(conflictQ)).thenReturn(ApiFutures.immediateFuture(emptyQs));
        when(emptyQs.getDocuments()).thenReturn(Collections.emptyList());

        CollectionReference usersCol = mock(CollectionReference.class);
        CollectionReference provCol = mock(CollectionReference.class);
        when(firestore.collection("users")).thenReturn(usersCol);
        when(firestore.collection("providers")).thenReturn(provCol);
        DocumentReference custRef = mock(DocumentReference.class);
        DocumentSnapshot custSnap = mock(DocumentSnapshot.class);
        when(usersCol.document("cust-1")).thenReturn(custRef);
        when(tx.get(custRef)).thenReturn(ApiFutures.immediateFuture(custSnap));
        when(custSnap.exists()).thenReturn(false);

        DocumentReference provRef = mock(DocumentReference.class);
        DocumentSnapshot provSnap = mock(DocumentSnapshot.class);
        when(provCol.document("prov-1")).thenReturn(provRef);
        when(tx.get(provRef)).thenReturn(ApiFutures.immediateFuture(provSnap));
        when(provSnap.exists()).thenReturn(true);

        ProviderDoc offlineProv = ProviderDoc.builder()
                .id("prov-1").verificationStatus("VERIFIED").available(false)
                .services(List.of(ProviderServiceItem.builder().serviceId("plumber").startingPrice(20000L).build()))
                .build();
        when(provSnap.toObject(ProviderDoc.class)).thenReturn(offlineProv);
        assertThrows(BadRequestException.class, () -> bs.createBooking(req, "cust-1"));

        ProviderDoc farProv = ProviderDoc.builder()
                .id("prov-1").verificationStatus("VERIFIED").available(true).lastSeenAt(System.currentTimeMillis())
                .latitude(28.6139).longitude(77.2090).serviceRadiusKm(10.0) // Delhi vs Bengaluru
                .services(List.of(ProviderServiceItem.builder().serviceId("plumber").startingPrice(20000L).build()))
                .build();
        when(provSnap.toObject(ProviderDoc.class)).thenReturn(farProv);
        assertThrows(BadRequestException.class, () -> bs.createBooking(req, "cust-1"));
    }

    @Test
    void reviewRequiresCompletedAndPaymentSubmittedOrPaid() throws Exception {
        ReviewService rs = new ReviewService(firestore);
        CollectionReference bookingsCol = mock(CollectionReference.class);
        CollectionReference reviewsCol = mock(CollectionReference.class);
        DocumentReference bRef = mock(DocumentReference.class);
        DocumentReference rRef = mock(DocumentReference.class);
        DocumentSnapshot bSnap = mock(DocumentSnapshot.class);
        Transaction tx = mock(Transaction.class);

        when(firestore.collection("bookings")).thenReturn(bookingsCol);
        when(firestore.collection("reviews")).thenReturn(reviewsCol);
        when(bookingsCol.document("b-rev")).thenReturn(bRef);
        when(reviewsCol.document("b-rev")).thenReturn(rRef);
        when(firestore.runTransaction(any())).thenAnswer(inv -> {
            Transaction.Function<?> fn = inv.getArgument(0);
            return ApiFutures.immediateFuture(fn.updateCallback(tx));
        });
        when(tx.get(bRef)).thenReturn(ApiFutures.immediateFuture(bSnap));
        when(bSnap.exists()).thenReturn(true);

        BookingDoc unpaidBooking = BookingDoc.builder()
                .id("b-rev").customerId("cust-1").providerId("prov-1")
                .status(BookingStatus.COMPLETED.name())
                .paymentMethod("PAY_AFTER_SERVICE").paymentStatus(PaymentStatus.PENDING.name())
                .paymentSubmittedAt(null).build();
        when(bSnap.toObject(BookingDoc.class)).thenReturn(unpaidBooking);

        ReviewRequest req = new ReviewRequest();
        req.setBookingId("b-rev");
        req.setRating(5);
        req.setComment("Great!");

        assertThrows(BadRequestException.class, () -> rs.createReview(req, "cust-1"));
    }
}
