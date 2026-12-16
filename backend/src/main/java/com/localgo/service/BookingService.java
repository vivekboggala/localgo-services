package com.localgo.service;

import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.Query;
import com.google.cloud.firestore.QuerySnapshot;
import com.localgo.dto.request.BookingRequest;
import com.localgo.dto.request.PaymentSelectionRequest;
import com.localgo.dto.request.StatusUpdateRequest;
import com.localgo.dto.response.BookingResponse;
import com.localgo.enums.BookingStatus;
import com.localgo.enums.NotificationType;
import com.localgo.enums.PaymentStatus;
import com.localgo.exception.BadRequestException;
import com.localgo.exception.BookingConflictException;
import com.localgo.exception.ConflictException;
import com.localgo.exception.ForbiddenException;
import com.localgo.exception.RateLimitExceededException;
import com.localgo.exception.ResourceNotFoundException;
import com.localgo.exception.UnauthorizedException;
import com.localgo.model.BookingDoc;
import com.localgo.model.ProviderDoc;
import com.localgo.model.ProviderServiceItem;
import com.localgo.util.GeoUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;

@Service
@Slf4j
public class BookingService {

    public static final long REQUEST_EXPIRY_MS = 10 * 60_000L;
    public static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private static final Map<BookingStatus, Map<BookingStatus, Set<String>>> ALLOWED_TRANSITIONS = Map.of(
            BookingStatus.REQUESTED, Map.of(
                    BookingStatus.ACCEPTED, Set.of("PROVIDER"),
                    BookingStatus.REJECTED, Set.of("PROVIDER"),
                    BookingStatus.CANCELLED, Set.of("CUSTOMER", "PROVIDER", "ADMIN"),
                    BookingStatus.EXPIRED, Set.of("SYSTEM")
            ),
            BookingStatus.ACCEPTED, Map.of(
                    BookingStatus.ON_THE_WAY, Set.of("PROVIDER"),
                    BookingStatus.CANCELLED, Set.of("CUSTOMER", "PROVIDER", "ADMIN")
            ),
            BookingStatus.ON_THE_WAY, Map.of(
                    BookingStatus.ARRIVED, Set.of("PROVIDER"),
                    BookingStatus.IN_PROGRESS, Set.of("PROVIDER"),
                    BookingStatus.CANCELLED, Set.of("CUSTOMER", "PROVIDER", "ADMIN")
            ),
            BookingStatus.ARRIVED, Map.of(
                    BookingStatus.IN_PROGRESS, Set.of("PROVIDER"),
                    BookingStatus.CANCELLED, Set.of("CUSTOMER", "PROVIDER", "ADMIN")
            ),
            BookingStatus.IN_PROGRESS, Map.of(
                    BookingStatus.COMPLETED, Set.of("PROVIDER")
            )
    );

    private final Firestore firestore;
    private final NotificationService notificationService;
    private final SecureRandom secureRandom = new SecureRandom();
    private Clock clock = Clock.systemUTC();

    @Value("${app.demo.visible:false}")
    private boolean demoVisible;

    @Value("${app.booking.max-extra-paise:5000000}")
    private long maxExtraPaise = 5_000_000L;

    @Value("${app.booking.max-concurrent-requested:3}")
    private int maxConcurrentRequested = 3;

    @Value("${app.booking.max-cancellations-24h:5}")
    private int maxCancellations24h = 5;

    @Value("${app.payment.utr-regex:^[A-Za-z0-9]{12}$}")
    private String utrRegex = "^[A-Za-z0-9]{12}$";

    @Value("${app.booking.contact-grace-seconds:86400}")
    private long contactGraceSeconds = 86_400L;

    @Value("${app.presence.ttl-seconds:150}")
    private long presenceTtlSeconds = 150L;

    public void setDemoVisible(boolean demoVisible) {
        this.demoVisible = demoVisible;
    }

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public void setMaxExtraPaise(long maxExtraPaise) {
        this.maxExtraPaise = maxExtraPaise;
    }

    public void setMaxConcurrentRequested(int maxConcurrentRequested) {
        this.maxConcurrentRequested = maxConcurrentRequested;
    }

    public void setMaxCancellations24h(int maxCancellations24h) {
        this.maxCancellations24h = maxCancellations24h;
    }

    public void setUtrRegex(String utrRegex) {
        this.utrRegex = utrRegex;
    }

    public void setContactGraceSeconds(long contactGraceSeconds) {
        this.contactGraceSeconds = contactGraceSeconds;
    }

    public void setPresenceTtlSeconds(long presenceTtlSeconds) {
        this.presenceTtlSeconds = presenceTtlSeconds;
    }

    public BookingService(Firestore firestore) {
        this(firestore, null);
    }

    @Autowired
    public BookingService(Firestore firestore, NotificationService notificationService) {
        this.firestore = firestore;
        this.notificationService = notificationService;
    }

