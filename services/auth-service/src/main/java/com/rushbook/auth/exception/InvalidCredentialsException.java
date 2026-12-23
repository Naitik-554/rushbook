package com.rushbook.auth.exception;

import com.rushbook.web.problem.BusinessException;

/**
 * 401 for BOTH "no such email" and "wrong password": one message, so the response never tells an attacker
 * which emails have accounts (user enumeration).
 */
public class InvalidCredentialsException extends BusinessException {

    public InvalidCredentialsException() {
        super(ErrorCode.INVALID_CREDENTIALS, "Invalid email or password");
    }
}
