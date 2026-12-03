package com.cc01cc.p.xihe.cp.files;

/** Stable failures for CP file metadata operations. */
public final class FileStorageException extends RuntimeException {

    public enum Code {
        INVALID_REQUEST,
        BLOB_BACKEND_UNSUPPORTED,
        BLOB_QUARANTINED,
        BLOB_SIZE_MISMATCH,
        BLOB_CONTENT_LOST,
        BLOB_ROOT_UNAVAILABLE,
        FILE_STORAGE_CAPACITY_EXCEEDED,
        FILE_STORAGE_ROOT_IN_USE,
        STORAGE_ROOT_CONFIG_INVALID,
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
