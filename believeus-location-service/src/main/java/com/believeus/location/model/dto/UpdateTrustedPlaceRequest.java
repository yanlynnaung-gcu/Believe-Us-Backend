package com.believeus.location.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import lombok.*;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UpdateTrustedPlaceRequest {

    @NotBlank(message = "Place name is required")
    private String name;

    private String iconName;

    private Double latitude;

    private Double longitude;

    @Positive(message = "Radius must be positive")
    private Double radiusMeters;

    private Boolean notifyArrival;

    private Boolean notifyDeparture;
}
