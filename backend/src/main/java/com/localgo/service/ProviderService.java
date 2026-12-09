package com.localgo.service;

import com.google.api.core.ApiFuture;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.QuerySnapshot;
import com.localgo.dto.request.ProviderProfileUpdateRequest;
import com.localgo.dto.response.ProviderResponse;
import com.localgo.dto.response.ServiceResponse;
import com.localgo.exception.ResourceNotFoundException;
import com.localgo.model.ProviderDoc;
import com.localgo.model.ProviderServiceItem;
import com.localgo.util.GeoUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class ProviderService {

    private final Firestore firestore;

    @Value("${app.demo.visible:false}")
    private boolean demoVisible;

    @Value("${app.presence.ttl-seconds:150}")
    private long presenceTtlSeconds = 150L;

    public void setDemoVisible(boolean demoVisible) {
        this.demoVisible = demoVisible;
    }

    public void setPresenceTtlSeconds(long presenceTtlSeconds) {
        this.presenceTtlSeconds = presenceTtlSeconds;
    }

    /**
     * Problem 3a: Nearby-provider geo search
     * 1. Compute geohash query range(s) covering search radius.
     * 2. Query Firestore 'providers' collection on geohash range to fetch candidate providers.
     * 3. Compute exact Haversine distance in Java.
     * 4. Discard candidates outside search radius or provider's own serviceRadiusKm.
     * 5. Apply server-side filters (minRating, maxPrice, available, serviceId) and sort in Java.
     */
    public List<ProviderResponse> findNearbyProviders(
            Double latitude,
            Double longitude,
            Double radiusKm,
            String serviceId,
            Double minRating,
            Double maxPrice,
            Boolean availableOnly,
            String sortBy) {

        double searchRadius = (radiusKm != null && radiusKm > 0) ? radiusKm : 15.0;

        List<GeoUtils.GeoRange> ranges = GeoUtils.getGeoHashQueryRanges(latitude, longitude, searchRadius);
        Map<String, ProviderDoc> candidatesMap = new HashMap<>();

        List<ApiFuture<QuerySnapshot>> rangeFutures = new ArrayList<>(ranges.size());
        for (GeoUtils.GeoRange range : ranges) {
            rangeFutures.add(
                    firestore.collection("providers")
                            .whereGreaterThanOrEqualTo("geohash", range.getStartHash())
                            .whereLessThanOrEqualTo("geohash", range.getEndHash())
                            .get()
            );
        }

        for (int i = 0; i < ranges.size(); i++) {
            try {
                var querySnapshot = rangeFutures.get(i).get();
                for (var doc : querySnapshot.getDocuments()) {
                    ProviderDoc provider = doc.toObject(ProviderDoc.class);
                    if (provider != null) {
                        provider.setId(doc.getId());
                        candidatesMap.put(doc.getId(), provider);
                    }
                }
            } catch (Exception e) {
                GeoUtils.GeoRange range = ranges.get(i);
                log.error("Error executing geohash range query [{}-{}]: {}",
                        range.getStartHash(), range.getEndHash(), e.getMessage());
            }
        }

        List<ProviderResponse> results = new ArrayList<>();

        for (ProviderDoc candidate : candidatesMap.values()) {
            if (!demoVisible && Boolean.TRUE.equals(candidate.getIsDemo())) {
                continue;
            }
            if (!"VERIFIED".equalsIgnoreCase(candidate.getVerificationStatus())) {
                continue;
            }
            if (candidate.getLatitude() == null || candidate.getLongitude() == null) {
                continue;
            }

            // Exact Haversine distance using exact coordinates from provider_private (fallback to public doc)
            double[] exactCoords = resolveExactCoordinates(candidate.getId(), candidate);
            double distance = GeoUtils.haversineDistanceKm(
                    latitude, longitude,
                    exactCoords[0], exactCoords[1]
            );

            // Filter: must be within customer search radius
            if (distance > searchRadius) {
                continue;
            }

            // Filter: must be within provider's own service radius
            double providerRadius = candidate.getServiceRadiusKm() != null ? candidate.getServiceRadiusKm() : 10.0;
            if (distance > providerRadius) {
                continue;
            }

            // Filter: availability
            boolean effectivelyAvailable = isEffectivelyAvailable(candidate);
            if (Boolean.TRUE.equals(availableOnly) && !effectivelyAvailable) {
                continue;
            }
            if (Boolean.FALSE.equals(availableOnly) && effectivelyAvailable) {
                continue;
            }

            // Filter: min rating
            double rating = candidate.getRating() != null ? candidate.getRating() : 0.0;
            if (minRating != null && rating < minRating) {
                continue;
            }

            // Filter: serviceId
            ProviderServiceItem matchedService = null;
            if (candidate.getServices() != null) {
                for (ProviderServiceItem item : candidate.getServices()) {
                    if (serviceId == null || serviceId.equalsIgnoreCase(item.getServiceId())) {
                        if (matchedService == null || (item.getStartingPrice() != null &&
                                (matchedService.getStartingPrice() == null || item.getStartingPrice() < matchedService.getStartingPrice()))) {
                            matchedService = item;
                        }
                    }
                }
            }

            if (serviceId != null && matchedService == null) {
                // Requested specific service but provider doesn't offer it
                continue;
            }

            // Filter: maxPrice (convert startingPrice from integer paise to Rupees)
            BigDecimal startingPriceRupees = BigDecimal.ZERO;
            if (matchedService != null && matchedService.getStartingPrice() != null) {
                startingPriceRupees = BigDecimal.valueOf(matchedService.getStartingPrice())
                        .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            }

            if (maxPrice != null && startingPriceRupees.doubleValue() > maxPrice) {
                continue;
            }

            ProviderResponse response = mapToResponse(candidate, distance);
            if (matchedService != null) {
                response.setStartingPrice(startingPriceRupees);
            }
            results.add(response);
        }

        // Apply sorting with active Online providers prioritized first
        Comparator<ProviderResponse> comparator;
        if ("rating".equalsIgnoreCase(sortBy)) {
            comparator = (a, b) -> Double.compare(
                    b.getRating() != null ? b.getRating() : 0.0,
                    a.getRating() != null ? a.getRating() : 0.0
            );
        } else if ("price".equalsIgnoreCase(sortBy) || "price_asc".equalsIgnoreCase(sortBy)) {
            comparator = (a, b) -> {
                BigDecimal pA = a.getStartingPrice() != null ? a.getStartingPrice() : BigDecimal.ZERO;
                BigDecimal pB = b.getStartingPrice() != null ? b.getStartingPrice() : BigDecimal.ZERO;
                return pA.compareTo(pB);
            };
        } else if ("price_desc".equalsIgnoreCase(sortBy)) {
            comparator = (a, b) -> {
                BigDecimal pA = a.getStartingPrice() != null ? a.getStartingPrice() : BigDecimal.ZERO;
                BigDecimal pB = b.getStartingPrice() != null ? b.getStartingPrice() : BigDecimal.ZERO;
                return pB.compareTo(pA);
            };
        } else {
            comparator = Comparator.comparingDouble(p -> p.getDistanceKm() != null ? p.getDistanceKm() : Double.MAX_VALUE);
        }

        results.sort(
                Comparator.comparing((ProviderResponse p) -> !Boolean.TRUE.equals(p.getAvailable()))
                        .thenComparing(comparator)
        );

        return results;
    }

    public ProviderResponse getProviderById(String id, Double userLat, Double userLon) {
        try {
            var docRef = firestore.collection("providers").document(id);
            var docSnap = docRef.get().get();
            if (!docSnap.exists()) {
                throw new ResourceNotFoundException("Provider not found with id: " + id);
            }
            ProviderDoc doc = docSnap.toObject(ProviderDoc.class);
            if (doc != null) {
                if (!demoVisible && Boolean.TRUE.equals(doc.getIsDemo())) {
                    throw new ResourceNotFoundException("Provider not found with id: " + id);
                }
                doc.setId(id);
                Double distance = null;
                if (userLat != null && userLon != null && doc.getLatitude() != null && doc.getLongitude() != null) {
                    double[] exactCoords = resolveExactCoordinates(id, doc);
                    distance = GeoUtils.haversineDistanceKm(userLat, userLon, exactCoords[0], exactCoords[1]);
                }
                return mapToResponse(doc, distance);
            }
            throw new ResourceNotFoundException("Provider not found with id: " + id);
        } catch (ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to fetch provider {}: {}", id, e.getMessage());
            throw new RuntimeException("Error fetching provider: " + e.getMessage());
        }
    }

    private Integer fetchCompletedJobsCount(String providerId) {
        try {
            var bookingsCol = firestore.collection("bookings");
            if (bookingsCol == null) return null;
            var snap = bookingsCol
                    .whereEqualTo("providerId", providerId)
                    .whereEqualTo("status", "COMPLETED")
                    .get()
                    .get();
            return snap != null ? snap.size() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public ProviderResponse updateProviderProfile(String providerId, ProviderProfileUpdateRequest request) {
        try {
            var docRef = firestore.collection("providers").document(providerId);
            var snap = docRef.get().get();
            if (!snap.exists()) {
                throw new ResourceNotFoundException("Provider profile not found for id: " + providerId);
            }
            ProviderDoc doc = snap.toObject(ProviderDoc.class);
            if (doc == null) {
                doc = new ProviderDoc();
            }
            doc.setId(providerId);

            if (request.getDescription() != null) doc.setDescription(request.getDescription());
            if (request.getExperienceYears() != null) doc.setExperienceYears(request.getExperienceYears());
            if (request.getServiceRadiusKm() != null) doc.setServiceRadiusKm(request.getServiceRadiusKm());
            if (request.getStartingPrice() != null && doc.getServices() != null && !doc.getServices().isEmpty()) {
                long pricePaise = Math.round(request.getStartingPrice() * 100.0);
                doc.getServices().get(0).setStartingPrice(pricePaise);
            }
            if (request.getAvailable() != null) {
                long now = System.currentTimeMillis();
                doc.setAvailable(request.getAvailable());
                doc.setManualOffline(!request.getAvailable());
                doc.setLastSeenAt(now);
                writePresenceDoc(providerId, request.getAvailable(), !request.getAvailable(), now);
            }

            if (request.getServiceArea() != null) doc.setServiceArea(request.getServiceArea());
            if (request.getCity() != null) doc.setCity(request.getCity());

            if (request.getLatitude() != null && request.getLongitude() != null) {
                doc.setLatitude(GeoUtils.roundApproxCoord(request.getLatitude()));
                doc.setLongitude(GeoUtils.roundApproxCoord(request.getLongitude()));
                doc.setGeohash(GeoUtils.encodeCoarseGeohash(request.getLatitude(), request.getLongitude()));
                updatePrivateLocation(providerId, request.getLatitude(), request.getLongitude(), request.getAddress());
            } else if (request.getAddress() != null) {
                updatePrivateLocation(providerId, null, null, request.getAddress());
            }

            docRef.set(doc).get();
            return mapToResponse(doc, null);
        } catch (ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            log.error("Error updating provider profile {}: {}", providerId, e.getMessage());
            throw new RuntimeException("Failed to update provider profile: " + e.getMessage());
        }
    }

    public static final long PRESENCE_TIMEOUT_MS = 150_000L; // default 150 seconds

    /**
     * Server-computed online status: available AND !manualOffline AND (now - lastActiveAt < presenceTtlSeconds).
     * Reads from provider_presence/{id} first with fallback to legacy fields on providers/{id}.
     */
    public boolean isEffectivelyAvailable(ProviderDoc doc) {
        if (doc == null) {
            return false;
        }
        Boolean available = doc.getAvailable();
        Boolean manualOffline = doc.getManualOffline();
        Long lastActiveAt = doc.getLastSeenAt();

        if (doc.getId() != null && firestore != null) {
            try {
                var presenceCol = firestore.collection("provider_presence");
                if (presenceCol != null) {
                    var presSnap = presenceCol.document(doc.getId()).get().get();
                    if (presSnap != null && presSnap.exists()) {
                        if (presSnap.contains("available")) available = presSnap.getBoolean("available");
                        if (presSnap.contains("manualOffline")) manualOffline = presSnap.getBoolean("manualOffline");
                        Long ts = presSnap.contains("lastActiveAt") ? presSnap.getLong("lastActiveAt")
                                : (presSnap.contains("lastSeenAt") ? presSnap.getLong("lastSeenAt") : null);
                        if (ts != null) lastActiveAt = ts;
                    }
                }
            } catch (Exception ignored) {}
        }

        if (Boolean.TRUE.equals(manualOffline) || !Boolean.TRUE.equals(available)) {
            return false;
        }
        long ttlMs = presenceTtlSeconds > 0 ? presenceTtlSeconds * 1000L : PRESENCE_TIMEOUT_MS;
        return lastActiveAt != null && (System.currentTimeMillis() - lastActiveAt) < ttlMs;
    }

    private void writePresenceDoc(String providerId, boolean available, boolean manualOffline, long lastActiveAt) {
        try {
            var presenceCol = firestore.collection("provider_presence");
            if (presenceCol == null) return;
            presenceCol.document(providerId).set(Map.of(
                    "providerId", providerId,
                    "available", available,
                    "manualOffline", manualOffline,
                    "lastActiveAt", lastActiveAt
            )).get();
        } catch (Exception e) {
            log.warn("Failed to write provider_presence for {}: {}", providerId, e.getMessage());
        }
    }

    public ProviderResponse getProviderProfileWithContact(String id) {
        ProviderResponse resp = getProviderById(id, null, null);
        attachPrivateContact(id, resp);
        return resp;
    }

    public ProviderResponse mapToResponseWithContact(ProviderDoc doc, Double distanceKm) {
        ProviderResponse resp = mapToResponse(doc, distanceKm);
        attachPrivateContact(doc != null ? doc.getId() : null, resp);
        return resp;
    }

    private void attachPrivateContact(String providerId, ProviderResponse resp) {
        if (providerId == null || resp == null) return;
        try {
            var privateCol = firestore.collection("provider_private");
            if (privateCol != null) {
                var privSnap = privateCol.document(providerId).get().get();
                if (privSnap != null && privSnap.exists()) {
                    resp.setEmail(privSnap.getString("email"));
                    resp.setPhone(privSnap.getString("phone"));
                    return;
                }
            }
        } catch (Exception ignored) {}
        try {
            var usersCol = firestore.collection("users");
            if (usersCol != null) {
                var userSnap = usersCol.document(providerId).get().get();
                if (userSnap != null && userSnap.exists()) {
                    if (resp.getEmail() == null) resp.setEmail(userSnap.getString("email"));
                    if (resp.getPhone() == null) resp.setPhone(userSnap.getString("phone"));
                }
            }
        } catch (Exception ignored) {}
    }

    public ProviderResponse mapToResponse(ProviderDoc doc, Double distanceKm) {
        List<ServiceResponse> serviceResponses = new ArrayList<>();
        BigDecimal lowestPrice = null;

        if (doc.getServices() != null) {
            for (ProviderServiceItem item : doc.getServices()) {
                BigDecimal inRupees = item.getStartingPrice() != null
                        ? BigDecimal.valueOf(item.getStartingPrice()).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO;

                if (lowestPrice == null || inRupees.compareTo(lowestPrice) < 0) {
                    lowestPrice = inRupees;
                }

                serviceResponses.add(ServiceResponse.builder()
                        .id(item.getServiceId())
                        .name(item.getServiceName())
                        .active(true)
                        .build());
            }
        }

        double roundedDistance = distanceKm != null
                ? BigDecimal.valueOf(distanceKm).setScale(2, RoundingMode.HALF_UP).doubleValue()
                : 0.0;

        return ProviderResponse.builder()
                .id(doc.getId())
                .userId(doc.getId())
                .name(doc.getName())
                .email(null)
                .phone(null)
                .description(doc.getDescription())
                .experienceYears(doc.getExperienceYears())
                .latitude(doc.getLatitude() != null ? GeoUtils.roundApproxCoord(doc.getLatitude()) : null)
                .longitude(doc.getLongitude() != null ? GeoUtils.roundApproxCoord(doc.getLongitude()) : null)
                .serviceArea(doc.getServiceArea())
                .city(doc.getCity())
                .serviceRadiusKm(doc.getServiceRadiusKm())
                .verificationStatus(doc.getVerificationStatus() != null ? doc.getVerificationStatus() : "PENDING")
                .verificationNotes(doc.getVerificationNotes())
                .reviewedAt(doc.getReviewedAt())
                .available(isEffectivelyAvailable(doc))
                .manualOffline(Boolean.TRUE.equals(doc.getManualOffline()))
                .lastSeenAt(doc.getLastSeenAt())
                .rating(doc.getRating() != null ? BigDecimal.valueOf(doc.getRating()).setScale(1, RoundingMode.HALF_UP).doubleValue() : 0.0)
                .completedJobs(doc.getCompletedJobs() != null ? doc.getCompletedJobs() : 0)
                .distanceKm(distanceKm != null ? roundedDistance : null)
                .startingPrice(lowestPrice != null ? lowestPrice : BigDecimal.ZERO)
                .isDemo(Boolean.TRUE.equals(doc.getIsDemo()))
                .services(serviceResponses)
                .build();
    }

    public double[] resolveExactCoordinates(String providerId, ProviderDoc fallback) {
        double fallbackLat = fallback != null && fallback.getLatitude() != null ? fallback.getLatitude() : 0.0;
        double fallbackLng = fallback != null && fallback.getLongitude() != null ? fallback.getLongitude() : 0.0;
        try {
            var privateCol = firestore.collection("provider_private");
            if (privateCol != null) {
                var privSnap = privateCol.document(providerId).get().get();
                if (privSnap != null && privSnap.exists() && privSnap.contains("latitude") && privSnap.contains("longitude")) {
                    Double lat = privSnap.getDouble("latitude");
                    Double lng = privSnap.getDouble("longitude");
                    if (lat != null && lng != null) {
                        return new double[]{lat, lng};
                    }
                }
            }
        } catch (Exception ignored) {}
        return new double[]{fallbackLat, fallbackLng};
    }

    private void updatePrivateLocation(String providerId, Double lat, Double lng, String address) {
        try {
            var privateCol = firestore.collection("provider_private");
            if (privateCol == null) return;
            Map<String, Object> patch = new HashMap<>();
            patch.put("id", providerId);
            patch.put("updatedAt", new Date());
            if (lat != null && lng != null) {
                patch.put("latitude", lat);
                patch.put("longitude", lng);
                patch.put("geohash", GeoUtils.encodeGeohash(lat, lng));
            }
            if (address != null) {
                patch.put("address", address.trim());
            }
            privateCol.document(providerId).set(patch, com.google.cloud.firestore.SetOptions.merge()).get();
        } catch (Exception e) {
            log.warn("Failed to update private location for provider {}: {}", providerId, e.getMessage());
        }
    }
}
