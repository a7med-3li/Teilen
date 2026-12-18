package com.backend.item.service;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Ephemeral Reaper for automatic TTL expiration and file deletion.
 * Runs on startup (@PostConstruct) and periodically (@Scheduled).
 */
@Service
public class ExpirationReaper {
    private static final Logger log = LoggerFactory.getLogger(ExpirationReaper.class);

    private final ShareItemService shareItemService;

    public ExpirationReaper(ShareItemService shareItemService) {
        this.shareItemService = shareItemService;
    }

    @PostConstruct
    public void startupSweep() {
        log.info("Running initial startup expiration sweep...");
        try {
            shareItemService.reapExpired();
        } catch (Exception e) {
            log.error("Startup expiration sweep failed: {}", e.getMessage(), e);
        }
    }

    @Scheduled(fixedDelayString = "${teilen.reap-interval-ms:5000}")
    public void scheduledSweep() {
        try {
            shareItemService.reapExpired();
        } catch (Exception e) {
            log.error("Scheduled expiration sweep error: {}", e.getMessage(), e);
        }
    }
}
