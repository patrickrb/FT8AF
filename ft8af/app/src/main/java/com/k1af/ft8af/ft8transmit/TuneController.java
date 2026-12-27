package com.k1af.ft8af.ft8transmit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/**
 * Lifecycle + safety state machine for the Tune function (issue #408).
 *
 * <p>A continuous carrier is the most dangerous thing a station-control app
 * can emit (100% duty cycle, open-ended), so the invariants live here, in a
 * plain class with an injected clock:
 * <ul>
 *   <li><b>Hard max-on timeout</b>: {@link #shouldContinue()} goes false once
 *       the deadline passes even if the operator does nothing. The carrier gets
 *       exactly max-on, counted from {@link #markCarrierOn()}, however long
 *       keying and audio setup took.</li>
 *   <li><b>Bounded setup</b>: key-down gets {@link #KEY_DOWN_TIMEOUT_MS}, and
 *       the carrier must then be up within {@link #SETUP_TIMEOUT_MS} of key-down
 *       returning or the session ends as {@link #STOP_NO_CARRIER}. PTT is never
 *       keyed for more than those two plus max-on.</li>
 *   <li><b>Single flight</b>: {@link #tryStart} is an atomic check-and-claim;
 *       a double start is refused.</li>
 *   <li><b>Deterministic stop reason</b>: the first stop cause wins and is
 *       reported for logging/toasts.</li>
 *   <li><b>Session scoping</b>: each {@link #tryStartSession} returns a new id.
 *       A worker passes its id to the scoped calls, so a stopped worker still
 *       tearing down can't stop, time out, or re-arm the session that replaced
 *       it (issue #982: stop, then a quick re-tap, killed the new tune).</li>
 * </ul>
 *
 * The audio worker owns the actual teardown (PTT off, track release) in a
 * {@code finally}; this class only decides <i>whether</i> the tone keeps
 * going. Thread-safe: the UI thread starts/stops while the audio worker polls.
 */
public final class TuneController {

    /** Default hard cap on a single tune carrier. */
    public static final int DEFAULT_MAX_ON_SECONDS = 10;
    /** Bounds for the configurable max-on time. */
    public static final int MIN_MAX_ON_SECONDS = 2;
    public static final int MAX_MAX_ON_SECONDS = 60;

    /** Stop reasons, used for logging and operator feedback. */
    public static final String STOP_USER = "user";
    public static final String STOP_TIMEOUT = "timeout";
    /** Keyed, but the carrier never came up within {@link #SETUP_TIMEOUT_MS}. */
    public static final String STOP_NO_CARRIER = "no-carrier";
    public static final String STOP_TX = "tx-start";
    public static final String STOP_ERROR = "error";

    /** Returned by {@link #tryStartSession} when a session is already active. */
    public static final long NO_SESSION = 0;

    /**
     * How long key-down may take: the CAT/RTS/DTR PTT write, the Bluetooth SCO
     * teardown, pausing RX capture. Counted from {@link #markKeyed(long)} to
     * {@link #markKeyDownDone(long)}. It normally takes well under a second; a
     * key-down that outruns this (a write blocked on a dropped link) ends the
     * session as {@link #STOP_ERROR} when it returns, instead of starting a
     * carrier long after the operator's tap.
     */
    public static final long KEY_DOWN_TIMEOUT_MS = 5000;

    /**
     * How long a keyed session may go without a carrier: audio focus, the
     * AudioTrack build, the output leaving standby. Counted from
     * {@link #markKeyDownDone(long)}, so a slow key-down doesn't use it up. The
     * max-on clock only starts at {@link #markCarrierOn()}, and the carrier
     * then gets its full max-on however long this took (issue #982: the carrier
     * used to lose whatever setup took beyond 2 s, so a phone that is slow to
     * bring the tone up got a tune of unpredictable length). A setup slower
     * than this ends the session as {@link #STOP_NO_CARRIER}: the rig is keyed
     * with nothing to transmit.
     */
    public static final long SETUP_TIMEOUT_MS = 5000;

    /** Millisecond clock; injected so tests drive time explicitly. */
    public interface Clock {
        long nowMs();
    }

    private final Clock clock;

    private boolean active = false;
    private long sessionStartMs;
    private long startedAtMs;
    private long deadlineMs;
    private long maxOnMs;
    private boolean carrierOn = false;
    // Key-down has returned for this session: deadlineMs is now the setup bound.
    private boolean keyDownDone = false;
    private String stopReason = null;
    // Current session id; bumped by every successful start.
    private long session = NO_SESSION;
    // The session before the current one, and how it ended. A stopped worker
    // reads its reason after the operator may already have started a new one.
    private long previousSession = NO_SESSION;
    private String previousStopReason = null;

