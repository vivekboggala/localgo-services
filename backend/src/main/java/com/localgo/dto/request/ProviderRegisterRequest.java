package com.localgo.dto.request;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class ProviderRegisterRequest {
    private String uid;

    @NotBlank(message = "Full name is required")
    private String name;

    @NotBlank(message = "Email is required")
    @Email(message = "Invalid email format")
    private String email;

    @NotBlank(message = "Phone number is required")
    private String phone;

    private String password;

    private String otpVerificationToken;

    @NotBlank(message = "Business/Service description is required")
    @Size(max = 1000, message = "Description cannot exceed 1000 characters")
    private String description;

    @NotNull(message = "Experience years is required")
    @Min(value = 0, message = "Experience years cannot be negative")
    @Max(value = 80, message = "Experience years cannot exceed 80")
    private Integer experienceYears;

    private String address;
    private String city;
    private String state;
    private String country;
    private String postalCode;

    @NotNull(message = "Latitude is required")
    private Double latitude;

    @NotNull(message = "Longitude is required")
    private Double longitude;

    private String serviceArea;

    @DecimalMin(value = "1.0", message = "Service radius must be at least 1 km")
    @DecimalMax(value = "100.0", message = "Service radius cannot exceed 100 km")
    private Double serviceRadiusKm = 10.0;

    @NotBlank(message = "Primary service category ID is required")
    private String primaryServiceId;

    @NotNull(message = "Starting price is required")
    @DecimalMin(value = "1.00", message = "Starting price must be at least 1.00")
    @DecimalMax(value = "100000.00", message = "Starting price cannot exceed 100000.00")
    private Double startingPrice; // in Rupees from UI
}
