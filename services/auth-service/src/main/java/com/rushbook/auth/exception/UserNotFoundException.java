package com.rushbook.auth.exception;

import com.rushbook.web.problem.BusinessException;

/** 404: a valid token whose subject no longer exists. */
public class UserNotFoundException extends BusinessException {

    public UserNotFoundException() {
        super(ErrorCode.USER_NOT_FOUND, "User not found");
    }
}
