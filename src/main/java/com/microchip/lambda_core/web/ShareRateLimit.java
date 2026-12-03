package com.microchip.lambda_core.web;

import com.microchip.lambda_core.service.exceptions.TooManyRequestsException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class ShareRateLimit {

    private final Window codes = new Window(30, 120);
    private final Window uploads = new Window(120, 480);

    void create(String address) {
        codes.take(address);
    }

    void upload(String address) {
        uploads.take(address);
    }

    private static class Window {

        private final int perAddress;
        private final int totalLimit;
        private final Map<String, Integer> byAddress = new HashMap<>();
        private long minute = -1;
        private int total;

        Window(int perAddress, int totalLimit) {
            this.perAddress = perAddress;
            this.totalLimit = totalLimit;
        }

        synchronized void take(String address) {
            long now = Instant.now().getEpochSecond() / 60;
            if (minute != now) {
                minute = now;
                byAddress.clear();
                total = 0;
            }
            int count = byAddress.getOrDefault(address, 0);
            if (count >= perAddress || total >= totalLimit) {
                throw new TooManyRequestsException();
            }
            byAddress.put(address, count + 1);
            total++;
        }
    }
}
