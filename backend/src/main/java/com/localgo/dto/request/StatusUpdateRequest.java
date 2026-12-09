package com.localgo.dto.request;

import com.localgo.enums.BookingStatus;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.math.BigDecimal;

@Data
public class StatusUpdateRequest {
    @NotNull(message = "Target status is required")
    private BookingStatus status;

    @Size(max = 500, message = "Cancellation reason cannot exceed 500 characters")
    private String cancellationReason;

    private String otp;

    @DecimalMin(value = "0.00", message = "Extra charges cannot be negative")
    @DecimalMax(value = "50000.00", message = "Extra charges cannot exceed 50000.00")
    private BigDecimal extraCharges;

    @Size(max = 1000, message = "Work summary cannot exceed 1000 characters")
    private String workSummary;
}
