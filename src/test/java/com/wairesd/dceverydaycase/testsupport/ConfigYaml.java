package com.wairesd.dceverydaycase.testsupport;

import java.util.ArrayList;
import java.util.List;

/**
 * Writes a {@code config.yml} for the tests through the real Configurate mapping.
 *
 * <p>The point is not to build an object graph the plugin would never read: the text produced here goes
 * through {@link com.wairesd.dceverydaycase.config.ConfigManager} and the shipped
 * {@link com.wairesd.dceverydaycase.config.models.RootConfig}, so a renamed or mistyped setting key fails
 * a test instead of silently falling back to a default. The {@code async_settings} block is only written
 * when a test asks for it, which keeps the "older config file" case covered.
 */
public final class ConfigYaml {

    private String caseName = "DCEveryDayCase";
    private int keysAmount = 1;
    private long claimCooldown = 86400L;
    private String newPlayerChoice = "case";
    private boolean turnOffDailyCaseLogic;
    private boolean debug;
    private final List<String> async = new ArrayList<>();

    private ConfigYaml() {
    }

    public static ConfigYaml config() {
        return new ConfigYaml();
    }

    public ConfigYaml caseName(String value) {
        this.caseName = value;
        return this;
    }

    public ConfigYaml keysAmount(int value) {
        this.keysAmount = value;
        return this;
    }

    /** Cooldown in seconds, exactly as {@code claim_cooldown} means it. */
    public ConfigYaml claimCooldownSeconds(long value) {
        this.claimCooldown = value;
        return this;
    }

    public ConfigYaml newPlayerChoice(String value) {
        this.newPlayerChoice = value;
        return this;
    }

    public ConfigYaml turnOffDailyCaseLogic(boolean value) {
        this.turnOffDailyCaseLogic = value;
        return this;
    }

    public ConfigYaml debug(boolean value) {
        this.debug = value;
        return this;
    }

    public ConfigYaml keyCacheTtlMillis(long value) {
        return async("key_cache_ttl_ms", value);
    }

    public ConfigYaml requestTimeoutMillis(long value) {
        return async("request_timeout_ms", value);
    }

    public ConfigYaml retryBackoffMillis(long value) {
        return async("retry_backoff_ms", value);
    }

    public ConfigYaml logThrottleMillis(long value) {
        return async("log_throttle_ms", value);
    }

    /** Short DonateCase deadlines plus a short backoff, so a test can watch a timeout inside seconds. */
    public ConfigYaml fastFail() {
        return requestTimeoutMillis(150)
                .retryBackoffMillis(100)
                .keyCacheTtlMillis(0)
                .logThrottleMillis(1_000);
    }

    private ConfigYaml async(String key, long value) {
        async.add("    " + key + ": " + value);
        return this;
    }

    public String build() {
        StringBuilder out = new StringBuilder();
        out.append("DCEveryDayCase:\n");
        out.append("  case_settings:\n");
        out.append("    case_name: ").append(caseName).append('\n');
        out.append("    keys_amount: ").append(keysAmount).append('\n');
        out.append("    claim_cooldown: ").append(claimCooldown).append('\n');
        out.append("    new_player_choice: ").append(newPlayerChoice).append('\n');
        out.append("    turn_off_daily_case_logic: ").append(turnOffDailyCaseLogic).append('\n');
        out.append("  debug: ").append(debug).append('\n');
        out.append("  Languages: en_US\n");
        if (!async.isEmpty()) {
            out.append("  async_settings:\n");
            for (String line : async) {
                out.append(line).append('\n');
            }
        }
        out.append("config:\n");
        out.append("  version: 1\n");
        out.append("  type: CONFIG\n");
        return out.toString();
    }
}
