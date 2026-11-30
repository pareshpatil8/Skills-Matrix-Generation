package com.smg.taskctl;

public interface Git {
    boolean commitExists(String sha) throws Exception;

    /** True when a is an ancestor of b, or equal to it. */
    boolean isAncestor(String a, String b) throws Exception;
}
