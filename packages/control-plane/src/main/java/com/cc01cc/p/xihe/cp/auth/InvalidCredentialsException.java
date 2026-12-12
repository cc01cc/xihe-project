package com.cc01cc.p.xihe.cp.auth;

/**
 * Credential-only failure (unknown account, wrong password, or an account that cannot log in).
 * Callers may count this for login lockout; workspace/token failures are not
 * credentials and must not be counted.
 */
public class InvalidCredentialsException extends IllegalArgumentException {

    public InvalidCredentialsException(String message) {
        super(message);
    }
}
