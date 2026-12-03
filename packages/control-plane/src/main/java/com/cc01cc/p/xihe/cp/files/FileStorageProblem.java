package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

/** Maps stable file-storage failures onto HTTP problem responses. */
final class FileStorageProblem {

    private FileStorageProblem() {
    }

    static ResponseEntity<Map<String, Object>> response(FileStorageException failure) {
        return switch (failure.code()) {
            case INVALID_REQUEST -> problem(HttpStatus.BAD_REQUEST, failure, "Invalid file request");
            case FILE_NOT_FOUND -> problem(HttpStatus.NOT_FOUND, failure, "File not found");
            case BLOB_QUARANTINED -> problem(
                    HttpStatus.CONFLICT, failure, "File content is quarantined");
            case FILE_STORAGE_ROOT_IN_USE -> problem(
                    HttpStatus.CONFLICT, failure, "File storage root is in use");
            case BLOB_ROOT_UNAVAILABLE -> problem(
                    HttpStatus.SERVICE_UNAVAILABLE, failure,
                    "File storage is temporarily unavailable");
            case FILE_STORAGE_CAPACITY_EXCEEDED -> problem(
                    HttpStatus.INSUFFICIENT_STORAGE, failure,
                    "File storage capacity is exhausted");
            case BLOB_BACKEND_UNSUPPORTED, BLOB_SIZE_MISMATCH, BLOB_CONTENT_LOST,
                    STORAGE_ROOT_CONFIG_INVALID -> problem(
                            HttpStatus.INTERNAL_SERVER_ERROR, failure,
                            "File storage is unavailable");
        };
    }

    private static ResponseEntity<Map<String, Object>> problem(
            HttpStatus status, FileStorageException failure, String detail) {
        return ProblemDetailsHandler.problemResponse(
                status, failure.code().name(), detail);
    }
}
