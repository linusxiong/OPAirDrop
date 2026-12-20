package com.oshare.airdrop.net;

/**
 * One run of failed AWDL wakes, as {@link AwdlPower} counts it: how many, the last one's
 * signature, whether this run's one stack restart was made and what it answered.
 *
 * <p>Pure and not thread-safe: {@link AwdlPower} calls it under its {@code STATE_LOCK}, and JVM
 * tests drive it across a restart. The rules:
 * <ul>
 *   <li>a wake refused for the stack lock (rc 23) is not the link's failure: not counted;</li>
 *   <li>a wake, or the restart, that met a driver that could not stop its link (rc 26) is no wake
 *       failure either: nothing is counted and no automatic wake is tried until a person clears
 *       the run -- the script has marked the boot and written the receipt that says the phone
 *       needs a restart, and it refuses every wake until then;</li>
 *   <li>two counted failures in a row that look the same (and nothing that forbids it) ask for
 *       the one restart of the run; it is counted when it answers, not before;</li>
 *   <li>a restart refused for the stack lock, or postponed because its stop found frames still
 *       out (rc 27: the stack is left asleep, nothing unloaded), does not use up the run's one
 *       restart;</li>
 *   <li>the run ends -- and a restart in flight can no longer change it -- whenever the link is
 *       known up by any route, or a person clears it ({@link #clear}): {@link #generation} moves,
 *       so a restart that answers afterwards finds the run it belonged to gone.</li>
 * </ul>
 */
final class WakeRun {

    enum Verdict {
        /** Not the link's failure (the stack lock was busy): try again soon, count nothing. */
        IGNORE,
        /** Make the run's one restart now; its answer goes to {@link #onRestartDone}. */
        RESTART,
        /** Counted: back off, or pause when there have been enough. */
        COUNTED,
        /** The driver could not stop (rc 26): count nothing, try nothing; the phone needs a restart. */
        STOP_FAILED
    }

    /** What follows a failed wake, or its restart, once the run has taken its answer ({@link #next}). */
    enum Next {
        /**
         * The run ended while that wake was out -- a person switched receive on or opened the send
         * page, or the link came up another way. Whatever ended it asked for AirDrop while the wake
         * held WAKING and could start nothing itself: evaluate now.
         */
        EVALUATE,
        /** Wait the backoff ({@link #backoffMs}), then evaluate. */
        RETRY,
        /** Enough in a row: automatic wakes pause until a person asks; report it. */
        PAUSE,
        /** A driver that could not stop: nothing until a person asks (and the script lets them). */
        HOLD
    }

    int failures;
    long retryAt;
    String lastFailure;
    boolean restartTried;
    String restartOutcome;
    /** The script's first-failure slip as it was before the restart (the restart may clear it). */
    String firstBeforeRestart;
    /** Moves whenever the run ends; a restart remembers the one it began in. */
    long generation;
    /** A wake or the restart met a driver that could not stop: no automatic wake until {@link #clear}. */
    boolean stopFailed;

    Verdict onFailure(String failure, int code, long now,
                      boolean transferBusy, boolean stopFailed, boolean crashGuard) {
        if (code == DriverSetup.STACK_BUSY_RC) {
            return Verdict.IGNORE;
        }
        if (code == DriverSetup.DRIVER_STOP_RC) {
            this.stopFailed = true;
            return Verdict.STOP_FAILED;
        }
        if (AwdlPower.Policy.shouldRestart(failure, lastFailure, restartTried, code,
                transferBusy, stopFailed, crashGuard)) {
            restartTried = true;
            return Verdict.RESTART;
        }
        count(failure, now);
        return Verdict.COUNTED;
    }

    /**
     * The restart begun in generation {@code gen} answered {@code code} ({@code up}: the link is
     * up). When the run has moved on meanwhile nothing changes here. Otherwise a link that is up
     * ends the run; one that is not counts this failure, keeps the outcome and the slip, and gives
     * the one restart back if all it met was the stack lock. True when the run is over.
     */
    boolean onRestartDone(long gen, String failure, int code, boolean up, String outcome,
                          String firstBefore, long now) {
        if (gen != generation) {
            return false;
        }
        if (up) {
            clear();
            return true;
        }
        restartOutcome = outcome;
        if (code == DriverSetup.DRIVER_STOP_RC) {
            // The restart's stop could not be made: the boot is marked, every wake is refused
            // until the phone restarts. Not one more wake failure to count towards a pause.
            stopFailed = true;
            return false;
        }
        if (code == DriverSetup.STACK_BUSY_RC || code == DriverSetup.DRIVER_BUSY_RC) {
            // Not made: the lock was held, or the stop found frames still out and was not tried
            // (the stack sleeps, nothing unloaded, the boot's one restart not used). A later
            // failure the same way may ask again.
            restartTried = false;
        }
        if (firstBeforeRestart == null && firstBefore != null && !firstBefore.isEmpty()) {
            firstBeforeRestart = firstBefore;
        }
        count(failure, now);
        return false;
    }

    /** The run is over: the link is up again by some route, or a person asked. True when there was one. */
    boolean clear() {
        boolean had = failures != 0 || restartTried || lastFailure != null || restartOutcome != null
                || stopFailed;
        failures = 0;
        retryAt = 0L;
        lastFailure = null;
        restartTried = false;
        restartOutcome = null;
        firstBeforeRestart = null;
        stopFailed = false;
        generation++;
        return had;
    }

    /**
     * The receipt as it reads now. A failed stop that the script has since found finished by the
     * driver (it lifts its mark and writes a receipt that no longer says driver-stop) holds off no
     * more wakes; the rest of the run is untouched.
     */
    void followReceipt(boolean receiptSaysStopFailed) {
        if (stopFailed && !receiptSaysStopFailed) {
            stopFailed = false;
        }
    }

    boolean wakeAllowed(long now) {
        return !stopFailed && AwdlPower.Policy.wakeAllowed(failures, now, retryAt);
    }

    long backoffMs() {
        return AwdlPower.Policy.wakeBackoffMs(failures);
    }

    /** After a failure was taken ({@link #onFailure} COUNTED, or a restart's {@link #onRestartDone}). */
    Next next() {
        if (stopFailed) {
            return Next.HOLD;
        }
        if (failures == 0) {
            return Next.EVALUATE;
        }
        return backoffMs() < 0L ? Next.PAUSE : Next.RETRY;
    }

    private void count(String failure, long now) {
        failures++;
        lastFailure = failure;
        long backoff = AwdlPower.Policy.wakeBackoffMs(failures);
        retryAt = backoff < 0L ? Long.MAX_VALUE : now + backoff;
    }
}
