package com.microchip.lambda_core.web;

import com.microchip.lambda_core.service.exceptions.UserStorageDisabledException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

// One switch for the whole personal-storage API. Default is open; production sets
// LAMBDA_USER_FILES_ENABLED=false while the storage is under maintenance.
@Component
public class UserStorageGate {

    private final boolean enabled;

    public UserStorageGate(@Value("${lambda.storage.user-files-enabled:true}") boolean enabled) {
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    public void requireEnabled() {
        if (!enabled) {
            throw new UserStorageDisabledException();
        }
    }
}
