package dev.agentorbs.phone;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/** Work for a screen's worker, which stops when the screen closes: a job asked after that is dropped, not a crash. */
final class Tasks {
    private Tasks() {
    }

    /**
     * Everything sent to the laptop (voice, text, files), one after the other in the order it was
     * sent, and on after the screen that sent it closes.
     */
    static final ExecutorService SENDS = java.util.concurrent.Executors.newSingleThreadExecutor();

    static void run(ExecutorService pool, Runnable job) {
        try {
            pool.execute(job);
        } catch (RejectedExecutionException closed) {
            // its screen closed meanwhile
        }
    }
}
