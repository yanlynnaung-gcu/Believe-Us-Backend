package com.believeus.location.model.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CallStatusRequest {
    @JsonAlias({"isInCall", "inCall"})
    private Boolean isInCall;

    private String callType;

    public boolean isInCallFlag() {
        return Boolean.TRUE.equals(isInCall);
    }

    public String normalizedCallType() {
        if (!isInCallFlag()) {
            return "NONE";
        }
        if (callType == null || callType.isBlank()) {
            return "CELLULAR";
        }
        String upper = callType.trim().toUpperCase();
        return switch (upper) {
            case "MULTIMEDIA", "VOIP" -> "MULTIMEDIA";
            case "CELLULAR" -> "CELLULAR";
            case "NONE" -> "CELLULAR";
            default -> "CELLULAR";
        };
    }
}
