package com.kuraft.dbmcp.cli;

import java.time.Duration;
import java.util.concurrent.Callable;

/** 決まった時間を眠る代わりに、条件が成り立つまで待つ。 */
final class Await {
    private Await() {}

    static void until(String what, Callable<Boolean> condition) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.call()) {
            if (System.nanoTime() > end) throw new AssertionError("待っても成り立たない: " + what);
            Thread.sleep(50);
        }
    }
}