    /**
     * Problem 3b: Booking conflict detection inside a Firestore transaction.
     * 1. Query bookings where providerId == X, scheduledDate == requestedDate, and status in [ACCEPTED, ON_THE_WAY, ARRIVED, IN_PROGRESS].
     * 2. Perform time-window overlap comparison in Java:
     *    overlap iff reqStart < existEnd && existStart < reqEnd.
     * 3. Throw BookingConflictException on overlap to abort transaction.
     * 4. Otherwise atomically write new booking with amount in integer paise.
     */
    public BookingResponse createBooking(BookingRequest request, String customerId) {
        if (Objects.equals(customerId, request.getProviderId())) {
            throw new BadRequestException("You cannot book your own service.");
        }

        // Validate scheduledDate and scheduledTime against Asia/Kolkata (IST)
        LocalDateTime nowIst = LocalDateTime.now(clock.withZone(IST_ZONE));
        LocalDateTime reqStartIst = LocalDateTime.of(request.getScheduledDate(), request.getScheduledTime());
        if (reqStartIst.isBefore(nowIst)) {
            throw new BadRequestException("Scheduled date and time must be in the future (IST).");
        }

        enforceCustomerAbuseLimits(customerId);

        try {
            BookingResponse created = firestore.runTransaction(transaction -> {
                String requestedDateStr = request.getScheduledDate().toString();
                LocalTime reqStart = request.getScheduledTime();
                int reqDuration = (request.getEstimatedDurationMins() != null && request.getEstimatedDurationMins() > 0)
                        ? request.getEstimatedDurationMins()
                        : 60;
                java.time.LocalDateTime reqStartDt = java.time.LocalDateTime.of(request.getScheduledDate(), reqStart);
                java.time.LocalDateTime reqEndDt = reqStartDt.plusMinutes(reqDuration);

                // 1. Transactional check for existing active bookings
                Query conflictQuery = firestore.collection("bookings")
                        .whereEqualTo("providerId", request.getProviderId())
                        .whereEqualTo("scheduledDate", requestedDateStr)
                        .whereIn("status", List.of("ACCEPTED", "ON_THE_WAY", "ARRIVED", "IN_PROGRESS"));

                QuerySnapshot existingBookingsSnap;
                try {
                    existingBookingsSnap = transaction.get(conflictQuery).get();
                } catch (Exception e) {
                    throw new RuntimeException("Error executing conflict query in transaction: " + e.getMessage(), e);
                }

                // 2. In-memory overlap comparison in Java
                for (var doc : existingBookingsSnap.getDocuments()) {
                    String timeStr = doc.getString("scheduledTime");
                    Long dur = doc.getLong("estimatedDurationMins");
                    int existDuration = (dur != null && dur > 0) ? dur.intValue() : 60;

                    if (timeStr != null) {
                        try {
                            LocalTime existStart = LocalTime.parse(timeStr);
                            java.time.LocalDateTime existStartDt = java.time.LocalDateTime.of(request.getScheduledDate(), existStart);
                            java.time.LocalDateTime existEndDt = existStartDt.plusMinutes(existDuration);

                            // Interval overlap using LocalDateTime to handle midnight wrap-around
                            if (reqStartDt.isBefore(existEndDt) && existStartDt.isBefore(reqEndDt)) {
                                throw new BookingConflictException(
                                        "The selected time slot (" + reqStart + " - " + reqEndDt.toLocalTime() +
                                        ") overlaps with an existing booking for this provider on " + requestedDateStr);
                            }
                        } catch (BookingConflictException bce) {
                            throw bce;
                        } catch (Exception ignored) {}
                    }
                }

                // 3. Denormalize customer details
                String customerName = "Customer";
                String customerPhone = "";
                String customerEmail = "";
                try {
                    var customerDoc = transaction.get(firestore.collection("users").document(customerId)).get();
                    if (customerDoc.exists()) {
                        customerName = customerDoc.getString("name");
                        customerPhone = customerDoc.getString("phone");
                        customerEmail = customerDoc.getString("email");
                    }
                } catch (Exception ignored) {}

                // 4. Denormalize provider & service details and compute authoritative price server-side in paise
                String providerName = "Provider";
                String providerPhone = "";
                long amountInPaise;
                var providerDoc = transaction.get(firestore.collection("providers").document(request.getProviderId())).get();
                if (!providerDoc.exists()) {
                    throw new ResourceNotFoundException("Provider not found: " + request.getProviderId());
                }
                providerName = providerDoc.getString("name");

                // Always read provider phone & exact coordinates from provider_private/{id} first
                Double providerExactLat = null;
                Double providerExactLng = null;
                try {
                    var privateCol = firestore.collection("provider_private");
                    if (privateCol != null) {
                        var privateDoc = transaction.get(privateCol.document(request.getProviderId())).get();
                        if (privateDoc != null && privateDoc.exists()) {
                            if (privateDoc.getString("phone") != null) {
                                providerPhone = privateDoc.getString("phone");
                            }
                            if (privateDoc.contains("latitude") && privateDoc.getDouble("latitude") != null) {
                                providerExactLat = privateDoc.getDouble("latitude");
                            }
                            if (privateDoc.contains("longitude") && privateDoc.getDouble("longitude") != null) {
                                providerExactLng = privateDoc.getDouble("longitude");
                            }
                        }
                    }
                    if (providerPhone == null || providerPhone.isBlank()) {
                        var usersCol = firestore.collection("users");
                        if (usersCol != null) {
                            var provUserDoc = transaction.get(usersCol.document(request.getProviderId())).get();
                            if (provUserDoc != null && provUserDoc.exists() && provUserDoc.getString("phone") != null) {
                                providerPhone = provUserDoc.getString("phone");
                            }
                        }
                    }
                } catch (Exception ignored) {}

                ProviderDoc p = providerDoc.toObject(ProviderDoc.class);
                if (p == null || !"VERIFIED".equalsIgnoreCase(p.getVerificationStatus())) {
                    throw new BadRequestException("Selected provider is not verified for bookings yet.");
                }
                if (!demoVisible && Boolean.TRUE.equals(p.getIsDemo())) {
                    throw new ResourceNotFoundException("Provider not found: " + request.getProviderId());
                }
                Boolean effectiveAvailable = p.getAvailable();
                Boolean effectiveManualOffline = p.getManualOffline();
                Long effectiveLastActive = p.getLastSeenAt();
                try {
                    var presenceCol = firestore.collection("provider_presence");
                    if (presenceCol != null) {
                        var presSnap = transaction.get(presenceCol.document(request.getProviderId())).get();
                        if (presSnap != null && presSnap.exists()) {
                            if (presSnap.contains("available")) effectiveAvailable = presSnap.getBoolean("available");
                            if (presSnap.contains("manualOffline")) effectiveManualOffline = presSnap.getBoolean("manualOffline");
                            Long ts = presSnap.contains("lastActiveAt") ? presSnap.getLong("lastActiveAt")
                                    : (presSnap.contains("lastSeenAt") ? presSnap.getLong("lastSeenAt") : null);
                            if (ts != null) effectiveLastActive = ts;
                        }
                    }
                } catch (Exception ignored) {}

                long presenceTtlMs = presenceTtlSeconds > 0 ? presenceTtlSeconds * 1000L : ProviderService.PRESENCE_TIMEOUT_MS;
                if (Boolean.TRUE.equals(effectiveManualOffline)
                        || !Boolean.TRUE.equals(effectiveAvailable)
                        || effectiveLastActive == null
                        || (clock.millis() - effectiveLastActive) >= presenceTtlMs) {
                    throw new BadRequestException("Selected provider is currently offline.");
                }
                Double effectiveProvLat = providerExactLat != null ? providerExactLat : p.getLatitude();
                Double effectiveProvLng = providerExactLng != null ? providerExactLng : p.getLongitude();
                Double approxDistanceKm = null;
                if (effectiveProvLat != null && effectiveProvLng != null
                        && request.getLatitude() != null && request.getLongitude() != null) {
                    double distKm = GeoUtils.haversineDistanceKm(
                            request.getLatitude(), request.getLongitude(),
                            effectiveProvLat, effectiveProvLng);
                    approxDistanceKm = Math.round(distKm * 10.0) / 10.0;
                    double maxRadius = p.getServiceRadiusKm() != null ? p.getServiceRadiusKm() : 10.0;
                    if (distKm > maxRadius) {
                        throw new BadRequestException(
                                String.format("Selected location is %.1f km away, outside provider's %.1f km service radius.",
                                        distKm, maxRadius));
                    }
                }
                ProviderServiceItem matchedService = null;
                if (p != null && p.getServices() != null) {
                    for (ProviderServiceItem item : p.getServices()) {
                        if (request.getServiceId().equalsIgnoreCase(item.getServiceId())) {
                            matchedService = item;
                            break;
                        }
                    }
                }
                if (matchedService == null || matchedService.getStartingPrice() == null || matchedService.getStartingPrice() < 0) {
                    throw new BadRequestException("Selected provider does not offer this service.");
                }
                amountInPaise = matchedService.getStartingPrice();

                String serviceName = matchedService.getServiceName() != null ? matchedService.getServiceName() : "Service";
                try {
                    var serviceDoc = transaction.get(firestore.collection("services").document(request.getServiceId())).get();
                    if (serviceDoc.exists() && serviceDoc.getString("name") != null) {
                        serviceName = serviceDoc.getString("name");
                    }
                } catch (Exception ignored) {}

                // 5. Create new booking doc atomically; isolate startOtp in secrets/otp and customer contact in private/contact
                String startOtp = String.valueOf(1000 + secureRandom.nextInt(9000));
                String areaLabel = buildCoarseAreaLabel(request);
                DocumentReference newDocRef = firestore.collection("bookings").document();
                BookingDoc newBooking = BookingDoc.builder()
                        .id(newDocRef.getId())
                        .customerId(customerId)
                        .customerName(customerName)
                        .customerPhone(null)
                        .providerId(request.getProviderId())
                        .providerName(providerName)
                        .providerPhone(providerPhone)
                        .serviceId(request.getServiceId())
                        .serviceName(serviceName)
                        .description(request.getDescription())
                        .latitude(request.getLatitude() != null ? GeoUtils.roundApproxCoord(request.getLatitude()) : null)
                        .longitude(request.getLongitude() != null ? GeoUtils.roundApproxCoord(request.getLongitude()) : null)
                        .address(null)
                        .areaLabel(areaLabel)
                        .approximateDistanceKm(approxDistanceKm)
                        .scheduledDate(requestedDateStr)
                        .scheduledTime(reqStart.toString())
                        .estimatedDurationMins(reqDuration)
                        .status(BookingStatus.REQUESTED.name())
                        .amount(amountInPaise)
                        .paymentMethod(request.getPaymentMethod() != null && !request.getPaymentMethod().isBlank()
                                ? request.getPaymentMethod().trim().toUpperCase()
                                : "PAY_AFTER_SERVICE")
                        .paymentStatus(PaymentStatus.PENDING.name())
                        .startOtp(null)
                        .completionOtp(null)
                        .createdAt(Date.from(clock.instant()))
                        .build();

                transaction.set(newDocRef, newBooking);
                DocumentReference secretRef = newDocRef.collection("secrets").document("otp");
                transaction.set(secretRef, Map.of(
                        "customerId", customerId,
                        "startOtp", startOtp,
                        "createdAt", Date.from(clock.instant())
                ));
                var privateSubCol = newDocRef.collection("private");
                if (privateSubCol != null) {
                    Map<String, Object> contactData = new HashMap<>();
                    contactData.put("customerId", customerId);
                    contactData.put("providerId", request.getProviderId());
                    contactData.put("customerPhone", customerPhone != null ? customerPhone : "");
                    contactData.put("address", request.getAddress() != null ? request.getAddress() : "");
                    contactData.put("latitude", request.getLatitude());
                    contactData.put("longitude", request.getLongitude());
                    contactData.put("city", request.getCity() != null ? request.getCity() : "");
                    contactData.put("state", request.getState() != null ? request.getState() : "");
                    contactData.put("postalCode", request.getPostalCode() != null ? request.getPostalCode() : "");
                    contactData.put("createdAt", Date.from(clock.instant()));
                    transaction.set(privateSubCol.document("contact"), contactData);
                }
                BookingResponse response = mapToResponse(newBooking, customerEmail, true, startOtp);
                response.setCustomerPhone(customerPhone);
                response.setAddress(request.getAddress());
                response.setLatitude(request.getLatitude());
                response.setLongitude(request.getLongitude());
                return response;
            }).get();

            notifyUser(
                    created.getProviderId(),
                    NotificationType.BOOKING_CREATED,
                    "New Booking Request",
                    String.format("%s requested %s on %s at %s.",
                            created.getCustomerName() != null ? created.getCustomerName() : "A customer",
                            created.getServiceName() != null ? created.getServiceName() : "service",
                            created.getScheduledDate(),
                            created.getScheduledTime()),
                    created.getId()
            );
            return created;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof BookingConflictException bce) {
                throw bce;
            }
            if (e.getCause() instanceof ResourceNotFoundException rnfe) {
                throw rnfe;
            }
            if (e.getCause() instanceof BadRequestException bre) {
                throw bre;
            }
            log.error("Failed to execute booking transaction", e);
            throw new RuntimeException("Error processing booking: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Booking transaction was interrupted");
        }
    }

    public BookingResponse getBookingById(String id, String userId) {
        try {
            var docSnap = firestore.collection("bookings").document(id).get().get();
            if (!docSnap.exists()) {
                throw new ResourceNotFoundException("Booking not found with id: " + id);
            }
            BookingDoc doc = docSnap.toObject(BookingDoc.class);
            if (doc != null) {
                doc.setId(id);
                // Security check
                if (!userId.equals(doc.getCustomerId()) && !userId.equals(doc.getProviderId())) {
                    throw new UnauthorizedException("You are not authorized to view this booking.");
                }
                lazyExpireIfStale(doc);
                boolean isCustomer = userId.equals(doc.getCustomerId());
                String startOtp = isCustomer ? resolveStartOtp(id, doc) : null;
                return mapToResponse(doc, null, isCustomer, startOtp);
            }
            throw new ResourceNotFoundException("Booking not found with id: " + id);
        } catch (ResourceNotFoundException | UnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to fetch booking {}: {}", id, e.getMessage());
            throw new RuntimeException("Error fetching booking: " + e.getMessage());
        }
    }

    public List<BookingResponse> getCustomerBookings(String customerId) {
        try {
            var snapshot = firestore.collection("bookings")
                    .whereEqualTo("customerId", customerId)
                    .get()
                    .get();

            List<BookingResponse> list = new ArrayList<>();
            for (var doc : snapshot.getDocuments()) {
                BookingDoc b = doc.toObject(BookingDoc.class);
                if (b != null) {
                    b.setId(doc.getId());
                    lazyExpireIfStale(b);
                    String otp = null;
                    if (Set.of("REQUESTED", "ACCEPTED", "ON_THE_WAY", "ARRIVED").contains(b.getStatus())) {
                        otp = resolveStartOtp(doc.getId(), b);
                    }
                    list.add(mapToResponse(b, null, true, otp));
                }
            }
            // Sort by createdAt descending
            list.sort((a, b) -> {
                if (a.getCreatedAt() == null) return 1;
                if (b.getCreatedAt() == null) return -1;
                return b.getCreatedAt().compareTo(a.getCreatedAt());
            });
            return list;
        } catch (Exception e) {
            log.error("Failed to fetch customer bookings for {}: {}", customerId, e.getMessage());
            throw new RuntimeException("Error fetching bookings: " + e.getMessage());
        }
    }

    public BookingResponse cancelBooking(String bookingId, String cancelledBy, String reason) {
        return cancelBooking(bookingId, cancelledBy, reason, false);
    }

    public BookingResponse cancelBooking(String bookingId, String cancelledBy, String reason, boolean callerIsAdmin) {
        try {
            BookingDoc doc = firestore.runTransaction(transaction -> {
                var docRef = firestore.collection("bookings").document(bookingId);
                var snap = transaction.get(docRef).get();
                if (!snap.exists()) {
                    throw new ResourceNotFoundException("Booking not found: " + bookingId);
                }
                BookingDoc existing = snap.toObject(BookingDoc.class);
                if (existing == null) {
                    throw new ResourceNotFoundException("Booking not found: " + bookingId);
                }
                existing.setId(bookingId);

                boolean isCustomer = Objects.equals(cancelledBy, existing.getCustomerId());
                boolean isProvider = Objects.equals(cancelledBy, existing.getProviderId());
                boolean isAdmin = callerIsAdmin || (!isCustomer && !isProvider && isAdminUserInTx(transaction, cancelledBy));
                if (!isCustomer && !isProvider && !isAdmin) {
                    throw new ForbiddenException("You are not authorized to cancel this booking.");
                }

                String actorRole = isAdmin ? "ADMIN" : (isCustomer ? "CUSTOMER" : "PROVIDER");
                BookingStatus currentStatus = BookingStatus.valueOf(existing.getStatus());
                validateAllowedTransition(currentStatus, BookingStatus.CANCELLED, actorRole);

                existing.setStatus(BookingStatus.CANCELLED.name());
                existing.setCancelledBy(cancelledBy);
                existing.setCancellationReason(reason);
                existing.setCancelledAt(Date.from(clock.instant()));
                transaction.set(docRef, existing);
                return existing;
            }).get();

            String serviceLabel = doc.getServiceName() != null ? doc.getServiceName() : "service";
            String cancelNote = (reason != null && !reason.isBlank()) ? " Reason: " + reason : "";
            if (Objects.equals(cancelledBy, doc.getCustomerId())) {
                notifyUser(doc.getProviderId(), NotificationType.BOOKING_CANCELLED,
                        "Booking Cancelled by Customer",
                        "Customer cancelled the " + serviceLabel + " booking." + cancelNote,
                        bookingId);
            } else if (Objects.equals(cancelledBy, doc.getProviderId())) {
                notifyUser(doc.getCustomerId(), NotificationType.BOOKING_CANCELLED,
                        "Booking Cancelled by Provider",
                        "Your " + serviceLabel + " booking was cancelled by the provider." + cancelNote,
                        bookingId);
            } else {
                notifyUser(doc.getCustomerId(), NotificationType.BOOKING_CANCELLED,
                        "Booking Cancelled",
                        "Your " + serviceLabel + " booking was cancelled by an administrator." + cancelNote,
                        bookingId);
                notifyUser(doc.getProviderId(), NotificationType.BOOKING_CANCELLED,
                        "Booking Cancelled",
                        "A " + serviceLabel + " booking assigned to you was cancelled by an administrator." + cancelNote,
                        bookingId);
            }

            return mapToResponse(doc, null);
        } catch (ResourceNotFoundException | BadRequestException | ForbiddenException | ConflictException e) {
            throw e;
        } catch (ExecutionException e) {
            unwrapDomainException(e);
            log.error("Failed to cancel booking {}: {}", bookingId, e.getMessage());
            throw new RuntimeException("Error cancelling booking: " + e.getMessage());
        } catch (Exception e) {
            log.error("Failed to cancel booking {}: {}", bookingId, e.getMessage());
            throw new RuntimeException("Error cancelling booking: " + e.getMessage());
        }
    }

    public BookingResponse updateBookingStatus(String bookingId, StatusUpdateRequest request, String providerId) {
        try {
            BookingStatus targetStatus = request.getStatus();
            BookingDoc doc = firestore.runTransaction(transaction -> {
                var docRef = firestore.collection("bookings").document(bookingId);
                var snap = transaction.get(docRef).get();
                if (!snap.exists()) {
                    throw new ResourceNotFoundException("Booking not found: " + bookingId);
                }
                BookingDoc existing = snap.toObject(BookingDoc.class);
                if (existing == null) {
                    throw new ResourceNotFoundException("Booking not found: " + bookingId);
                }
                existing.setId(bookingId);

                if (!Objects.equals(providerId, existing.getProviderId())) {
                    throw new UnauthorizedException("You are not authorized to update this booking.");
                }

                BookingStatus currentStatus = BookingStatus.valueOf(existing.getStatus());
                validateAllowedTransition(currentStatus, targetStatus, "PROVIDER");

                // Enforce Service Start OTP when transitioning to IN_PROGRESS
                if (targetStatus == BookingStatus.IN_PROGRESS) {
                    String expectedOtp = resolveStartOtpInTx(transaction, docRef, existing);
                    if (expectedOtp != null && !expectedOtp.isBlank()) {
                        if (request.getOtp() == null || !request.getOtp().trim().equals(expectedOtp.trim())) {
                            throw new BadRequestException("Invalid Service Start OTP. Please ask the customer for the 4-digit Start OTP.");
                        }
                    }
                }

                Date now = Date.from(clock.instant());
                existing.setStatus(targetStatus.name());
                if (targetStatus == BookingStatus.ACCEPTED) {
                    existing.setAcceptedAt(now);
                } else if (targetStatus == BookingStatus.REJECTED) {
                    existing.setCancelledBy(providerId);
                    if (request.getCancellationReason() != null) {
                        existing.setCancellationReason(request.getCancellationReason());
                    }
                } else if (targetStatus == BookingStatus.ON_THE_WAY) {
                    existing.setOnTheWayAt(now);
                } else if (targetStatus == BookingStatus.ARRIVED) {
                    existing.setArrivedAt(now);
                } else if (targetStatus == BookingStatus.IN_PROGRESS) {
                    existing.setInProgressAt(now);
                } else if (targetStatus == BookingStatus.CANCELLED) {
                    existing.setCancelledBy(providerId);
                    existing.setCancellationReason(request.getCancellationReason());
                    existing.setCancelledAt(now);
                } else if (targetStatus == BookingStatus.COMPLETED) {
                    existing.setCompletedAt(now);
                    if (request.getExtraCharges() != null) {
                        if (request.getExtraCharges().compareTo(BigDecimal.ZERO) < 0) {
                            throw new BadRequestException("Extra charges cannot be negative.");
                        }
                        long extraPaise = request.getExtraCharges()
                                .multiply(BigDecimal.valueOf(100))
                                .setScale(0, RoundingMode.HALF_UP)
                                .longValue();
                        if (extraPaise > maxExtraPaise) {
                            throw new BadRequestException("Extra charges exceed maximum allowed limit.");
                        }
                        if (extraPaise > 0) {
                            existing.setExtraAmountPaise(extraPaise);
                        }
                    }
                    if (request.getWorkSummary() != null && !request.getWorkSummary().isBlank()) {
                        String trimmed = request.getWorkSummary().trim();
                        if (trimmed.length() > 1000) {
                            throw new BadRequestException("Work summary cannot exceed 1000 characters.");
                        }
                        existing.setWorkSummary(trimmed);
                    }
                    // Do not auto-mark UPI or CASH as PAID at completion; CASH requires explicit provider confirmation.
                    if (existing.getPaymentStatus() == null || existing.getPaymentStatus().isBlank()) {
                        existing.setPaymentStatus(PaymentStatus.PENDING.name());
                    }
                }

                transaction.set(docRef, existing);
                return existing;
            }).get();

            if (targetStatus == BookingStatus.COMPLETED) {
                syncProviderCompletedJobs(providerId);
            }
            sendStatusChangeNotification(doc, targetStatus);
            return mapToResponse(doc, null, false);
        } catch (ResourceNotFoundException | UnauthorizedException | BadRequestException | ConflictException e) {
            throw e;
        } catch (ExecutionException e) {
            unwrapDomainException(e);
            log.error("Failed to update status for booking {}: {}", bookingId, e.getMessage());
            throw new RuntimeException("Error updating booking status: " + e.getMessage());
        } catch (Exception e) {
            log.error("Failed to update status for booking {}: {}", bookingId, e.getMessage());
            throw new RuntimeException("Error updating booking status: " + e.getMessage());
        }
    }

    public BookingResponse submitPaymentSelection(String bookingId, PaymentSelectionRequest request, String customerId) {
        try {
            String method = request.getPaymentMethod() != null ? request.getPaymentMethod().trim().toUpperCase() : "";
            if (!"CASH".equals(method) && !"UPI".equals(method)) {
                throw new BadRequestException("Payment method must be CASH or UPI.");
            }

            String rawUtr = request.getUtr() != null ? request.getUtr().trim().toUpperCase() : null;
            if ("UPI".equals(method)) {
                if (rawUtr == null || !Pattern.matches(utrRegex, rawUtr)) {
                    throw new BadRequestException("Please enter a valid 12-character alphanumeric UTR reference number.");
                }
            }

            BookingDoc doc = firestore.runTransaction(transaction -> {
                var docRef = firestore.collection("bookings").document(bookingId);
                var snap = transaction.get(docRef).get();
                if (!snap.exists()) {
                    throw new ResourceNotFoundException("Booking not found: " + bookingId);
                }
                BookingDoc existing = snap.toObject(BookingDoc.class);
                if (existing == null) {
                    throw new ResourceNotFoundException("Booking not found: " + bookingId);
                }
                existing.setId(bookingId);

                if (!Objects.equals(customerId, existing.getCustomerId())) {
                    throw new UnauthorizedException("You are not authorized to update payment for this booking.");
                }
                if (!BookingStatus.COMPLETED.name().equalsIgnoreCase(existing.getStatus())) {
                    throw new ConflictException("Payment option can only be selected after the service is completed.");
                }
                if (PaymentStatus.PAID.name().equalsIgnoreCase(existing.getPaymentStatus())) {
                    throw new ConflictException("This booking is already marked as PAID.");
                }

                if ("UPI".equals(method)) {
                    // Stopgap UTR uniqueness marker until a real payment gateway (Razorpay/Cashfree) with webhook verification is integrated.
                    var utrsCol = firestore.collection("payment_utrs");
                    if (utrsCol != null) {
                        var utrRef = utrsCol.document(rawUtr);
                        var utrSnap = transaction.get(utrRef).get();
                        if (utrSnap != null && utrSnap.exists()) {
                            String existingBookingId = utrSnap.getString("bookingId");
                            if (!Objects.equals(bookingId, existingBookingId)) {
                                throw new ConflictException("This UTR reference number has already been used for another booking.");
                            }
                        }
                        transaction.set(utrRef, Map.of(
                                "utr", rawUtr,
                                "bookingId", bookingId,
                                "customerId", customerId,
                                "createdAt", Date.from(clock.instant())
                        ));
                    }
                    existing.setPaymentUtr(rawUtr);
                } else {
                    existing.setPaymentUtr(null);
                }

                existing.setPaymentMethod(method);
                existing.setPaymentStatus(PaymentStatus.PENDING.name());
                existing.setPaymentSubmittedAt(Date.from(clock.instant()));
                transaction.set(docRef, existing);
                return existing;
            }).get();

            String serviceLabel = doc.getServiceName() != null ? doc.getServiceName() : "service";
            String msg = "UPI".equals(method)
                    ? "Customer submitted UPI payment (UTR: " + doc.getPaymentUtr() + ") for " + serviceLabel + ". Please verify and confirm."
                    : "Customer chose Cash payment for " + serviceLabel + ". Confirm once collected.";
            notifyUser(
                    doc.getProviderId(),
                    NotificationType.PAYMENT_CONFIRMED,
                    "UPI".equals(method) ? "Verify UPI Payment" : "Cash Payment Selected",
                    msg,
                    bookingId
            );

            return mapToResponse(doc, null, true, null);
        } catch (ResourceNotFoundException | UnauthorizedException | BadRequestException | ConflictException e) {
            throw e;
        } catch (ExecutionException e) {
            unwrapDomainException(e);
            log.error("Failed to submit payment selection for booking {}: {}", bookingId, e.getMessage());
            throw new RuntimeException("Error submitting payment details: " + e.getMessage());
        } catch (Exception e) {
            log.error("Failed to submit payment selection for booking {}: {}", bookingId, e.getMessage());
            throw new RuntimeException("Error submitting payment details: " + e.getMessage());
        }
    }

    public BookingResponse confirmCashReceived(String bookingId, String providerId) {
        try {
            BookingDoc doc = firestore.runTransaction(transaction -> {
                var docRef = firestore.collection("bookings").document(bookingId);
                var snap = transaction.get(docRef).get();
                if (!snap.exists()) {
                    throw new ResourceNotFoundException("Booking not found: " + bookingId);
                }
                BookingDoc existing = snap.toObject(BookingDoc.class);
                if (existing == null) {
                    throw new ResourceNotFoundException("Booking not found: " + bookingId);
                }
                existing.setId(bookingId);

                if (!Objects.equals(providerId, existing.getProviderId())) {
                    throw new ForbiddenException("You are not authorized to confirm payment for this booking.");
                }
                if (!BookingStatus.COMPLETED.name().equalsIgnoreCase(existing.getStatus())) {
                    throw new ConflictException("Payment can only be confirmed after the booking is COMPLETED.");
                }
                if (PaymentStatus.PAID.name().equalsIgnoreCase(existing.getPaymentStatus())) {
                    throw new ConflictException("Payment has already been confirmed for this booking.");
                }
                if (existing.getPaymentMethod() == null || "PAY_AFTER_SERVICE".equalsIgnoreCase(existing.getPaymentMethod())) {
                    existing.setPaymentMethod("CASH");
                }
                existing.setPaymentStatus(PaymentStatus.PAID.name());
                transaction.set(docRef, existing);
                return existing;
            }).get();

            boolean isUpi = "UPI".equalsIgnoreCase(doc.getPaymentMethod());
            notifyUser(
                    doc.getCustomerId(),
                    NotificationType.PAYMENT_CONFIRMED,
                    isUpi ? "UPI Payment Verified" : "Cash Payment Confirmed",
                    "Your provider verified " + (isUpi ? "UPI" : "cash") + " payment for " + (doc.getServiceName() != null ? doc.getServiceName() : "service") + ".",
                    bookingId
            );
            return mapToResponse(doc, null, false);
        } catch (ResourceNotFoundException | ForbiddenException | BadRequestException | ConflictException e) {
            throw e;
        } catch (ExecutionException e) {
            unwrapDomainException(e);
            log.error("Failed to confirm payment receipt for booking {}: {}", bookingId, e.getMessage());
            throw new RuntimeException("Error confirming payment: " + e.getMessage());
        } catch (Exception e) {
            log.error("Failed to confirm payment receipt for booking {}: {}", bookingId, e.getMessage());
            throw new RuntimeException("Error confirming payment: " + e.getMessage());
        }
    }

    /**
     * Lazy expiry on read: if a REQUESTED booking is older than REQUEST_EXPIRY_MS,
     * persist EXPIRED inside a Firestore transaction and update the in-memory doc.
     */
    public void lazyExpireIfStale(BookingDoc doc) {
        if (doc == null || doc.getId() == null || doc.getCreatedAt() == null) return;
        if (!BookingStatus.REQUESTED.name().equalsIgnoreCase(doc.getStatus())) return;
        long cutoffMs = clock.millis() - REQUEST_EXPIRY_MS;
        if (doc.getCreatedAt().getTime() > cutoffMs) return;

        try {
            var bookingsCol = firestore.collection("bookings");
            if (bookingsCol == null) return;
            var docRef = bookingsCol.document(doc.getId());
            if (docRef == null) return;

            Boolean expiredNow = firestore.runTransaction(tx -> {
                var snap = tx.get(docRef).get();
                if (snap == null || !snap.exists()) return false;
                BookingDoc current = snap.toObject(BookingDoc.class);
                if (current == null || current.getCreatedAt() == null) return false;
                if (!BookingStatus.REQUESTED.name().equalsIgnoreCase(current.getStatus())) return false;
                if (current.getCreatedAt().getTime() > clock.millis() - REQUEST_EXPIRY_MS) return false;
                current.setId(doc.getId());
                current.setStatus(BookingStatus.EXPIRED.name());
                current.setCancellationReason("Booking request expired after 10 minutes without provider acceptance.");
                tx.set(docRef, current);
                return true;
            }).get();

            if (Boolean.TRUE.equals(expiredNow)) {
                doc.setStatus(BookingStatus.EXPIRED.name());
                doc.setCancellationReason("Booking request expired after 10 minutes without provider acceptance.");
                notifyUser(
                        doc.getCustomerId(),
                        NotificationType.BOOKING_EXPIRED,
                        "Booking Request Expired",
                        String.format("Your %s request was not accepted within 10 minutes and has expired.",
                                doc.getServiceName() != null ? doc.getServiceName() : "service"),
                        doc.getId()
                );
            }
        } catch (Exception e) {
            log.debug("Skipped lazy expiry for booking {}: {}", doc.getId(), e.getMessage());
        }
    }

    /**
     * Automatically expires REQUESTED bookings unaccepted for more than 10 minutes.
     */
    @Scheduled(fixedDelay = 60_000L)
    public int expireStaleRequestedBookings() {
        int expiredCount = 0;
        try {
            var bookingsCol = firestore.collection("bookings");
            if (bookingsCol == null) return 0;
            var requestedSnap = bookingsCol.whereEqualTo("status", BookingStatus.REQUESTED.name()).get().get();
            if (requestedSnap == null || requestedSnap.isEmpty()) return 0;

            long cutoffMs = clock.millis() - REQUEST_EXPIRY_MS;
            for (var docSnap : requestedSnap.getDocuments()) {
                BookingDoc b = docSnap.toObject(BookingDoc.class);
                if (b == null || b.getCreatedAt() == null) continue;
                if (b.getCreatedAt().getTime() <= cutoffMs) {
                    b.setId(docSnap.getId());
                    b.setStatus(BookingStatus.EXPIRED.name());
                    b.setCancellationReason("Booking request expired after 10 minutes without provider acceptance.");
                    docSnap.getReference().set(b).get();
                    expiredCount++;
                    notifyUser(
                            b.getCustomerId(),
                            NotificationType.BOOKING_EXPIRED,
                            "Booking Request Expired",
                            String.format("Your %s request was not accepted within 10 minutes and has expired.",
                                    b.getServiceName() != null ? b.getServiceName() : "service"),
                            b.getId()
                    );
                }
            }
            if (expiredCount > 0) {
                log.info("Auto-expired {} stale REQUESTED bookings.", expiredCount);
            }
        } catch (Exception e) {
            log.warn("Error running stale REQUESTED booking expiry sweep: {}", e.getMessage());
        }
        return expiredCount;
    }

    private void sendStatusChangeNotification(BookingDoc doc, BookingStatus targetStatus) {
        String serviceName = doc.getServiceName() != null ? doc.getServiceName() : "service";
        String providerName = doc.getProviderName() != null ? doc.getProviderName() : "Your provider";
        switch (targetStatus) {
            case ACCEPTED -> notifyUser(doc.getCustomerId(), NotificationType.BOOKING_ACCEPTED,
                    "Booking Accepted", providerName + " accepted your " + serviceName + " booking.", doc.getId());
            case REJECTED -> notifyUser(doc.getCustomerId(), NotificationType.BOOKING_REJECTED,
                    "Booking Declined", providerName + " declined your " + serviceName + " booking request.", doc.getId());
            case ON_THE_WAY -> notifyUser(doc.getCustomerId(), NotificationType.PROVIDER_ON_THE_WAY,
                    "Provider On The Way", providerName + " is on the way for your " + serviceName + " booking.", doc.getId());
            case ARRIVED -> notifyUser(doc.getCustomerId(), NotificationType.PROVIDER_ARRIVED,
                    "Provider Arrived", providerName + " has arrived at your doorstep. Share your 4-digit Start OTP.", doc.getId());
            case IN_PROGRESS -> notifyUser(doc.getCustomerId(), NotificationType.SERVICE_STARTED,
                    "Service Started", providerName + " verified the Start OTP and began " + serviceName + ".", doc.getId());
            case COMPLETED -> notifyUser(doc.getCustomerId(), NotificationType.SERVICE_COMPLETED,
                    "Service Completed", providerName + " marked your " + serviceName + " booking as completed.", doc.getId());
            case CANCELLED -> notifyUser(doc.getCustomerId(), NotificationType.BOOKING_CANCELLED,
                    "Booking Cancelled", providerName + " cancelled your " + serviceName + " booking.", doc.getId());
            default -> {}
        }
    }

    private void notifyUser(String userId, NotificationType type, String title, String message, String bookingId) {
        if (notificationService == null || userId == null || userId.isBlank()) {
            return;
        }
        notificationService.createNotification(userId, type, title, message, bookingId);
    }

    private void validateAllowedTransition(BookingStatus current, BookingStatus target, String role) {
        Map<BookingStatus, Set<String>> allowedTargets = ALLOWED_TRANSITIONS.get(current);
        Set<String> allowedRoles = allowedTargets != null ? allowedTargets.get(target) : null;
        if (allowedRoles == null || !allowedRoles.contains(role)) {
            throw new ConflictException(
                    "Invalid status transition from " + current + " to " + target + " for role " + role);
        }
    }

    private void enforceCustomerAbuseLimits(String customerId) {
        if (customerId == null || customerId.isBlank()) return;
        try {
            var bookingsCol = firestore.collection("bookings");
            if (bookingsCol == null) return;

            if (maxConcurrentRequested > 0) {
                var requestedQuery = bookingsCol
                        .whereEqualTo("customerId", customerId)
                        .whereEqualTo("status", BookingStatus.REQUESTED.name());
                if (requestedQuery != null) {
                    var reqSnap = requestedQuery.get().get();
                    if (reqSnap != null && reqSnap.size() >= maxConcurrentRequested) {
                        throw new RateLimitExceededException(
                                "You already have " + maxConcurrentRequested + " pending booking requests. Please wait for a response or cancel one.",
                                60);
                    }
                }
            }

            if (maxCancellations24h > 0) {
                var cancelledQuery = bookingsCol
                        .whereEqualTo("cancelledBy", customerId)
                        .whereEqualTo("status", BookingStatus.CANCELLED.name());
                if (cancelledQuery != null) {
                    var cancelSnap = cancelledQuery.get().get();
                    if (cancelSnap != null && !cancelSnap.isEmpty()) {
                        long cutoff = clock.millis() - 86_400_000L;
                        long recentCount = cancelSnap.getDocuments().stream()
                                .map(d -> d.toObject(BookingDoc.class))
                                .filter(Objects::nonNull)
                                .filter(b -> {
                                    Date ts = b.getCancelledAt() != null ? b.getCancelledAt() : b.getCreatedAt();
                                    return ts != null && ts.getTime() >= cutoff;
                                })
                                .count();
                        if (recentCount >= maxCancellations24h) {
                            throw new RateLimitExceededException(
                                    "You have reached the limit of " + maxCancellations24h + " cancellations in 24 hours.",
                                    3600);
                        }
                    }
                }
            }
        } catch (RateLimitExceededException e) {
            throw e;
        } catch (Exception e) {
            log.debug("Skipped customer abuse limit check: {}", e.getMessage());
        }
    }

    private String resolveStartOtpInTx(com.google.cloud.firestore.Transaction transaction, DocumentReference bookingRef, BookingDoc doc) {
        try {
            if (bookingRef != null) {
                var secretsCol = bookingRef.collection("secrets");
                if (secretsCol != null) {
                    var otpRef = secretsCol.document("otp");
                    if (otpRef != null) {
                        var otpSnap = transaction.get(otpRef).get();
                        if (otpSnap != null && otpSnap.exists()) {
                            String secretOtp = otpSnap.getString("startOtp");
                            if (secretOtp != null && !secretOtp.isBlank()) {
                                return secretOtp;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Could not read secret OTP in tx for booking {}: {}", doc != null ? doc.getId() : null, e.getMessage());
        }
        return doc != null ? doc.getStartOtp() : null;
    }

    private boolean isAdminUserInTx(com.google.cloud.firestore.Transaction transaction, String uid) {
        if (uid == null || uid.isBlank()) return false;
        try {
            var usersCol = firestore.collection("users");
            if (usersCol == null) return false;
            var userRef = usersCol.document(uid);
            if (userRef == null) return false;
            var snap = transaction.get(userRef).get();
            if (snap != null && snap.exists()) {
                return "ADMIN".equalsIgnoreCase(snap.getString("role"));
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void unwrapDomainException(ExecutionException e) {
        Throwable c = e.getCause();
        if (c instanceof RuntimeException re) {
            throw re;
        }
    }

    private void syncProviderCompletedJobs(String providerId) {
        try {
            var bookingsCol = firestore.collection("bookings");
            var providersCol = firestore.collection("providers");
            if (bookingsCol == null || providersCol == null) return;
            var completedSnap = bookingsCol
                    .whereEqualTo("providerId", providerId)
                    .whereEqualTo("status", BookingStatus.COMPLETED.name())
                    .get().get();
            int actualCount = completedSnap != null ? completedSnap.size() : 0;
            providersCol.document(providerId).update("completedJobs", actualCount).get();
        } catch (Exception e) {
            log.warn("Failed to sync completed jobs for provider {}: {}", providerId, e.getMessage());
        }
    }

    public BookingResponse mapToResponse(BookingDoc doc, String customerEmail) {
        return mapToResponse(doc, customerEmail, false, null);
    }

    public BookingResponse mapToResponse(BookingDoc doc, String customerEmail, boolean includeOtps) {
        return mapToResponse(doc, customerEmail, includeOtps, doc != null ? doc.getStartOtp() : null);
    }

    public BookingResponse mapToResponse(BookingDoc doc, String customerEmail, boolean includeOtps, String resolvedStartOtp) {
        BigDecimal amountRupees = doc.getAmount() != null
                ? BigDecimal.valueOf(doc.getAmount()).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;

        LocalDate sDate = null;
        if (doc.getScheduledDate() != null) {
            try { sDate = LocalDate.parse(doc.getScheduledDate()); } catch (Exception ignored) {}
        }

        LocalTime sTime = null;
        if (doc.getScheduledTime() != null) {
            try { sTime = LocalTime.parse(doc.getScheduledTime()); } catch (Exception ignored) {}
        }

        BookingStatus parsedStatus = doc.getStatus() != null ? BookingStatus.valueOf(doc.getStatus()) : BookingStatus.REQUESTED;
        boolean activeForContact = Set.of(
                BookingStatus.ACCEPTED,
                BookingStatus.ON_THE_WAY,
                BookingStatus.ARRIVED,
                BookingStatus.IN_PROGRESS
        ).contains(parsedStatus);
        boolean withinCompletedGrace = parsedStatus == BookingStatus.COMPLETED
                && doc.getCompletedAt() != null
                && (clock.millis() - doc.getCompletedAt().getTime()) <= contactGraceSeconds * 1000L;
        boolean exposeProviderPhone = activeForContact || parsedStatus == BookingStatus.COMPLETED;
        boolean exposeCustomerContact = includeOtps || activeForContact || withinCompletedGrace;
        boolean contactExpired = !includeOtps && !exposeCustomerContact && Set.of(
                BookingStatus.COMPLETED,
                BookingStatus.CANCELLED,
                BookingStatus.REJECTED,
                BookingStatus.EXPIRED
        ).contains(parsedStatus);

        String visibleStartOtp = includeOtps
                ? (resolvedStartOtp != null && !resolvedStartOtp.isBlank() ? resolvedStartOtp : doc.getStartOtp())
                : null;

        // Dual-read customer contact from bookings/{id}/private/contact with fallback to legacy main doc fields
        String resolvedCustomerPhone = null;
        String resolvedAddress = null;
        Double resolvedLat = null;
        Double resolvedLng = null;
        if (exposeCustomerContact) {
            resolvedCustomerPhone = doc.getCustomerPhone();
            resolvedAddress = doc.getAddress();
            resolvedLat = doc.getLatitude();
            resolvedLng = doc.getLongitude();
            if (resolvedCustomerPhone == null || resolvedAddress == null) {
                Map<String, Object> privContact = resolvePrivateContact(doc.getId());
                if (privContact != null) {
                    if (resolvedCustomerPhone == null && privContact.get("customerPhone") instanceof String s) {
                        resolvedCustomerPhone = s;
                    }
                    if (resolvedAddress == null && privContact.get("address") instanceof String s) {
                        resolvedAddress = s;
                    }
                    if (privContact.get("latitude") instanceof Number n) {
                        resolvedLat = n.doubleValue();
                    }
                    if (privContact.get("longitude") instanceof Number n) {
                        resolvedLng = n.doubleValue();
                    }
                }
            }
        }

        // Expose provider UPI ID ONLY to customer after COMPLETED
        String providerUpiId = null;
        if (includeOtps && parsedStatus == BookingStatus.COMPLETED) {
            providerUpiId = resolveProviderUpiId(doc.getProviderId());
        }

        return BookingResponse.builder()
                .id(doc.getId())
                .customerId(doc.getCustomerId())
                .customerName(doc.getCustomerName())
                .customerPhone(resolvedCustomerPhone)
                .customerEmail(customerEmail)
                .providerId(doc.getProviderId())
                .providerName(doc.getProviderName())
                .providerPhone(exposeProviderPhone ? doc.getProviderPhone() : null)
                .providerUpiId(providerUpiId)
                .distanceKm(doc.getApproximateDistanceKm())
                .serviceId(doc.getServiceId())
                .serviceName(doc.getServiceName())
                .description(doc.getDescription())
                .latitude(resolvedLat)
                .longitude(resolvedLng)
                .address(resolvedAddress)
                .areaLabel(doc.getAreaLabel())
                .contactExpired(contactExpired)
                .scheduledDate(sDate)
                .scheduledTime(sTime)
                .estimatedDurationMins(doc.getEstimatedDurationMins())
                .status(parsedStatus)
                .cancelledBy(doc.getCancelledBy())
                .cancellationReason(doc.getCancellationReason())
                .amount(amountRupees)
                .extraAmount(doc.getExtraAmountPaise() != null
                        ? BigDecimal.valueOf(doc.getExtraAmountPaise()).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO)
                .totalAmount(amountRupees.add(doc.getExtraAmountPaise() != null
                        ? BigDecimal.valueOf(doc.getExtraAmountPaise()).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO))
                .workSummary(doc.getWorkSummary())
                .paymentMethod(doc.getPaymentMethod())
                .paymentStatus(doc.getPaymentStatus() != null ? PaymentStatus.valueOf(doc.getPaymentStatus()) : PaymentStatus.PENDING)
                .paymentUtr(doc.getPaymentUtr())
                .startOtp(visibleStartOtp)
                .completionOtp(null)
                .acceptedAt(toLocalDateTime(doc.getAcceptedAt()))
                .onTheWayAt(toLocalDateTime(doc.getOnTheWayAt()))
                .arrivedAt(toLocalDateTime(doc.getArrivedAt()))
                .inProgressAt(toLocalDateTime(doc.getInProgressAt()))
                .completedAt(toLocalDateTime(doc.getCompletedAt()))
                .createdAt(toLocalDateTime(doc.getCreatedAt()))
                .build();
    }

    private String resolveStartOtp(String bookingId, BookingDoc doc) {
        if (bookingId != null) {
            try {
                var bookingsCol = firestore.collection("bookings");
                if (bookingsCol != null) {
                    var bookingRef = bookingsCol.document(bookingId);
                    if (bookingRef != null) {
                        var secretsCol = bookingRef.collection("secrets");
                        if (secretsCol != null) {
                            var otpRef = secretsCol.document("otp");
                            if (otpRef != null) {
                                var otpSnap = otpRef.get().get();
                                if (otpSnap != null && otpSnap.exists()) {
                                    String secretOtp = otpSnap.getString("startOtp");
                                    if (secretOtp != null && !secretOtp.isBlank()) {
                                        return secretOtp;
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("Could not read secret OTP for booking {}: {}", bookingId, e.getMessage());
            }
        }
        return doc != null ? doc.getStartOtp() : null;
    }

    private boolean isAdminUser(String uid) {
        if (uid == null || uid.isBlank()) return false;
        try {
            var usersCol = firestore.collection("users");
            if (usersCol == null) return false;
            var userRef = usersCol.document(uid);
            if (userRef == null) return false;
            var snap = userRef.get().get();
            if (snap != null && snap.exists()) {
                return "ADMIN".equalsIgnoreCase(snap.getString("role"));
            }
        } catch (Exception ignored) {}
        return false;
    }

    private String buildCoarseAreaLabel(BookingRequest request) {
        if (request == null) return "Local area";
        if (request.getCity() != null && !request.getCity().isBlank()) {
            if (request.getState() != null && !request.getState().isBlank()) {
                return request.getCity().trim() + ", " + request.getState().trim();
            }
            return request.getCity().trim();
        }
        String addr = request.getAddress();
        if (addr != null && !addr.isBlank()) {
            String[] parts = addr.split(",");
            if (parts.length >= 3) {
                return parts[parts.length - 2].trim() + ", " + parts[parts.length - 1].trim();
            }
            if (parts.length == 2) {
                return parts[1].trim();
            }
        }
        return "Nearby service area";
    }

    private Map<String, Object> resolvePrivateContact(String bookingId) {
        if (bookingId == null || bookingId.isBlank()) return null;
        try {
            var bookingsCol = firestore.collection("bookings");
            if (bookingsCol == null) return null;
            var bookingRef = bookingsCol.document(bookingId);
            if (bookingRef == null) return null;
            var privCol = bookingRef.collection("private");
            if (privCol == null) return null;
            var contactRef = privCol.document("contact");
            if (contactRef == null) return null;
            var snap = contactRef.get().get();
            if (snap != null && snap.exists()) {
                return snap.getData();
            }
        } catch (Exception e) {
            log.debug("Could not read private contact for booking {}: {}", bookingId, e.getMessage());
        }
        return null;
    }

    private String resolveProviderUpiId(String providerId) {
        if (providerId == null || providerId.isBlank()) return null;
        try {
            var privCol = firestore.collection("provider_private");
            if (privCol == null) return null;
            var privRef = privCol.document(providerId);
            if (privRef == null) return null;
            var snap = privRef.get().get();
            if (snap != null && snap.exists()) {
                String upi = snap.getString("upiId");
                if (upi != null && !upi.isBlank()) {
                    return upi;
                }
            }
        } catch (Exception e) {
            log.debug("Could not read provider upiId for {}: {}", providerId, e.getMessage());
        }
        return null;
    }

    private LocalDateTime toLocalDateTime(Date date) {
        if (date == null) return null;
        return date.toInstant().atZone(IST_ZONE).toLocalDateTime();
    }
}
