package com.microchip.lambda_core.service.exceptions;

// Personal storage is closed for maintenance; the whole /api/files API returns 503.
public class UserStorageDisabledException extends RuntimeException {

    public UserStorageDisabledException() {
        super("Личное хранилище временно недоступно");
    }
}
