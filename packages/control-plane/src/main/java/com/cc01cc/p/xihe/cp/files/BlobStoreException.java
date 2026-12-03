package com.cc01cc.p.xihe.cp.files;

/** Stable failure codes for the physical blob store. */
public final class BlobStoreException extends RuntimeException {

    public enum Code {
        INVALID_KEY,
        INPUT_REQUIRED,
        TOO_LARGE,
        QUOTA_EXCEEDED,
        MISSING,
        CORRUPT,
        IO_FAILED
    }

    private final Code code;

    public BlobStoreException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public BlobStoreException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
