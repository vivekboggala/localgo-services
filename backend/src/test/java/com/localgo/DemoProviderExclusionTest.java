package com.localgo;

import com.google.api.core.ApiFutures;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.Query;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.cloud.firestore.QuerySnapshot;
import com.localgo.exception.ResourceNotFoundException;
import com.localgo.model.ProviderDoc;
import com.localgo.model.ProviderServiceItem;
import com.localgo.service.FavoriteService;
import com.localgo.service.ProviderService;
import com.localgo.util.GeoUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DemoProviderExclusionTest {

    @Mock
    private Firestore firestore;

    @Mock
    private CollectionReference providersCollection;

    private ProviderService providerService;
    private FavoriteService favoriteService;

    @BeforeEach
    void setUp() {
        providerService = new ProviderService(firestore);
        providerService.setDemoVisible(false);
        favoriteService = new FavoriteService(firestore, providerService);
    }

    @Test
    void excludesDemoProvidersFromGetByIdNearbyAndFavoritesUnlessDemoVisible() throws Exception {
        ProviderDoc demoProvider = ProviderDoc.builder()
                .id("demo-prov-1")
                .name("Demo Pro")
                .latitude(12.9716)
                .longitude(77.5946)
                .geohash(GeoUtils.encodeGeohash(12.9716, 77.5946))
                .serviceRadiusKm(15.0)
                .verificationStatus("VERIFIED")
                .available(true)
                .lastSeenAt(System.currentTimeMillis())
                .isDemo(true)
                .services(List.of(ProviderServiceItem.builder().serviceId("electrician").serviceName("Electrician").startingPrice(24900L).build()))
                .build();

        when(firestore.collection("providers")).thenReturn(providersCollection);

        DocumentReference docRef = mock(DocumentReference.class);
        DocumentSnapshot docSnap = mock(DocumentSnapshot.class);
        when(providersCollection.document("demo-prov-1")).thenReturn(docRef);
        when(docRef.get()).thenReturn(ApiFutures.immediateFuture(docSnap));
        when(docSnap.exists()).thenReturn(true);
        when(docSnap.toObject(ProviderDoc.class)).thenReturn(demoProvider);

        // Excluded when app.demo.visible=false
        assertThrows(ResourceNotFoundException.class, () -> providerService.getProviderById("demo-prov-1", null, null));
        assertThrows(ResourceNotFoundException.class, () -> favoriteService.addFavorite("cust-1", "demo-prov-1"));

        // Nearby search also excludes demo provider
        Query rangeQuery = mock(Query.class);
        QuerySnapshot querySnapshot = mock(QuerySnapshot.class);
        QueryDocumentSnapshot qDoc = mock(QueryDocumentSnapshot.class);
        when(providersCollection.whereGreaterThanOrEqualTo(eq("geohash"), anyString())).thenReturn(rangeQuery);
        when(rangeQuery.whereLessThanOrEqualTo(eq("geohash"), anyString())).thenReturn(rangeQuery);
        when(rangeQuery.get()).thenReturn(ApiFutures.immediateFuture(querySnapshot));
        when(querySnapshot.getDocuments()).thenReturn(List.of(qDoc));
        when(qDoc.getId()).thenReturn("demo-prov-1");
        when(qDoc.toObject(ProviderDoc.class)).thenReturn(demoProvider);

        var hiddenResults = providerService.findNearbyProviders(12.9716, 77.5946, 15.0, null, null, null, null, null);
        assertTrue(hiddenResults.isEmpty());

        // Visible when app.demo.visible=true
        providerService.setDemoVisible(true);
        assertEquals("demo-prov-1", providerService.getProviderById("demo-prov-1", null, null).getId());
        var visibleResults = providerService.findNearbyProviders(12.9716, 77.5946, 15.0, null, null, null, null, null);
        assertEquals(1, visibleResults.size());
    }
}
