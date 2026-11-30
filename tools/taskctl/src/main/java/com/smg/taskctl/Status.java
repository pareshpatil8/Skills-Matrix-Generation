package com.smg.taskctl;

public enum Status {
    BLOCKED, READY, RUNNING, TESTING, REVIEW, FIXING, DONE, RECOVERING, FAILED,
    DEFERRED_WITH_REASON, CANCELLED, EXTERNAL_WAIT;

    /** Statuses that no longer count toward remaining effort. */
    boolean finished() {
        return this == DONE || this == CANCELLED || this == DEFERRED_WITH_REASON;
    }

    /** Statuses that hold a lease. */
    boolean leased() {
        return this == RUNNING || this == TESTING || this == FIXING;
    }
}
