package com.speedbet.api.user;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public class AuthDtos {

    public record RegisterRequest(
            @Email(message = "Enter a valid email address")
            @NotBlank(message = "Email is required") String email,
            @NotBlank(message = "Password is required")
            @Size(min = 6, message = "Password must be at least 6 characters") String password,
            @NotBlank(message = "First name is required") String firstName,
            @NotBlank(message = "Last name is required") String lastName,
            String phone,
            String country,
            @NotBlank(message = "Referral code is required") String ref
    ) {}

    public record LoginRequest(
            @Email @NotBlank String email,
            @NotBlank String password
    ) {}

    public record AuthResponse(
            String accessToken,
            String tokenType,
            UserDto user,
            boolean mustSetup2fa,
            // Register-only: null unless a referral code was supplied. False
            // means the code was unrecognised, expired, deactivated, or the
            // user's own (self-referral) — registration still succeeded, just
            // without attribution. Omitted from JSON when null (NON_NULL).
            Boolean refValid
    ) {
        public AuthResponse(String accessToken, UserDto user) {
            this(accessToken, "Bearer", user, false, null);
        }

        public AuthResponse(String accessToken, UserDto user, Boolean refValid) {
            this(accessToken, "Bearer", user, false, refValid);
        }

        public AuthResponse withMustSetup2fa(boolean value) {
            return new AuthResponse(accessToken, tokenType, user, value, refValid);
        }
    }

    public record UserDto(
            String id,
            String email,
            String firstName,
            String lastName,
            String phone,
            String country,
            String role,
            String themePreference,
            boolean hasReferral
    ) {
        public static UserDto from(User u) {
            return new UserDto(
                    u.getId().toString(),
                    u.getEmail(),
                    u.getFirstName(),
                    u.getLastName(),
                    u.getPhone(),
                    u.getCountry(),
                    u.getRole().name(),
                    u.getThemePreference(),
                    u.getReferredViaLinkId() != null
            );
        }
    }

    public record UpdateProfileRequest(
            String firstName,
            String lastName,
            String phone,
            String country,
            String themePreference
    ) {}

    public record DemoLoginRequest(String role) {}
}