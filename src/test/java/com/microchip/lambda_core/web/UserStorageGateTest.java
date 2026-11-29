package com.microchip.lambda_core.web;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.microchip.lambda_core.service.exceptions.UserStorageDisabledException;
import org.junit.jupiter.api.Test;

class UserStorageGateTest {

    @Test
    void disabledGateRefusesEveryCall() {
        UserStorageGate open = new UserStorageGate(true);
        assertDoesNotThrow(open::requireEnabled);

        UserStorageGate closed = new UserStorageGate(false);
        assertThrows(UserStorageDisabledException.class, closed::requireEnabled);
    }
}
