package com.wairesd.dceverydaycase.config.models;

import org.spongepowered.configurate.objectmapping.ConfigSerializable;
import org.spongepowered.configurate.objectmapping.meta.Setting;

/**
 * Tuning for the asynchronous execution model. Every setting is optional: an existing
 * {@code config.yml} without an {@code async_settings} block keeps the defaults below, which reproduce
 * the rhythm of version 2.3 - one pass per second and one key check per player per second.
 */
@ConfigSerializable
public class AsyncSettings {

    /** How long a confirmed key count may be reused before DonateCase is asked again, in ms. */
    @Setting("key_cache_ttl_ms")
    public long keyCacheTtlMillis = 1000;

    /** How long a DonateCase answer may take before the request is dropped, in ms. */
    @Setting("request_timeout_ms")
    public long requestTimeoutMillis = 5000;

    /**
     * How long a player is left alone after a result could not be confirmed, in ms. Also the length of
     * the first pause of the whole feature, which doubles while DonateCase keeps failing.
     */
    @Setting("retry_backoff_ms")
    public long retryBackoffMillis = 5000;

    /** Minimum interval between two identical log messages, in ms. */
    @Setting("log_throttle_ms")
    public long logThrottleMillis = 60000;
}
