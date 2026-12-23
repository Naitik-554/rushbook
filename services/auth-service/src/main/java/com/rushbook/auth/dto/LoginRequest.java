package com.rushbook.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** No format rules beyond "present": a login must not reveal which passwords would be valid. */
public record LoginRequest(
        @NotBlank @Size(max = 254) String email,
        @NotNull @Size(max = 72) String password) {

    @Override
    public String toString() {
        return "LoginRequest[email=***, password=***]";
    }
}
