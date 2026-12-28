package com.wairesd.dceverydaycase.api;

import com.wairesd.dceverydaycase.service.DailyCaseService;

import java.util.HashMap;
import java.util.Map;

/**
 * Read-side view of {@link DailyCaseService}.
 *
 * <p>Every method answers from memory, so another plugin can call them from its own thread without
 * pulling the server thread into a database wait. The map is copied rather than handed out, because the
 * timers are the plugin's grant ledger and a caller must not be able to rewrite it.
 */
public class DCEDCAPIImpl extends DCEDCAPI {
    private final DailyCaseService service;

    public DCEDCAPIImpl(DailyCaseService service) {
        this.service = service;
    }

    @Override
    public long getNextClaimTime(String playerName) {
        return service.getNextClaimTimes().getOrDefault(playerName, 0L);
    }

    @Override
    public long getClaimCooldown() {
        return service.getClaimCooldown();
    }

    @Override
    public String getCaseName() {
        return service.getCaseName();
    }

    @Override
    public int getKeysAmount() {
        return service.getKeysAmount();
    }

    @Override
    public boolean isPending(String playerName) {
        return service.pendingKeys.contains(playerName);
    }

    @Override
    public void resetTimer(String playerName) {
        service.resetTimer(playerName);
    }

    @Override
    public Map<String, Long> getAllNextClaimTimes() {
        return new HashMap<>(service.getNextClaimTimes());
    }
}
