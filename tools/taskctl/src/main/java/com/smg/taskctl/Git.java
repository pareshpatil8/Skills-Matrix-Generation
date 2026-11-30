package com.smg.taskctl;

public interface Git {
    boolean commitExists(String sha) throws Exception;
}
