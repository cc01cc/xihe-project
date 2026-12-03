package com.cc01cc.p.xihe.cp.files;

/** Stable failures for CP file metadata operations. */
public final class FileStorageException extends RuntimeException {

    public enum Code {
        INVALID_REQUEST,
        BLOB_BACKEND_UNSUPPORTED,
        BLOB_QUARANTINED,
        BLOB_SIZE_MISMATCH,
        BLOB_CONTENT_LOST,
        FILE_NOT_FOUND
    }

    private final Code code;

    public FileStorageException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public FileStorageException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
