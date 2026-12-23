package com.rushbook.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** {@code toString} hides the password so a debug log of the request can never leak it. */
public record RegisterRequest(
        @NotBlank @Email @Size(max = 254) String email,
        @NotNull @Size(min = 8, max = 72) String password) {

    @Override
    public String toString() {
        return "RegisterRequest[email=***, password=***]";
    }
}