    /**
     * How long after PTT drops a tune still exempts SWR readings from the halt.
     * CAT meter replies lag the carrier, so a high reading taken at the end of
     * the tune can land after key-up (issue #943). Safe to be generous: an FT8
     * over revokes the exemption the moment it keys (see
     * {@link #revokeSwrExemption()} and {@link #suppressesSwrHalt(boolean)}).
     */
    public static final long SWR_SETTLE_MS = 3000;

    /**
     * Upper bound on how long a stopped tune may stay "keyed" for SWR purposes.
     * The real ramp-out and key-up take well under a second; if teardown hangs
     * (a CAT write blocked on a dropped link), the exemption lapses here rather
     * than leaving SWR protection off for as long as the worker is stuck.
     */
    public static final long KEYUP_TAIL_MAX_MS = 5000;

    // PTT state, tracked apart from {@link #active}: active drops the instant
    // the operator taps stop (or the timeout fires), but the carrier keeps
    // going while the tone ramps out, the track stops, and PTT is released.
    // A count, not a flag: a quick stop-then-tune can start a new worker while
    // the previous one is still in its teardown, and the old worker's key-up
    // must not end the new one's exemption.
    private int keyedWorkers = 0;
    private long stoppedAtMs = Long.MIN_VALUE;
    private long unkeyedAtMs = Long.MIN_VALUE;
    // Set when an FT8 over keys; cleared by the next tryStart.
    private boolean swrExemptionRevoked = false;
    // Tune worker threads, oldest first, until seen terminated; see registerWorker.
    private final List<Thread> workers = new ArrayList<>();

    /**
     * Wait up to {@code timeoutMs} for the previous tune worker to finish its
     * teardown (ramp-out, track release, PTT key-up), so a re-tap keys only
     * after the old carrier is off: keyUp(old) always precedes keyDown(new).
     * Returns true when it finished (or there was none); false on timeout or
     * interrupt, in which case the caller must not key.
     */
    public static boolean awaitPreviousWorker(Thread previous, long timeoutMs) {
        return awaitPreviousWorkers(
                previous == null ? Collections.emptyList() : Collections.singletonList(previous),
                timeoutMs);
    }

