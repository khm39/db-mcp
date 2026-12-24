package com.kuraft.dbmcp.cli;

import java.time.Duration;
import java.util.concurrent.Callable;

/** Waits until a condition holds, instead of sleeping for a fixed time. */
final class Await {
    private Await() {}

    static void until(String what, Callable<Boolean> condition) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.call()) {
            if (System.nanoTime() > end) throw new AssertionError("Still not true after waiting: " + what);
            Thread.sleep(50);
        }
    }
}
