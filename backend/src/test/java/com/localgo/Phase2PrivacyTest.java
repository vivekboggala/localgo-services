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
import com.localgo.dto.response.BookingResponse;
import com.localgo.dto.response.ProviderResponse;
import com.localgo.enums.BookingStatus;
import com.localgo.model.BookingDoc;
import com.localgo.model.ProviderDoc;
import com.localgo.model.ProviderServiceItem;
import com.localgo.service.BookingService;
import com.localgo.service.ProviderService;
import com.localgo.util.GeoUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class Phase2PrivacyTest {

    @Mock
    private Firestore firestore;

    @Test
    void masksCustomerContactBeforeAcceptedAndDualReadsPrivateContactAfterAccepted() throws Exception {
        BookingService bs = new BookingService(firestore);

        CollectionReference bookingsCol = mock(CollectionReference.class);
        CollectionReference usersCol = mock(CollectionReference.class);
        CollectionReference provCol = mock(CollectionReference.class);
        CollectionReference privCol = mock(CollectionReference.class);
        CollectionReference svcCol = mock(CollectionReference.class);
        when(firestore.collection("bookings")).thenReturn(bookingsCol);
        when(firestore.collection("users")).thenReturn(usersCol);
        when(firestore.collection("providers")).thenReturn(provCol);
        when(firestore.collection("provider_private")).thenReturn(privCol);
        when(firestore.collection("services")).thenReturn(svcCol);

        Transaction tx = mock(Transaction.class);
        when(firestore.runTransaction(any())).thenAnswer(inv -> {
            Transaction.Function<?> fn = inv.getArgument(0);
            return ApiFutures.immediateFuture(fn.updateCallback(tx));
        });

        Query q = mock(Query.class);
        QuerySnapshot emptyQs = mock(QuerySnapshot.class);
        when(bookingsCol.whereEqualTo(anyString(), any())).thenReturn(q);
        when(q.whereEqualTo(anyString(), any())).thenReturn(q);
        when(q.whereIn(anyString(), any())).thenReturn(q);
        when(q.get()).thenReturn(ApiFutures.immediateFuture(emptyQs));
        when(tx.get(q)).thenReturn(ApiFutures.immediateFuture(emptyQs));
        when(emptyQs.getDocuments()).thenReturn(Collections.emptyList());

        DocumentReference custRef = mock(DocumentReference.class);
        DocumentSnapshot custSnap = mock(DocumentSnapshot.class);
        when(usersCol.document("cust-1")).thenReturn(custRef);
        when(tx.get(custRef)).thenReturn(ApiFutures.immediateFuture(custSnap));
        when(custSnap.exists()).thenReturn(true);
        when(custSnap.getString("name")).thenReturn("Alice");
        when(custSnap.getString("phone")).thenReturn("+91 98765 11111");

        ProviderDoc prov = ProviderDoc.builder()
                .id("prov-1").name("Bob").verificationStatus("VERIFIED").available(true)
                .lastSeenAt(System.currentTimeMillis()).latitude(12.97).longitude(77.59).serviceRadiusKm(15.0)
                .services(List.of(ProviderServiceItem.builder().serviceId("plumber").serviceName("Plumber").startingPrice(29900L).build()))
                .build();
        DocumentReference provRef = mock(DocumentReference.class);
        DocumentSnapshot provSnap = mock(DocumentSnapshot.class);
        when(provCol.document("prov-1")).thenReturn(provRef);
        when(tx.get(provRef)).thenReturn(ApiFutures.immediateFuture(provSnap));
        when(provSnap.exists()).thenReturn(true);
        when(provSnap.getString("name")).thenReturn("Bob");
        when(provSnap.toObject(ProviderDoc.class)).thenReturn(prov);

        DocumentReference privRef = mock(DocumentReference.class);
        DocumentSnapshot privSnap = mock(DocumentSnapshot.class);
        when(privCol.document("prov-1")).thenReturn(privRef);
        when(tx.get(privRef)).thenReturn(ApiFutures.immediateFuture(privSnap));
        when(privSnap.exists()).thenReturn(true);
        when(privSnap.getString("phone")).thenReturn("+91 88888 77777");
        lenient().when(privSnap.contains("latitude")).thenReturn(true);
        lenient().when(privSnap.contains("longitude")).thenReturn(true);
        lenient().when(privSnap.getDouble("latitude")).thenReturn(12.9716);
        lenient().when(privSnap.getDouble("longitude")).thenReturn(77.5946);

        DocumentReference svcRef = mock(DocumentReference.class);
        DocumentSnapshot svcSnap = mock(DocumentSnapshot.class);
        when(svcCol.document("plumber")).thenReturn(svcRef);
        when(tx.get(svcRef)).thenReturn(ApiFutures.immediateFuture(svcSnap));
        when(svcSnap.exists()).thenReturn(true);
        when(svcSnap.getString("name")).thenReturn("Plumber");

        DocumentReference newBookingRef = mock(DocumentReference.class);
        CollectionReference secretsCol = mock(CollectionReference.class);
        DocumentReference otpRef = mock(DocumentReference.class);
        CollectionReference privateSubCol = mock(CollectionReference.class);
        DocumentReference contactRef = mock(DocumentReference.class);
        when(bookingsCol.document()).thenReturn(newBookingRef);
        when(newBookingRef.getId()).thenReturn("b-priv-contact-1");
        when(newBookingRef.collection("secrets")).thenReturn(secretsCol);
        when(secretsCol.document("otp")).thenReturn(otpRef);
        when(newBookingRef.collection("private")).thenReturn(privateSubCol);
        when(privateSubCol.document("contact")).thenReturn(contactRef);

        BookingRequest req = new BookingRequest();
        req.setProviderId("prov-1");
        req.setServiceId("plumber");
        req.setDescription("Fix tap");
        req.setLatitude(12.9721);
        req.setLongitude(77.5951);
        req.setAddress("42 Secret Street, Indiranagar, Bengaluru");
        req.setCity("Bengaluru");
        req.setState("Karnataka");
        req.setScheduledDate(LocalDate.now().plusDays(1));
        req.setScheduledTime(LocalTime.of(10, 0));

        BookingResponse custResp = bs.createBooking(req, "cust-1");
        assertEquals("+91 98765 11111", custResp.getCustomerPhone());
        assertEquals("42 Secret Street, Indiranagar, Bengaluru", custResp.getAddress());
        assertEquals("Bengaluru, Karnataka", custResp.getAreaLabel());

        ArgumentCaptor<BookingDoc> savedMain = ArgumentCaptor.forClass(BookingDoc.class);
        verify(tx).set(eq(newBookingRef), savedMain.capture());
        assertNull(savedMain.getValue().getCustomerPhone(), "Main bookings doc must not store customerPhone");
        assertNull(savedMain.getValue().getAddress(), "Main bookings doc must not store exact address");
        assertEquals("Bengaluru, Karnataka", savedMain.getValue().getAreaLabel());

        verify(tx).set(eq(contactRef), any(Map.class));

        // Provider view while REQUESTED must mask phone & exact address
        BookingResponse provRequested = bs.mapToResponse(savedMain.getValue(), null, false, null);
        assertNull(provRequested.getCustomerPhone());
        assertNull(provRequested.getAddress());
        assertNull(provRequested.getLatitude());
        assertEquals("Bengaluru, Karnataka", provRequested.getAreaLabel());

        // Provider view after ACCEPTED reads private/contact
        savedMain.getValue().setStatus(BookingStatus.ACCEPTED.name());
        when(bookingsCol.document("b-priv-contact-1")).thenReturn(newBookingRef);
        DocumentSnapshot contactSnap = mock(DocumentSnapshot.class);
        when(contactRef.get()).thenReturn(ApiFutures.immediateFuture(contactSnap));
        when(contactSnap.exists()).thenReturn(true);
        when(contactSnap.getData()).thenReturn(Map.of(
                "customerPhone", "+91 98765 11111",
                "address", "42 Secret Street, Indiranagar, Bengaluru",
                "latitude", 12.9721,
                "longitude", 77.5951
        ));
        BookingResponse provAccepted = bs.mapToResponse(savedMain.getValue(), null, false, null);
        assertEquals("+91 98765 11111", provAccepted.getCustomerPhone());
        assertEquals("42 Secret Street, Indiranagar, Bengaluru", provAccepted.getAddress());
        assertNull(provAccepted.getProviderUpiId(), "Provider must not receive customer-only providerUpiId");

        // Customer view after COMPLETED gets providerUpiId
        savedMain.getValue().setStatus(BookingStatus.COMPLETED.name());
        when(privRef.get()).thenReturn(ApiFutures.immediateFuture(privSnap));
        when(privSnap.getString("upiId")).thenReturn("bob@ybl");
        BookingResponse custCompleted = bs.mapToResponse(savedMain.getValue(), null, true, null);
        assertEquals("bob@ybl", custCompleted.getProviderUpiId());
    }

    @Test
    void roundsPublicProviderCoordinatesAndUsesExactPrivateCoordsForDistance() {
        ProviderService ps = new ProviderService(firestore);
        ProviderDoc doc = ProviderDoc.builder()
                .id("prov-geo")
                .name("Geo Pro")
                .latitude(12.9718)
                .longitude(77.5942)
                .available(true)
                .lastSeenAt(System.currentTimeMillis())
                .build();

        ProviderResponse resp = ps.mapToResponse(doc, 1.23);
        assertEquals(GeoUtils.roundApproxCoord(12.9718), resp.getLatitude());
        assertEquals(GeoUtils.roundApproxCoord(77.5942), resp.getLongitude());
        assertNotEquals(12.9718, resp.getLatitude());
    }
}