    /**
     * {@link #awaitPreviousWorker} for every worker {@link #registerWorker}
     * returned, within one shared {@code timeoutMs} bound.
     */
    public static boolean awaitPreviousWorkers(List<Thread> previous, long timeoutMs) {
        long deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L;
        for (Thread t : previous) {
            if (t == Thread.currentThread()) {
                continue;
            }
            long leftMs = (deadlineNs - System.nanoTime()) / 1_000_000L;
            try {
                if (leftMs > 0) {
                    t.join(leftMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (t.isAlive()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Record {@code worker} as the newest tune worker and return the earlier
     * ones that haven't finished, for it to wait on before keying. All of them,
     * not just the last: a re-tap refused because worker A hung leaves A alive,
     * and the next re-tap must still wait for A, not just for the refused one.
     */
    public synchronized List<Thread> registerWorker(Thread worker) {
        for (Iterator<Thread> it = workers.iterator(); it.hasNext(); ) {
            if (it.next().getState() == Thread.State.TERMINATED) {
                it.remove();
            }
        }
        List<Thread> previous = new ArrayList<>(workers);
        workers.add(worker);
        return previous;
    }

    public TuneController(Clock clock) {
        this.clock = clock;
    }

    /** Clamp a configured max-on time (e.g. a persisted setting) to the legal range. */
    public static int clampMaxOnSeconds(int seconds) {
        if (seconds < MIN_MAX_ON_SECONDS) {
            return seconds <= 0 ? DEFAULT_MAX_ON_SECONDS : MIN_MAX_ON_SECONDS;
        }
        return Math.min(seconds, MAX_MAX_ON_SECONDS);
    }

    /** {@link #tryStartSession} for callers that don't need the session id. */
    public synchronized boolean tryStart(int maxOnSeconds) {
        return tryStartSession(maxOnSeconds) != NO_SESSION;
    }

    /**
     * Atomically claim a new tune session and return its id, or
     * {@link #NO_SESSION} when one is already active (double start is a no-op
     * for the caller). Arms only a backstop for a worker that never finishes
     * keying: it may first wait {@link #KEYUP_TAIL_MAX_MS} for the previous
     * worker to unkey, then has {@link #KEY_DOWN_TIMEOUT_MS} to key down. The
     * key-down clock proper starts at {@link #markKeyed(long)}, the setup clock
     * at {@link #markKeyDownDone(long)} and the max-on clock at
     * {@link #markCarrierOn()}.
     */
    public synchronized long tryStartSession(int maxOnSeconds) {
        if (active) {
            return NO_SESSION;
        }
        previousSession = session;
        previousStopReason = stopReason;
        session++;
        sessionStartMs = clock.nowMs();
        startedAtMs = sessionStartMs;
        maxOnMs = clampMaxOnSeconds(maxOnSeconds) * 1000L;
        deadlineMs = sessionStartMs + KEYUP_TAIL_MAX_MS + KEY_DOWN_TIMEOUT_MS;
        carrierOn = false;
        keyDownDone = false;
        stopReason = null;
        swrExemptionRevoked = false;
        active = true;
        return session;
    }

    /** Whether {@code id} is the latest session (active or not). */
    public synchronized boolean ownsSession(long id) {
        return id != NO_SESSION && id == session;
    }

    /**
     * Run {@code publish} (posting the Tune button state) only if session
     * {@code id} may still set it: {@code tuning=true} needs the session still
     * running, {@code false} needs it still the latest. Checked under this
     * lock, so a start or stop can't slip in between check and post, and a
     * worker whose key-down returned after it was stopped and replaced can't
     * flip the button back to Stop.
     */
    public synchronized boolean publishTuningState(long id, boolean tuning, Runnable publish) {
        boolean current = tuning ? shouldContinue(id) : ownsSession(id);
        if (current) {
            publish.run();
        }
        return current;
    }

    /**
     * The carrier is on the air: start the max-on clock from now, for the full
     * max-on. Returns the setup latency (ms since {@link #tryStart}) for
     * logging, or -1 when nothing changed: no active session, or the carrier
     * was already marked on (a second call never pushes the deadline out). If
     * setup outran its bound, the session ends here (see
     * {@link #SETUP_TIMEOUT_MS}) instead of getting a max-on on top of it.
     */
    public synchronized long markCarrierOn() {
        return markCarrierOn(session);
    }

    /** {@link #markCarrierOn()} for session {@code id}; -1 if it isn't current. */
    public synchronized long markCarrierOn(long id) {
        if (id != session || !active || carrierOn) {
            return -1;
        }
        long now = clock.nowMs();
        if (now >= deadlineMs) {
            stopInternal(setupStopReason());
            return -1;
        }
        carrierOn = true;
        startedAtMs = now;
        deadlineMs = now + maxOnMs;
        return now - sessionStartMs;
    }

    /**
     * Polled by the audio worker between chunks: true while the tone should
     * keep playing. Enforces the max-on deadline as a side effect — this is
     * the code-level guarantee that a forgotten tune cannot run past the cap.
     */
    public synchronized boolean shouldContinue() {
        return shouldContinue(session);
    }

    /** {@link #shouldContinue()} for session {@code id}; false once it's been replaced. */
    public synchronized boolean shouldContinue(long id) {
        if (id != session || !active) {
            return false;
        }
        if (clock.nowMs() >= deadlineMs) {
            // Before the carrier is up the deadline is a setup bound, and
            // "timeout" would tell the operator the tune ran its full time.
            stopInternal(carrierOn ? STOP_TIMEOUT : setupStopReason());
            return false;
        }
        return true;
    }

    /**
     * Why a session that ran out of time before its carrier came up ended:
     * keyed with no tone is {@link #STOP_NO_CARRIER} (look at the audio
     * output); never finishing key-down is {@link #STOP_ERROR} (look at the
     * rig link).
     */
    private String setupStopReason() {
        return keyDownDone ? STOP_NO_CARRIER : STOP_ERROR;
    }

    /**
     * Request the session end (operator tap, FT8 TX starting, worker error).
     * The first reason wins; later calls are no-ops. Safe when not active.
     */
    public synchronized void requestStop(String reason) {
        requestStop(session, reason);
    }

    /**
     * {@link #requestStop(String)} for session {@code id}. A no-op when a newer
     * session has replaced it: a worker's teardown must never stop its successor.
     */
    public synchronized void requestStop(long id, String reason) {
        if (id == session && active) {
            stopInternal(reason);
        }
    }

    private void stopInternal(String reason) {
        active = false;
        stoppedAtMs = clock.nowMs();
        if (stopReason == null) {
            stopReason = reason;
        }
    }

    public synchronized boolean isActive() {
        return active;
    }

    /**
     * Active and not past the current deadline. {@link #isActive()} only drops
     * when the worker polls {@link #shouldContinue()}, so a worker stuck in a
     * blocking audio write stays active, and keyed, for good. Whatever holds
     * off a PTT safety net for a tune must ask this instead.
     */
    public synchronized boolean isWithinDeadline() {
        return active && clock.nowMs() < deadlineMs;
    }

    /** {@link #markKeyed(long)} for the current session. */
    public synchronized void markKeyed() {
        markKeyed(session);
    }

    /**
     * The audio worker of session {@code id} is about to key PTT for the tune
     * carrier. Starts that session's key-down clock: key-down must return
     * within {@link #KEY_DOWN_TIMEOUT_MS} of this. Only ever tightens the
     * deadline, and only for the current session; the key is counted for the
     * SWR exemption either way (see {@link #markUnkeyed()}).
     */
    public synchronized void markKeyed(long id) {
        keyedWorkers++;
        if (id == session && active && !carrierOn && !keyDownDone) {
            deadlineMs = Math.min(deadlineMs, clock.nowMs() + KEY_DOWN_TIMEOUT_MS);
        }
    }

    /**
     * Key-down has returned for session {@code id}: PTT is asserted. Starts the
     * setup clock, so the carrier has {@link #SETUP_TIMEOUT_MS} from now however
     * long key-down blocked (a slow CAT link or SCO teardown must not eat the
     * audio path's time). Returns true when that clock started. False, with the
     * session ended as {@link #STOP_ERROR}, when key-down outran its own bound:
     * the worker can't be interrupted while key-down blocks, so this is where
     * an overrun is caught. Also false, changing nothing, for a session that
     * isn't current or running, or on a second call (which must not push the
     * deadline out).
     */
    public synchronized boolean markKeyDownDone(long id) {
        if (id != session || !active || carrierOn || keyDownDone) {
            return false;
        }
        long now = clock.nowMs();
        if (now >= deadlineMs) {
            stopInternal(STOP_ERROR);
            return false;
        }
        keyDownDone = true;
        deadlineMs = now + SETUP_TIMEOUT_MS;
        return true;
    }

    /** The audio worker has released PTT for the tune carrier. */
    public synchronized void markUnkeyed() {
        if (keyedWorkers > 0) {
            keyedWorkers--;
            if (keyedWorkers == 0) {
                unkeyedAtMs = clock.nowMs();
            }
        }
    }

    /**
     * An FT8 over is keying: from here on every SWR reading belongs to it, so
     * the tune's tail and settle window no longer exempt anything. Lasts until
     * the next {@link #tryStart}.
     */
    public synchronized void revokeSwrExemption() {
        swrExemptionRevoked = true;
    }

    /**
     * True while an SWR reading should be treated as coming from the tune carrier,
     * not a fault: the session is active, PTT is still keyed for the tune (at most
     * {@link #KEYUP_TAIL_MAX_MS} after the stop), or PTT dropped less than
     * {@link #SWR_SETTLE_MS} ago. High SWR is expected while tuning, and halting
     * would set the lockout and block the next tune.
     *
     * <p>Never true while an FT8 over is in progress ({@code ft8TxInProgress}) or
     * after one keyed ({@link #revokeSwrExemption()}): a real over's high SWR must
     * always halt, even if it follows a tune within the windows above.
     */
    public synchronized boolean suppressesSwrHalt(boolean ft8TxInProgress) {
        if (ft8TxInProgress || swrExemptionRevoked) {
            return false;
        }
        if (active) {
            return true;
        }
        long now = clock.nowMs();
        if (keyedWorkers > 0) {
            return stoppedAtMs != Long.MIN_VALUE && now - stoppedAtMs < KEYUP_TAIL_MAX_MS;
        }
        return unkeyedAtMs != Long.MIN_VALUE && now - unkeyedAtMs < SWR_SETTLE_MS;
    }

    /** Why the last session ended, or null if none ended yet. */
    public synchronized String lastStopReason() {
        return stopReason;
    }

    /**
     * Why session {@code id} ended: null while it's still running, or when it's
     * older than the previous session (a worker that never keyed).
     */
    public synchronized String stopReason(long id) {
        if (id == session) {
            return stopReason;
        }
        return id == previousSession ? previousStopReason : null;
    }

    /**
     * Milliseconds of carrier left; 0 when inactive or already past the
     * deadline. Before the carrier is on this is the full max-on: setup is not
     * tune time, and its bound is not something to count down for the operator.
     */
    public synchronized long remainingMs() {
        if (!active) {
            return 0;
        }
        if (!carrierOn) {
            return maxOnMs;
        }
        return Math.max(0, deadlineMs - clock.nowMs());
    }

    /** Milliseconds since the carrier came on (or the session started); 0 when inactive. */
    public synchronized long elapsedMs() {
        if (!active) {
            return 0;
        }
        return Math.max(0, clock.nowMs() - startedAtMs);
    }
}
