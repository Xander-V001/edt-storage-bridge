package org.xander.edt.storagebridge.core;

/** A newer known repository revision can replace a staged receive before any merge. */
public final class ReceiveRetryPolicy {
    private ReceiveRetryPolicy() {}

    public static boolean canRefresh(long stagedRevision, long liveRevision,
            boolean journalComplete, boolean canceled) {
        return !canceled && journalComplete && stagedRevision > 0
            && liveRevision > stagedRevision;
    }
}
