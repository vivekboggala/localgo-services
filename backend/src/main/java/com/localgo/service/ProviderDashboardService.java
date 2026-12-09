package com.localgo.service;

import com.google.cloud.firestore.Firestore;
import com.localgo.dto.request.ProviderProfileUpdateRequest;
import com.localgo.dto.request.StatusUpdateRequest;
import com.localgo.dto.response.BookingResponse;
import com.localgo.dto.response.EarningsTrendResponse;
import com.localgo.dto.response.ProviderDashboardResponse;
import com.localgo.dto.response.ProviderResponse;
import com.localgo.enums.BookingStatus;
import com.localgo.exception.ResourceNotFoundException;
import com.localgo.model.BookingDoc;
import com.localgo.model.ProviderDoc;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class ProviderDashboardService {

    private final Firestore firestore;
    private final BookingService bookingService;
    private final ProviderService providerService;

    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private long extractBookingTotalPaise(com.google.cloud.firestore.DocumentSnapshot doc) {
        Long amt = doc.getLong("amount");
        Long extra = doc.getLong("extraAmountPaise");
        return (amt != null ? amt : 0L) + (extra != null ? extra : 0L);
    }

    private LocalDate extractCompletedIstDate(com.google.cloud.firestore.DocumentSnapshot doc) {
        Date completedAt = doc.getDate("completedAt");
        if (completedAt != null) {
            return completedAt.toInstant().atZone(IST_ZONE).toLocalDate();
        }
        String dateStr = doc.getString("scheduledDate");
        if (dateStr != null && !dateStr.isBlank()) {
            try {
                return LocalDate.parse(dateStr);
            } catch (Exception ignored) {}
        }
        return null;
    }

    public ProviderDashboardResponse getDashboardStats(String providerId) {
        try {
            var provSnap = firestore.collection("providers").document(providerId).get().get();
            if (!provSnap.exists()) {
                throw new ResourceNotFoundException("Provider not found: " + providerId);
            }
            ProviderDoc provider = provSnap.toObject(ProviderDoc.class);
            if (provider == null) {
                provider = new ProviderDoc();
            }
            provider.setId(providerId);

            // 1. Fetch pending requests
            var pendingSnap = firestore.collection("bookings")
                    .whereEqualTo("providerId", providerId)
                    .whereEqualTo("status", BookingStatus.REQUESTED.name())
                    .get().get();

            List<BookingResponse> pendingRequests = new ArrayList<>();
            for (var doc : pendingSnap.getDocuments()) {
                BookingDoc b = doc.toObject(BookingDoc.class);
                if (b != null) {
                    b.setId(doc.getId());
                    bookingService.lazyExpireIfStale(b);
                    if (BookingStatus.REQUESTED.name().equalsIgnoreCase(b.getStatus())) {
                        pendingRequests.add(bookingService.mapToResponse(b, null));
                    }
                }
            }

            // 2. Fetch active jobs
            var activeSnap = firestore.collection("bookings")
                    .whereEqualTo("providerId", providerId)
                    .whereIn("status", List.of("ACCEPTED", "ON_THE_WAY", "ARRIVED", "IN_PROGRESS"))
                    .get().get();

            List<BookingResponse> activeJobs = new ArrayList<>();
            for (var doc : activeSnap.getDocuments()) {
                BookingDoc b = doc.toObject(BookingDoc.class);
                if (b != null) {
                    b.setId(doc.getId());
                    activeJobs.add(bookingService.mapToResponse(b, null));
                }
            }

            // 3. Calculate total completed jobs and realized earnings in integer paise
            var completedSnap = firestore.collection("bookings")
                    .whereEqualTo("providerId", providerId)
                    .whereEqualTo("status", BookingStatus.COMPLETED.name())
                    .get().get();

            LocalDate todayIst = LocalDate.now(IST_ZONE);
            long totalPaise = 0L;
            long todayPaise = 0L;
            long todayJobsCount = 0L;
            for (var doc : completedSnap.getDocuments()) {
                boolean paid = "PAID".equalsIgnoreCase(doc.getString("paymentStatus"));
                long docPaise = extractBookingTotalPaise(doc);
                if (paid) {
                    totalPaise += docPaise;
                }
                // Count today's jobs by IST date (use completedAt, fall back to scheduledDate)
                LocalDate docDate = extractCompletedIstDate(doc);
                if (docDate != null && docDate.equals(todayIst)) {
                    todayJobsCount++;
                    if (paid) {
                        todayPaise += docPaise;
                    }
                }
            }

            int completedCount = completedSnap.size();
            if (!Integer.valueOf(completedCount).equals(provider.getCompletedJobs())) {
                try {
                    firestore.collection("providers").document(providerId).update("completedJobs", completedCount);
                } catch (Exception ignored) {}
            }

            BigDecimal realizedEarnings = BigDecimal.valueOf(totalPaise)
                    .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            BigDecimal todayEarnings = BigDecimal.valueOf(todayPaise)
                    .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);

            return ProviderDashboardResponse.builder()
                    .providerId(providerId)
                    .providerName(provider.getName())
                    .verificationStatus(provider.getVerificationStatus() != null ? provider.getVerificationStatus() : "PENDING")
                    .verificationNotes(provider.getVerificationNotes())
                    .available(providerService.isEffectivelyAvailable(provider))
                    .manualOffline(Boolean.TRUE.equals(provider.getManualOffline()))
                    .lastSeenAt(provider.getLastSeenAt())
                    .rating(provider.getRating() != null ? provider.getRating() : 0.0)
                    .completedJobs(completedCount)
                    .serviceRadiusKm(provider.getServiceRadiusKm())
                    .todayRequestsCount(pendingRequests.size())
                    .activeJobsCount(activeJobs.size())
                    .totalCompletedJobs(completedCount)
                    .totalRealizedEarnings(realizedEarnings)
                    .todayEarnings(todayEarnings)
                    .todayJobsCount(todayJobsCount)
                    .activeJobs(activeJobs)
                    .pendingRequests(pendingRequests)
                    .build();
        } catch (ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to build provider dashboard for {}: {}", providerId, e.getMessage());
            throw new RuntimeException("Error fetching dashboard: " + e.getMessage());
        }
    }

    public List<BookingResponse> getPendingRequests(String providerId) {
        try {
            var snapshot = firestore.collection("bookings")
                    .whereEqualTo("providerId", providerId)
                    .whereEqualTo("status", BookingStatus.REQUESTED.name())
                    .get().get();

            List<BookingResponse> list = new ArrayList<>();
            for (var doc : snapshot.getDocuments()) {
                BookingDoc b = doc.toObject(BookingDoc.class);
                if (b != null) {
                    b.setId(doc.getId());
                    bookingService.lazyExpireIfStale(b);
                    if (BookingStatus.REQUESTED.name().equalsIgnoreCase(b.getStatus())) {
                        list.add(bookingService.mapToResponse(b, null));
                    }
                }
            }
            return list;
        } catch (Exception e) {
            log.error("Failed to fetch pending requests for {}: {}", providerId, e.getMessage());
            throw new RuntimeException("Error fetching requests: " + e.getMessage());
        }
    }

    public List<BookingResponse> getProviderBookings(String providerId, BookingStatus status) {
        try {
            var query = firestore.collection("bookings").whereEqualTo("providerId", providerId);
            if (status != null) {
                query = query.whereEqualTo("status", status.name());
            }
            var snapshot = query.get().get();

            List<BookingResponse> list = new ArrayList<>();
            for (var doc : snapshot.getDocuments()) {
                BookingDoc b = doc.toObject(BookingDoc.class);
                if (b != null) {
                    b.setId(doc.getId());
                    bookingService.lazyExpireIfStale(b);
                    if (status == null || status.name().equalsIgnoreCase(b.getStatus())) {
                        list.add(bookingService.mapToResponse(b, null));
                    }
                }
            }
            list.sort((a, b) -> {
                if (a.getCreatedAt() == null) return 1;
                if (b.getCreatedAt() == null) return -1;
                return b.getCreatedAt().compareTo(a.getCreatedAt());
            });
            return list;
        } catch (Exception e) {
            log.error("Failed to fetch bookings for {}: {}", providerId, e.getMessage());
            throw new RuntimeException("Error fetching bookings: " + e.getMessage());
        }
    }

    public BookingResponse updateBookingStatus(String bookingId, StatusUpdateRequest request, String providerId) {
        return bookingService.updateBookingStatus(bookingId, request, providerId);
    }

    public BookingResponse confirmCashReceived(String bookingId, String providerId) {
        return bookingService.confirmCashReceived(bookingId, providerId);
    }

    public BigDecimal getProviderEarnings(String providerId) {
        try {
            var snapshot = firestore.collection("bookings")
                    .whereEqualTo("providerId", providerId)
                    .whereEqualTo("status", BookingStatus.COMPLETED.name())
                    .whereEqualTo("paymentStatus", "PAID")
                    .get().get();

            long totalPaise = 0L;
            for (var doc : snapshot.getDocuments()) {
                totalPaise += extractBookingTotalPaise(doc);
            }
            return BigDecimal.valueOf(totalPaise).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        } catch (Exception e) {
            log.error("Failed to calculate earnings for {}: {}", providerId, e.getMessage());
            throw new RuntimeException("Error calculating earnings: " + e.getMessage());
        }
    }

    /**
     * Problem 3c: Earnings aggregation with continuous zero-filling.
     * 1. Query bookings where providerId == X, status == COMPLETED, paymentStatus == PAID within date range.
     * 2. Sum amounts in integer paise and count completed jobs grouped by date in Java memory.
     * 3. Continuous zero-fill: build a continuous date map for the requested range and fill in 0 for any day with no completed bookings.
     */
    public List<EarningsTrendResponse> getProviderEarningsTrend(String providerId, int days) {
        int window = days > 0 ? Math.min(days, 365) : 7;
        LocalDate endDate = LocalDate.now(IST_ZONE);
        LocalDate startDate = endDate.minusDays(window - 1);

        // Continuous date map for zero-filling
        Map<LocalDate, Long> dailyPaiseMap = new LinkedHashMap<>();
        Map<LocalDate, Integer> dailyCountMap = new LinkedHashMap<>();

        for (LocalDate d = startDate; !d.isAfter(endDate); d = d.plusDays(1)) {
            dailyPaiseMap.put(d, 0L);
            dailyCountMap.put(d, 0);
        }

        try {
            var snapshot = firestore.collection("bookings")
                    .whereEqualTo("providerId", providerId)
                    .whereEqualTo("status", BookingStatus.COMPLETED.name())
                    .whereEqualTo("paymentStatus", "PAID")
                    .get().get();

            for (var doc : snapshot.getDocuments()) {
                LocalDate d = extractCompletedIstDate(doc);
                long amountPaise = extractBookingTotalPaise(doc);
                if (d != null && dailyPaiseMap.containsKey(d)) {
                    dailyPaiseMap.put(d, dailyPaiseMap.get(d) + amountPaise);
                    dailyCountMap.put(d, dailyCountMap.get(d) + 1);
                }
            }
        } catch (Exception e) {
            log.error("Failed to query earnings trend for provider {}: {}", providerId, e.getMessage());
            throw new RuntimeException("Error querying earnings trend: " + e.getMessage());
        }

        List<EarningsTrendResponse> trend = new ArrayList<>();
        for (Map.Entry<LocalDate, Long> entry : dailyPaiseMap.entrySet()) {
            LocalDate date = entry.getKey();
            Long paise = entry.getValue();
            int count = dailyCountMap.getOrDefault(date, 0);

            BigDecimal rupees = BigDecimal.valueOf(paise).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            trend.add(EarningsTrendResponse.builder()
                    .date(date)
                    .earnings(rupees)
                    .completedBookings(count)
                    .build());
        }

        return trend;
    }

    public boolean toggleAvailability(String providerId) {
        try {
            var snap = firestore.collection("providers").document(providerId).get().get();
            if (!snap.exists()) {
                throw new ResourceNotFoundException("Provider not found: " + providerId);
            }
            ProviderDoc provider = snap.toObject(ProviderDoc.class);
            if (provider != null) {
                provider.setId(providerId);
            }
            boolean current = providerService.isEffectivelyAvailable(provider);
            return setAvailability(providerId, !current);
        } catch (ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to toggle availability for {}: {}", providerId, e.getMessage());
            throw new RuntimeException("Error toggling availability: " + e.getMessage());
        }
    }

    private static final long HEARTBEAT_DEBOUNCE_MS = 45_000L;

    public boolean setAvailability(String providerId, boolean next) {
        try {
            var docRef = firestore.collection("providers").document(providerId);
            var snap = docRef.get().get();
            if (!snap.exists()) {
                throw new ResourceNotFoundException("Provider not found: " + providerId);
            }
            long now = System.currentTimeMillis();
            firestore.collection("provider_presence").document(providerId).set(Map.of(
                    "providerId", providerId,
                    "available", next,
                    "manualOffline", !next,
                    "lastActiveAt", now
            )).get();
            return next;
        } catch (ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to update availability for {}: {}", providerId, e.getMessage());
            throw new RuntimeException("Error updating availability: " + e.getMessage());
        }
    }

    /**
     * Records active Provider Studio presence in provider_presence/{id} (not providers/{id})
     * and debounces writes unless lastActiveAt is older than 45s or online state changes.
     */
    public boolean updatePresence(String providerId, boolean online, boolean forceOnline) {
        try {
            var docRef = firestore.collection("providers").document(providerId);
            var snap = docRef.get().get();
            if (!snap.exists()) {
                throw new ResourceNotFoundException("Provider not found: " + providerId);
            }

            var presenceRef = firestore.collection("provider_presence").document(providerId);
            var presenceSnap = presenceRef.get().get();
            Boolean prevAvailable = presenceSnap != null && presenceSnap.exists() && presenceSnap.contains("available")
                    ? presenceSnap.getBoolean("available")
                    : snap.getBoolean("available");
            Boolean prevManualOffline = presenceSnap != null && presenceSnap.exists() && presenceSnap.contains("manualOffline")
                    ? presenceSnap.getBoolean("manualOffline")
                    : snap.getBoolean("manualOffline");
            Long prevLastActive = presenceSnap != null && presenceSnap.exists()
                    ? (presenceSnap.contains("lastActiveAt") ? presenceSnap.getLong("lastActiveAt") : presenceSnap.getLong("lastSeenAt"))
                    : snap.getLong("lastSeenAt");

            long now = System.currentTimeMillis();
            boolean nextManualOffline;
            boolean nextAvailable;
            if (!online) {
                nextAvailable = false;
                nextManualOffline = false;
            } else if (forceOnline || !Boolean.TRUE.equals(prevManualOffline)) {
                nextAvailable = true;
                nextManualOffline = false;
            } else {
                nextAvailable = false;
                nextManualOffline = true;
            }

            boolean stateChanged = !Boolean.valueOf(nextAvailable).equals(prevAvailable)
                    || !Boolean.valueOf(nextManualOffline).equals(prevManualOffline);
            boolean staleTimestamp = prevLastActive == null || (now - prevLastActive) >= HEARTBEAT_DEBOUNCE_MS;

            if (stateChanged || staleTimestamp) {
                presenceRef.set(Map.of(
                        "providerId", providerId,
                        "available", nextAvailable,
                        "manualOffline", nextManualOffline,
                        "lastActiveAt", now
                )).get();
            }
            return nextAvailable;
        } catch (ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to update presence for {}: {}", providerId, e.getMessage());
            throw new RuntimeException("Error updating presence: " + e.getMessage());
        }
    }

    public ProviderResponse getProviderProfile(String providerId) {
        return providerService.getProviderProfileWithContact(providerId);
    }

    public ProviderResponse updateProviderProfile(String providerId, ProviderProfileUpdateRequest request) {
        return providerService.updateProviderProfile(providerId, request);
    }
}
