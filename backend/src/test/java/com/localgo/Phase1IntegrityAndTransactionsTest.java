package com.localgo;

import com.google.api.core.ApiFutures;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.Query;
import com.google.cloud.firestore.QuerySnapshot;
import com.google.cloud.firestore.Transaction;
import com.localgo.dto.request.BookingRequest;
import com.localgo.dto.request.PaymentSelectionRequest;
import com.localgo.dto.request.ProviderRegisterRequest;
import com.localgo.dto.request.ReviewRequest;
import com.localgo.dto.request.StatusUpdateRequest;
import com.localgo.dto.response.BookingResponse;
import com.localgo.enums.BookingStatus;
import com.localgo.enums.PaymentStatus;
import com.localgo.exception.BadRequestException;
import com.localgo.exception.ConflictException;
import com.localgo.model.BookingDoc;
import com.localgo.model.ProviderDoc;
import com.localgo.model.ProviderServiceItem;
import com.localgo.service.BookingService;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class Phase1IntegrityAndTransactionsTest {

    @Mock
    private Firestore firestore;

    @Mock
    private CollectionReference bookingsCollection;

    @Mock
    private CollectionReference paymentUtrsCollection;

    private BookingService bookingService;
    private Validator validator;

    @BeforeEach
    void setUp() {
        bookingService = new BookingService(firestore);
        validator = Validation.buildDefaultValidatorFactory().getValidator();
    }

    private Transaction stubTxWithBooking(String bookingId, BookingDoc booking) throws Exception {
        Transaction tx = mock(Transaction.class);
        lenient().when(firestore.runTransaction(any())).thenAnswer(inv -> {
            Transaction.Function<?> fn = inv.getArgument(0);
            return ApiFutures.immediateFuture(fn.updateCallback(tx));
        });
        lenient().when(firestore.collection("bookings")).thenReturn(bookingsCollection);
        DocumentReference ref = mock(DocumentReference.class);
        DocumentSnapshot snap = mock(DocumentSnapshot.class);
        lenient().when(bookingsCollection.document(bookingId)).thenReturn(ref);
        lenient().when(tx.get(ref)).thenReturn(ApiFutures.immediateFuture(snap));
        lenient().when(snap.exists()).thenReturn(true);
        lenient().when(snap.toObject(BookingDoc.class)).thenReturn(booking);
        return tx;
    }

    @Test
    void rejectsRequestedToCompletedWithConflict409() throws Exception {
        BookingDoc booking = BookingDoc.builder()
                .id("b-1").customerId("cust-1").providerId("prov-1")
                .status(BookingStatus.REQUESTED.name()).amount(20000L).build();
        stubTxWithBooking("b-1", booking);

        StatusUpdateRequest req = new StatusUpdateRequest();
        req.setStatus(BookingStatus.COMPLETED);

        assertThrows(ConflictException.class,
                () -> bookingService.updateBookingStatus("b-1", req, "prov-1"));
    }

    @Test
    void rejectsSkippingOtpWhenStartingJob() throws Exception {
        BookingDoc booking = BookingDoc.builder()
                .id("b-2").customerId("cust-1").providerId("prov-1")
                .status(BookingStatus.ARRIVED.name()).startOtp("1234").amount(20000L).build();
        stubTxWithBooking("b-2", booking);

        StatusUpdateRequest req = new StatusUpdateRequest();
        req.setStatus(BookingStatus.IN_PROGRESS);
        req.setOtp(null);

        assertThrows(BadRequestException.class,
                () -> bookingService.updateBookingStatus("b-2", req, "prov-1"));
    }

    @Test
    void rejectsCancelAfterCompletedWithConflict409() throws Exception {
        BookingDoc booking = BookingDoc.builder()
                .id("b-3").customerId("cust-1").providerId("prov-1")
                .status(BookingStatus.COMPLETED.name()).amount(20000L).build();
        stubTxWithBooking("b-3", booking);

        assertThrows(ConflictException.class,
                () -> bookingService.cancelBooking("b-3", "cust-1", "too late", false));
    }

    @Test
    void rejectsDoubleConfirmCashWithConflict409() throws Exception {
        BookingDoc booking = BookingDoc.builder()
                .id("b-4").customerId("cust-1").providerId("prov-1")
                .status(BookingStatus.COMPLETED.name())
                .paymentMethod("CASH").paymentStatus(PaymentStatus.PENDING.name())
                .amount(20000L).build();
        stubTxWithBooking("b-4", booking);

        BookingResponse first = bookingService.confirmCashReceived("b-4", "prov-1");
        assertEquals(PaymentStatus.PAID, first.getPaymentStatus());

        assertThrows(ConflictException.class,
                () -> bookingService.confirmCashReceived("b-4", "prov-1"));
    }

    @Test
    void rejectsResubmittingPaymentAfterPaidWithConflict409() throws Exception {
        BookingDoc booking = BookingDoc.builder()
                .id("b-5").customerId("cust-1").providerId("prov-1")
                .status(BookingStatus.COMPLETED.name())
                .paymentMethod("CASH").paymentStatus(PaymentStatus.PAID.name())
                .amount(20000L).build();
        stubTxWithBooking("b-5", booking);

        PaymentSelectionRequest req = new PaymentSelectionRequest();
        req.setPaymentMethod("UPI");
        req.setUtr("UTR123456789");

        assertThrows(ConflictException.class,
                () -> bookingService.submitPaymentSelection("b-5", req, "cust-1"));
    }

    @Test
    void concurrentCancelVsAcceptRaceAllowsOnlyOneWinner() throws Exception {
        AtomicReference<BookingDoc> sharedState = new AtomicReference<>(
                BookingDoc.builder()
                        .id("b-race").customerId("cust-1").providerId("prov-1")
                        .status(BookingStatus.REQUESTED.name()).amount(20000L).build()
        );
        Object lock = new Object();

        when(firestore.collection("bookings")).thenReturn(bookingsCollection);
        DocumentReference ref = mock(DocumentReference.class);
        when(bookingsCollection.document("b-race")).thenReturn(ref);

        when(firestore.runTransaction(any())).thenAnswer(inv -> {
            Transaction.Function<BookingDoc> fn = inv.getArgument(0);
            synchronized (lock) {
                Transaction tx = mock(Transaction.class);
                DocumentSnapshot snap = mock(DocumentSnapshot.class);
                when(tx.get(ref)).thenReturn(ApiFutures.immediateFuture(snap));
                when(snap.exists()).thenReturn(true);
                BookingDoc current = sharedState.get();
                BookingDoc copy = BookingDoc.builder()
                        .id(current.getId()).customerId(current.getCustomerId())
                        .providerId(current.getProviderId()).status(current.getStatus())
                        .amount(current.getAmount()).build();
                when(snap.toObject(BookingDoc.class)).thenReturn(copy);
                BookingDoc result = fn.updateCallback(tx);
                if (result != null) {
                    sharedState.set(result);
                }
                return ApiFutures.immediateFuture(result);
            }
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> cancelFuture = pool.submit(() -> {
            start.await();
            try {
                bookingService.cancelBooking("b-race", "cust-1", "changed mind", false);
                return true;
            } catch (ConflictException e) {
                return false;
            }
        });
        Future<Boolean> acceptFuture = pool.submit(() -> {
            start.await();
            StatusUpdateRequest req = new StatusUpdateRequest();
            req.setStatus(BookingStatus.ACCEPTED);
            try {
                bookingService.updateBookingStatus("b-race", req, "prov-1");
                return true;
            } catch (ConflictException e) {
                return false;
            }
        });
        start.countDown();
        boolean cancelWon = cancelFuture.get();
        boolean acceptWon = acceptFuture.get();
        pool.shutdown();

        // If cancel ran first, accept MUST fail with ConflictException (409).
        // If accept ran first, customer cancel from ACCEPTED -> CANCELLED is valid, so final status must be CANCELLED.
        if (acceptWon && cancelWon) {
            assertEquals(BookingStatus.CANCELLED.name(), sharedState.get().getStatus());
        } else {
            assertTrue(cancelWon || acceptWon, "At least one operation must succeed");
        }
    }

    @Test
    void enforcesUtrFormatAndPreventsReuseAcrossBookings() throws Exception {
        BookingDoc b1 = BookingDoc.builder()
                .id("b-utr-1").customerId("cust-1").providerId("prov-1")
                .status(BookingStatus.COMPLETED.name()).paymentStatus(PaymentStatus.PENDING.name()).amount(20000L).build();
        Transaction tx = stubTxWithBooking("b-utr-1", b1);

        // Short/invalid UTR fails
        PaymentSelectionRequest badUtr = new PaymentSelectionRequest();
        badUtr.setPaymentMethod("UPI");
        badUtr.setUtr("123456");
        assertThrows(BadRequestException.class,
                () -> bookingService.submitPaymentSelection("b-utr-1", badUtr, "cust-1"));

        // Valid 12-char alphanumeric UTR succeeds when unused, then fails for another booking
        when(firestore.collection("payment_utrs")).thenReturn(paymentUtrsCollection);
        DocumentReference utrRef = mock(DocumentReference.class);
        DocumentSnapshot utrSnap = mock(DocumentSnapshot.class);
        when(paymentUtrsCollection.document("ABC123456789")).thenReturn(utrRef);
        when(tx.get(utrRef)).thenReturn(ApiFutures.immediateFuture(utrSnap));
        when(utrSnap.exists()).thenReturn(false);

        PaymentSelectionRequest validUtr = new PaymentSelectionRequest();
        validUtr.setPaymentMethod("UPI");
        validUtr.setUtr("abc123456789");
        BookingResponse paidResp = bookingService.submitPaymentSelection("b-utr-1", validUtr, "cust-1");
        assertEquals("ABC123456789", paidResp.getPaymentUtr());

        // Reuse on b-utr-2 must fail with 409 Conflict
        BookingDoc b2 = BookingDoc.builder()
                .id("b-utr-2").customerId("cust-1").providerId("prov-1")
                .status(BookingStatus.COMPLETED.name()).paymentStatus(PaymentStatus.PENDING.name()).amount(20000L).build();
        DocumentReference b2Ref = mock(DocumentReference.class);
        DocumentSnapshot b2Snap = mock(DocumentSnapshot.class);
        when(bookingsCollection.document("b-utr-2")).thenReturn(b2Ref);
        when(tx.get(b2Ref)).thenReturn(ApiFutures.immediateFuture(b2Snap));
        when(b2Snap.exists()).thenReturn(true);
        when(b2Snap.toObject(BookingDoc.class)).thenReturn(b2);
        when(utrSnap.exists()).thenReturn(true);
        when(utrSnap.getString("bookingId")).thenReturn("b-utr-1");

        assertThrows(ConflictException.class,
                () -> bookingService.submitPaymentSelection("b-utr-2", validUtr, "cust-1"));
    }

    @Test
    void enforcesInputBoundsOnDtosAndExtraCharges() throws Exception {
        StatusUpdateRequest overExtra = new StatusUpdateRequest();
        overExtra.setStatus(BookingStatus.COMPLETED);
        overExtra.setExtraCharges(new BigDecimal("999999.00"));
        assertFalse(validator.validate(overExtra).isEmpty());

        StatusUpdateRequest negExtra = new StatusUpdateRequest();
        negExtra.setStatus(BookingStatus.COMPLETED);
        negExtra.setExtraCharges(new BigDecimal("-1.00"));
        assertFalse(validator.validate(negExtra).isEmpty());

        ProviderRegisterRequest badPrice = new ProviderRegisterRequest();
        badPrice.setName("Test");
        badPrice.setEmail("a@b.com");
        badPrice.setPhone("9999999999");
        badPrice.setDescription("desc");
        badPrice.setExperienceYears(2);
        badPrice.setLatitude(12.9);
        badPrice.setLongitude(77.5);
        badPrice.setPrimaryServiceId("plumber");
        badPrice.setStartingPrice(500000.0);
        assertFalse(validator.validate(badPrice).isEmpty());

        ReviewRequest longComment = new ReviewRequest();
        longComment.setBookingId("b-1");
        longComment.setRating(5);
        longComment.setComment("x".repeat(1001));
        assertFalse(validator.validate(longComment).isEmpty());

        // Service-level extraCharges cap check
        BookingDoc b = BookingDoc.builder()
                .id("b-cap").customerId("cust-1").providerId("prov-1")
                .status(BookingStatus.IN_PROGRESS.name()).amount(20000L).build();
        stubTxWithBooking("b-cap", b);
        bookingService.setMaxExtraPaise(100_00L); // ₹100 max
        StatusUpdateRequest req = new StatusUpdateRequest();
        req.setStatus(BookingStatus.COMPLETED);
        req.setExtraCharges(new BigDecimal("150.00"));
        assertThrows(BadRequestException.class,
                () -> bookingService.updateBookingStatus("b-cap", req, "prov-1"));
    }

    @Test
    void validatesBookingSlotsAgainstAsiaKolkataAt2000Utc() {
        // 2026-12-09T20:00:00Z == 2026-12-10T01:30:00+05:30 (IST)
        Clock utc2000 = Clock.fixed(Instant.parse("2026-12-09T20:00:00Z"), ZoneOffset.UTC);
        bookingService.setClock(utc2000);

        BookingRequest pastIstYesterday = new BookingRequest();
        pastIstYesterday.setProviderId("prov-1");
        pastIstYesterday.setServiceId("plumber");
        pastIstYesterday.setDescription("Fix tap");
        pastIstYesterday.setLatitude(12.97);
        pastIstYesterday.setLongitude(77.59);
        pastIstYesterday.setAddress("123 Main St");
        // Still "today" in UTC (2026-12-09), but already yesterday in IST!
        pastIstYesterday.setScheduledDate(LocalDate.of(2026, 12, 9));
        pastIstYesterday.setScheduledTime(LocalTime.of(23, 0));

        assertThrows(BadRequestException.class,
                () -> bookingService.createBooking(pastIstYesterday, "cust-1"));

        // 2026-12-10 01:00 IST is 30 mins in the past at 01:30 IST
        pastIstYesterday.setScheduledDate(LocalDate.of(2026, 12, 10));
        pastIstYesterday.setScheduledTime(LocalTime.of(1, 0));
        assertThrows(BadRequestException.class,
                () -> bookingService.createBooking(pastIstYesterday, "cust-1"));
    }

    @Test
    void createBookingReadsProviderPhoneFromProviderPrivateWhenProviderDocHasNullContact() throws Exception {
        BookingRequest req = new BookingRequest();
        req.setProviderId("prov-1");
        req.setServiceId("plumber");
        req.setDescription("Fix tap");
        req.setLatitude(12.97);
        req.setLongitude(77.59);
        req.setAddress("123 Main St");
        req.setScheduledDate(LocalDate.now().plusDays(1));
        req.setScheduledTime(LocalTime.of(11, 0));

        ProviderDoc providerWithNullContact = ProviderDoc.builder()
                .id("prov-1").name("Bob").email(null).phone(null)
                .verificationStatus("VERIFIED").available(true).lastSeenAt(System.currentTimeMillis())
                .latitude(12.97).longitude(77.59).serviceRadiusKm(10.0)
                .services(List.of(ProviderServiceItem.builder().serviceId("plumber").serviceName("Plumber").startingPrice(29900L).build()))
                .build();

        Transaction tx = mock(Transaction.class);
        when(firestore.runTransaction(any())).thenAnswer(inv -> {
            Transaction.Function<?> fn = inv.getArgument(0);
            return ApiFutures.immediateFuture(fn.updateCallback(tx));
        });

        CollectionReference usersCol = mock(CollectionReference.class);
        CollectionReference provCol = mock(CollectionReference.class);
        CollectionReference privCol = mock(CollectionReference.class);
        CollectionReference svcCol = mock(CollectionReference.class);
        when(firestore.collection("bookings")).thenReturn(bookingsCollection);
        when(firestore.collection("users")).thenReturn(usersCol);
        when(firestore.collection("providers")).thenReturn(provCol);
        when(firestore.collection("provider_private")).thenReturn(privCol);
        when(firestore.collection("services")).thenReturn(svcCol);

        Query q = mock(Query.class);
        QuerySnapshot emptyQs = mock(QuerySnapshot.class);
        when(bookingsCollection.whereEqualTo(anyString(), any())).thenReturn(q);
        when(q.whereEqualTo(anyString(), any())).thenReturn(q);
        when(q.whereIn(anyString(), any())).thenReturn(q);
        when(q.get()).thenReturn(ApiFutures.immediateFuture(emptyQs));
        when(transactionGet(tx, q, emptyQs)).thenReturn(ApiFutures.immediateFuture(emptyQs));
        when(emptyQs.getDocuments()).thenReturn(Collections.emptyList());

        DocumentReference custRef = mock(DocumentReference.class);
        DocumentSnapshot custSnap = mock(DocumentSnapshot.class);
        when(usersCol.document("cust-1")).thenReturn(custRef);
        when(tx.get(custRef)).thenReturn(ApiFutures.immediateFuture(custSnap));
        when(custSnap.exists()).thenReturn(true);
        when(custSnap.getString("name")).thenReturn("Alice");
        when(custSnap.getString("phone")).thenReturn("9999999999");

        DocumentReference provRef = mock(DocumentReference.class);
        DocumentSnapshot provSnap = mock(DocumentSnapshot.class);
        when(provCol.document("prov-1")).thenReturn(provRef);
        when(tx.get(provRef)).thenReturn(ApiFutures.immediateFuture(provSnap));
        when(provSnap.exists()).thenReturn(true);
        when(provSnap.getString("name")).thenReturn("Bob");
        when(provSnap.toObject(ProviderDoc.class)).thenReturn(providerWithNullContact);

        DocumentReference privRef = mock(DocumentReference.class);
        DocumentSnapshot privSnap = mock(DocumentSnapshot.class);
        when(privCol.document("prov-1")).thenReturn(privRef);
        when(tx.get(privRef)).thenReturn(ApiFutures.immediateFuture(privSnap));
        when(privSnap.exists()).thenReturn(true);
        when(privSnap.getString("phone")).thenReturn("+91 88888 77777");

        DocumentReference svcRef = mock(DocumentReference.class);
        DocumentSnapshot svcSnap = mock(DocumentSnapshot.class);
        when(svcCol.document("plumber")).thenReturn(svcRef);
        when(tx.get(svcRef)).thenReturn(ApiFutures.immediateFuture(svcSnap));
        when(svcSnap.exists()).thenReturn(true);
        when(svcSnap.getString("name")).thenReturn("Plumber");

        DocumentReference newBookingRef = mock(DocumentReference.class);
        CollectionReference secretsCol = mock(CollectionReference.class);
        DocumentReference otpRef = mock(DocumentReference.class);
        when(bookingsCollection.document()).thenReturn(newBookingRef);
        when(newBookingRef.getId()).thenReturn("b-priv-1");
        when(newBookingRef.collection("secrets")).thenReturn(secretsCol);
        when(secretsCol.document("otp")).thenReturn(otpRef);

        BookingResponse resp = bookingService.createBooking(req, "cust-1");
        assertEquals("b-priv-1", resp.getId());
        verify(tx, atLeastOnce()).get(privRef);
    }

    private com.google.api.core.ApiFuture<QuerySnapshot> transactionGet(Transaction tx, Query q, QuerySnapshot qs) {
        return tx.get(q);
    }
}
