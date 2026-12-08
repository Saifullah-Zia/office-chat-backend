package com.officechat.office_chat_backend.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

public record LoginRequest(
        @Email @NotBlank String email,
        @NotBlank String password
) {
    /** A space picked up from a phone keyboard's autocomplete shouldn't fail the email check. */
    public LoginRequest {
        email = email == null ? null : email.trim();
    }
}