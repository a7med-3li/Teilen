package com.backend.item.dto;

import com.backend.item.entity.ShareItem;

/**
 * Frames pushed over {@code /ws}, one account's feed at a time.
 *
 * <pre>
 * {"event":"created","item":{...}}
 * {"event":"deleted","id":"..."}
 * </pre>
 */
public record ShareItemEvent(String event, ShareItemResponse item, String id) {

    public static ShareItemEvent created(ShareItem item, String blobUrl) {
        return new ShareItemEvent("created", ShareItemResponse.from(item, blobUrl), null);
    }

    public static ShareItemEvent extended(ShareItem item, String blobUrl) {
        return new ShareItemEvent("extended", ShareItemResponse.from(item, blobUrl), null);
    }

    public static ShareItemEvent deleted(java.util.UUID id) {
        return new ShareItemEvent("deleted", null, id.toString());
    }

    public static ShareItemEvent vaultMerged() {
        return new ShareItemEvent("vault_merged", null, null);
    }

    public static ShareItemEvent syncAll() {
        return new ShareItemEvent("sync_all", null, null);
    }

    public static ShareItemEvent kicked() {
        return new ShareItemEvent("kicked", null, null);
    }
}
