package com.microchip.lambda_core.domain.dto;

import java.util.UUID;

public record ShareFileResource(UUID shareId, UUID fileId, String name, String contentType, long sizeBytes) {

}
