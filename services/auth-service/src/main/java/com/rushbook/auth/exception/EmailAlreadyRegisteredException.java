package com.rushbook.auth.exception;

import com.rushbook.web.problem.BusinessException;

/** 409: unique key uq_users_email rejected the insert. */
public class EmailAlreadyRegisteredException extends BusinessException {

    public EmailAlreadyRegisteredException() {
        super(ErrorCode.EMAIL_ALREADY_REGISTERED, "An account with this email already exists");
    }
}
