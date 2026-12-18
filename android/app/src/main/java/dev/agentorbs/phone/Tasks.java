package dev.agentorbs.phone;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/** Work for a screen's worker, which stops when the screen closes: a job asked after that is dropped, not a crash. */
final class Tasks {
    private Tasks() {
    }

    static void run(ExecutorService pool, Runnable job) {
        try {
            pool.execute(job);
        } catch (RejectedExecutionException closed) {
            // its screen closed meanwhile
        }
    }
}
