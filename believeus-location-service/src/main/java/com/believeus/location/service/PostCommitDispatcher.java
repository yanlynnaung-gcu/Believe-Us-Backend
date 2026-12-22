package com.believeus.location.service;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Helper to defer external network calls until after the active DB transaction commits,
 * ensuring HikariCP connections are released before slow HTTP/SMTP/FCM I/O executes.
 */
public final class PostCommitDispatcher {

    private PostCommitDispatcher() {}

    public static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
