package com.microchip.lambda_core.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "lambda.storage")
public record StorageProperties(
        @DefaultValue("/srv/lambda") String root,
        @DefaultValue("2147483648") long maxFileBytes, // 2 GiB per exchange
        @DefaultValue("5000000000") long quotaDefaultBytes, // 5 GB per account
        @DefaultValue("20000000000") long shareTotalBytes, // 20 GB across exchanges
        @DefaultValue("1073741824") long minFreeBytes) { // 1gb
}
