package com.k1af.ft8af.ft8transmit;
/**
 * Class related to transmit signals. Includes the automated QSO process analysis.
 *
 * @author BGY70Z
 * @date 2023-03-20
 */

import android.annotation.SuppressLint;
import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.os.Build;
import android.os.SystemClock;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Log;

import com.k1af.ft8af.wave.AudioChannelCapability;
import com.k1af.ft8af.wave.UsbAudioDevice;
import com.k1af.ft8af.wave.UsbAudioNative;

import androidx.lifecycle.MutableLiveData;

import com.k1af.ft8af.FT8Common;
import com.k1af.ft8af.MainViewModel;
import com.k1af.ft8af.ModeProfile;
import com.k1af.ft8af.bluetooth.AudioOutputRoutingPolicy;
import com.k1af.ft8af.bluetooth.DefaultOutputRouting;
import com.k1af.ft8af.ft8listener.FastDecodeGate;
import com.k1af.ft8af.Ft8Message;
import com.k1af.ft8af.ft8signal.FT8Package;
import com.k1af.ft8af.GeneralVariables;
import com.k1af.ft8af.R;
import com.k1af.ft8af.connector.ConnectMode;
import com.k1af.ft8af.database.ControlMode;
import com.k1af.ft8af.database.DatabaseOpr;
import com.k1af.ft8af.log.QSLRecord;
import com.k1af.ft8af.rigs.BaseRigOperation;
import com.k1af.ft8af.timer.OnUtcTimer;
import com.k1af.ft8af.timer.UtcTimer;
import com.k1af.ft8af.ui.ToastMessage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class FT8TransmitSignal {
    private static final String TAG = "FT8TransmitSignal";

    private boolean transmitFreeText = false;
    private String freeText = "FREE TEXT";
    // When true, the queued free-text message is a one-shot (WSJT-X Tx5 style): it
    // transmits once and then the sequencer auto-stops, rather than repeating every
    // cycle like a CQ. Cleared after the single send completes (see afterPlayAudio).
    private boolean freeTextOneShot = false;

    private final DatabaseOpr databaseOpr;// configuration info and related data database
    private TransmitCallsign toCallsign;// target callsign
    public MutableLiveData<TransmitCallsign> mutableToCallsign = new MutableLiveData<>();

    private int functionOrder = 6;
    public MutableLiveData<Integer> mutableFunctionOrder = new MutableLiveData<>();// command order change
    private volatile boolean activated = false;// whether in transmit-ready mode
    public MutableLiveData<Boolean> mutableIsActivated = new MutableLiveData<>();
    public volatile int sequential;// transmit sequence
    public MutableLiveData<Integer> mutableSequential = new MutableLiveData<>();
    private volatile boolean pendingUserCQ = false;
    // True when the active run was started by tapping a single decode (the
    // decode-list row tap / QsoSheet "Call" button) to work one specific
    // station. On QSO completion we stop rather than idling on CQ — unless the
    // operator has Hunt or Auto-CQ-after-QSO enabled. Cleared when a CQ run
    // starts (userResetToCQ) or TX is deactivated.
    private volatile boolean singleQsoMode = false;
    // Tracks the callsign for which noReplyCount is accumulating. When
    // generateFun() is called for the same target (e.g. Hunt re-targets the
    // same CQ station), the counter is preserved instead of being reset to 0.
    private String lastNoReplyTarget = "";
    private volatile boolean isTransmitting = false;
    public MutableLiveData<Boolean> mutableIsTransmitting = new MutableLiveData<>();// whether currently transmitting
    public MutableLiveData<String> mutableTransmittingMessage = new MutableLiveData<>();// current message content
    // Posts a tick (the QSO end timestamp) every time a QSO completes successfully — used to drive
    // UI celebrations. Observers should treat the value as a one-shot signal (consume + ignore prior).
    public MutableLiveData<Long> mutableQsoCompletedAt = new MutableLiveData<>();

    //public MutableLiveData<Integer> currentOrder = new MutableLiveData<>();// current command to transmit

    //********************************************
    // Information below is used for saving QSL data
    private long messageStartTime = 0;// message start time
    private long messageEndTime = 0;// message end time
    private String toMaidenheadGrid = "";// target grid info
    private int sendReport = 0;// report I sent to the other party
    private int sentTargetReport = -100;//


    private int receivedReport = 0;// report I received
    private int receiveTargetReport = -100;// signal report sent to the other party
    //********************************************
    private final OnTransmitSuccess onTransmitSuccess;// typically used for saving QSL data


    // to prevent playback interruption, variables must not be local to methods
    private AudioAttributes attributes = null;
    private AudioFormat myFormat = null;
    private AudioTrack audioTrack = null;

    // Held for the duration of each AudioTrack TX so other apps' sounds
    // (touch clicks, notifications) aren't mixed into the audio feeding the
    // rig. Acquired in playFT8Signal's sound-card branch, released in
    // afterPlayAudio (a no-op for the CAT/USB-direct paths, which never
    // acquire it). The tune worker uses its own instance.
    private final TxAudioFocus txAudioFocus = new TxAudioFocus();

    // Milliseconds we are late into the current cycle; leading audio is clipped
    // so the TX still finishes on the cycle boundary. Set just before playback.
    private volatile int lateStartSkipMs = 0;

    // Set by setTransmitting(false)/STOP to abort the chunked MODE_STREAM
    // AudioTrack playback loop mid-buffer. The worker thread owns the track's
    // stop/release (see playFT8Signal); the UI thread only flips this flag and
    // pauses+flushes the track for immediate silence, avoiding a release race
    // against the worker blocked in write(). Reset at the start of each cycle's
    // sound-card playback.
    private volatile boolean txAudioCancelled = false;

    // Mid-cycle message swap (the late-decode TX race). Set by requestTxRestart()
    // when the late full-slot pass advances the QSO after we have already keyed up
    // with the previous over's message. The playback loops break on txAudioCancelled
    // exactly as they do for a STOP, but afterPlayAudio() sees this flag and tears
    // down ONLY the audio — PTT stays keyed — and DoTransmitRunnable then replays
    // the newly chosen message inside the same over. Consumed by consumeTxRestart().
    private volatile boolean txRestartPending = false;

    // functionOrder captured at key-up, so an evidence-only (deep/late) pass can tell
    // whether it actually changed what we should be sending. Read/written from the
    // decode thread and the TX worker.
    private volatile int orderAtKeyUp = -1;

    public UtcTimer utcTimer;


    public ArrayList<FunctionOfTransmit> functionList = new ArrayList<>();
    public MutableLiveData<ArrayList<FunctionOfTransmit>> mutableFunctions = new MutableLiveData<>();

    // Failsafe caps that apply even when noReplyLimit is set to "ignore" (0), so
    // a run never wedges. Calling states (order 1-3): give up on a station that
    // never answers instead of transmitting at it forever. RR73 (order 4): the
    // QSO is already logged, so only repeat RR73 a few times for the partner's
    // benefit, then return to CQ / next caller.
    private static final int RR73_GIVEUP_CYCLES = 3;

    // Actual RR73/73 (order 4/5) transmissions for the current target, counted
    // at doTransmit() time. The no-reply caps above can't bound the loops where
    // the partner keeps transmitting (re-sent R+report at our RR73, repeated
    // RR73 at our 73) because every decode from them resets noReplyCount; when
    // the user sets GeneralVariables.max73Sends (> 0), this counter caps those
    // too. Reset wherever the target changes (generateFun) and on TX stop.
    // Package-visible for testing.
    volatile int finalAckSends = 0;

    // Callsign whose QSO the Max 73 Sends cap just ended. Their leftover (and
    // subsequent) R+report/RR73 continuation messages to me must not re-answer
    // the very loop the cap ended — without this the same-cycle continuation
    // scan (checkCQMeOrFollowCQMessage / enqueueCaller) restarts the QSO
    // immediately, because those messages are addressed to me and are not an
    // exact "73" (checkFun5). A fresh CQ/grid/report from them still gets
    // answered, which also clears the gate (see setTransmit). Cleared on TX
    // stop as well. Package-visible for testing.
    volatile String cappedCallsign = "";

    // Caller queue: stations that called us while we're in an active QSO
    private static final int MAX_QUEUE_SIZE = 10;
    private final ArrayList<QueuedCaller> callerQueue = new ArrayList<>();
    public MutableLiveData<ArrayList<QueuedCaller>> mutableCallerQueue = new MutableLiveData<>();

    private MeterProtectionController meterProtectionController;// ALC auto-volume + SWR halt

    public void setMeterProtectionController(MeterProtectionController controller) {
        this.meterProtectionController = controller;
    }

    // Clear-CQ-slot picker (issue #418): multi-cycle occupancy history + candidate
    // scoring. Fed from afterDecode via recordBandActivity; consulted at CQ start
    // and re-checked (with hold-down) while CQing. See docs/clear-cq-slot-selection.md.
    private final ClearFrequencyFinder clearFrequencyFinder = new ClearFrequencyFinder();

    // Tune carrier (issue #408): lifecycle/safety state machine + UI state.
    // The controller enforces the hard max-on timeout and single-flight; the
    // worker thread owns keying + AudioTrack teardown in a finally.
    // Monotonic: the max-on timeout and the SWR settle window are intervals, and a
    // wall-clock step (NTP, self-sync) must not stretch or shrink them (#943).
    private final TuneController tuneController = new TuneController(SystemClock::elapsedRealtime);
    // Posted only through tuneController.publishTuningState, scoped to the session.
    public final MutableLiveData<Boolean> mutableIsTuning = new MutableLiveData<>();
    public final MutableLiveData<Integer> mutableTuneRemainingSec = new MutableLiveData<>();

    private final OnDoTransmitted onDoTransmitted;// typically used for opening/closing PTT
    private final ExecutorService doTransmitThreadPool = Executors.newCachedThreadPool();
    // Serialises every QSO log-completion. The QSO is now logged from the TX worker
    // (DoTransmitRunnable, when our RR73/73 actually goes out) as well as the decode
    // thread (parseMessageToFunctionInner, when the partner's RR73/73 is parsed) and
    // the force-log UI path, so the lookup-create-complete sequence in
    // updateQSlRecordList must run under one lock or the same partner can be saved
    // to the database twice.
    private final Object qslUpdateLock = new Object();
    private final DoTransmitRunnable doTransmitRunnable = new DoTransmitRunnable(this);

    static {
        try {
            System.loadLibrary("ft8af");
        } catch (UnsatisfiedLinkError e) {
            // Best-effort load: JVM unit tests don't have libft8af.so on
            // java.library.path. The native methods themselves will throw if
            // actually invoked without the library; the pure-Java helpers on
            // this class (applyVolume, float2Short) stay available either way.
            Log.w(TAG, "ft8af native library not loaded: " + e.getMessage());
        }
    }

    /**
     * Constructor for the transmit module. Requires two callbacks: one for transmitting
     * (two actions for opening/closing PTT), and one for success (saving QSL data).
     *
     * @param databaseOpr       database
     * @param doTransmitted     callback for before/after transmit
     * @param onTransmitSuccess callback for successful transmit
     */
    public FT8TransmitSignal(DatabaseOpr databaseOpr
            , OnDoTransmitted doTransmitted, OnTransmitSuccess onTransmitSuccess) {
        this.onDoTransmitted = doTransmitted;// event for opening/closing PTT
        this.onTransmitSuccess = onTransmitSuccess;// event for saving QSL data
        this.databaseOpr = databaseOpr;

        setTransmitting(false);
        setActivated(false);


        // TX volume is applied live, mid-transmission: the chunked MODE_STREAM AudioTrack
        // loop re-reads GeneralVariables.volumePercent for each chunk (see playFT8Signal),
        // and the USB-direct path applies gain live via UsbAudioNative.setTxVolume. A slider
        // change therefore takes effect within the current cycle, so no per-cycle setVolume()
        // observer is needed here.

        // Cycle timer on the current mode's period (FT8 = 15000ms, FT4 = 7500ms, FT2 = 3750ms).
        utcTimer = new UtcTimer(GeneralVariables.currentMode().slotMillis, false, makeTimerCallback());

        utcTimer.start();

    }

    /** Current message order (1-6). Package-visible for tests. */
    int getFunctionOrder() {
        return functionOrder;
    }

    /** The cycle-trigger callback, shared between the constructor and {@link #rebuildTimer}. */
    private OnUtcTimer makeTimerCallback() {
        return new OnUtcTimer() {
            @Override
            public void doHeartBeatTimer(long utc) {

            }

            //@RequiresApi(api = Build.VERSION_CODES.N)
            @Override
            public void doOnSecTimer(long utc) {
                // Hunt (auto-answer) is armed via setActivated(true) so it CAN reply, but it
                // only answers other stations' CQs — it never calls CQ itself. While no
                // caller is locked yet it's just listening, so keep the TX watchdog fresh;
                // otherwise an idle hunt would auto-stop after the timeout even though it's
                // behaving correctly. A stuck *active* QSO still ages the watchdog (this is
                // false once a real target is locked).
                if (isHuntListeningIdle(GeneralVariables.autoFollowCQ, functionOrder, toCallsign)) {
                    GeneralVariables.resetLaunchSupervision();
                }
                // stop if auto-supervision timeout exceeded
                if (GeneralVariables.isLaunchSupervisionTimeout()) {
                    setActivated(false);
                    return;
                }
                if (UtcTimer.getNowSequential() == sequential && activated) {
                    // Idle hunt: stay silent this slot and keep listening rather than keying
                    // up a CQ. Once parseMessageToFunction locks a caller (order advances,
                    // target becomes a real callsign) this is false and the reply transmits.
                    // When huntCallsCQ is true, skip this check — let doTransmit send CQ
                    // while idle, and checkCQMeOrFollowCQMessage will interrupt to answer.
                    if (shouldSuppressIdleHunt(GeneralVariables.huntCallsCQ,
                            GeneralVariables.autoFollowCQ, functionOrder, toCallsign)) {
                        return;
                    }
                    if (GeneralVariables.myCallsign.length() < 3) {
                        // my callsign is invalid, cannot transmit!
                        ToastMessage.show(GeneralVariables.getStringFromResource(R.string.callsign_error));
                        return;
                    }
                    // Wait for this slot's fast decode if it is still running. Costs
                    // nothing when it has already finished (the quiet-band case, which is
                    // most cycles); on a busy band it spends part of the otherwise-idle
                    // audio slack so the sequencer keys up with the reply it is about to
                    // learn about, rather than answering that caller a cycle late. Bounded
                    // so a held start still clips no leading audio. See FastDecodeGate.
                    holdForFastDecode(utc);
                    doTransmit();// transmit action follows precise timing; delay is the audio signal delay
                }
            }
        };
    }

    /**
     * Recreate the cycle timer for a new operating mode. {@link UtcTimer}'s period is fixed
     * at construction, so a mode change (FT8 15s -> FT4 7.5s) requires a fresh timer. The
     * timer is always restarted; callers should ensure we are not mid-transmit first.
     */
    public void rebuildTimer(ModeProfile mode) {
        utcTimer = rebuildTimerPreservingOffset(utcTimer, mode, makeTimerCallback());
        utcTimer.start();
    }

    /** Upper clamp for {@link GeneralVariables#lateStartTolerance} (matches the settings UI range). */
    static final int MAX_LATE_START_TOLERANCE_MS = 4000;

    /**
     * The pure decision for a manual {@link #transmitNow()}: given how far into the
     * current slot the operator tapped, decide whether we still key up <em>this</em>
     * cycle and, if so, how much leading audio must be clipped so the waveform still
     * ends on the slot boundary.
     *
     * <p>Extracted from {@code transmitNow()} so the tolerance-boundary logic is
     * unit-testable without JNI or a running timer.
     */
    static final class ManualTxGate {
        /** Whether to key up this cycle (false == defer to the next matching slot). */
        final boolean transmit;
        /** Leading audio to clip, in ms, so TX still ends on the boundary (0 within slack). */
        final int clipMs;

        ManualTxGate(boolean transmit, int clipMs) {
            this.transmit = transmit;
            this.clipMs = clipMs;
        }
    }

    /**
     * Decide whether a manual TX tapped {@code msInCycle} into the slot goes out now.
     *
     * <p>The waveform occupies {@code slotMillis - audioSlackMillis} of the slot, so any
     * start within the slack ({@code msInCycle <= audioSlackMillis}) fits with zero
     * clipping. Past the slack we clip the excess leading audio — the identical
     * {@code msLate} math the transmit runnable applies before playback. The tolerance
     * bounds how much of that leading audio we are willing to clip: TX goes out iff the
     * clip we would take is within tolerance.
     *
     * <p>This mirrors the clip path exactly, so the gate is never more restrictive than
     * the transmit it guards. The old raw {@code msInCycle < tolerance} check rejected
     * even before the free slack was used up (default tolerance 2000 ms &lt; FT8's 2360 ms
     * slack), which is why the setting appeared to do nothing — see issue #467.
     *
     * @param msInCycle       ms elapsed since the current slot boundary (>= 0)
     * @param audioSlackMillis {@link ModeProfile#audioSlackMillis} — free slack before clipping
     * @param slotMillis       {@link ModeProfile#slotMillis} — cycle length
     * @param lateStartTolerance configured tolerance (clamped to 0..{@link #MAX_LATE_START_TOLERANCE_MS})
     */
    static ManualTxGate decideManualTx(long msInCycle, int audioSlackMillis,
                                       int slotMillis, int lateStartTolerance) {
        int tolerance = lateStartTolerance;
        if (tolerance < 0) tolerance = 0;
        if (tolerance > MAX_LATE_START_TOLERANCE_MS) tolerance = MAX_LATE_START_TOLERANCE_MS;

        // How much leading audio we'd have to clip to still end on the boundary.
        long clip = msInCycle - audioSlackMillis;
        if (clip < 0) clip = 0;

        boolean transmit = clip <= tolerance;
        if (clip > slotMillis - 1) clip = slotMillis - 1;
        return new ManualTxGate(transmit, (int) clip);
    }

    /**
     * Time reserved for the swap itself: regenerating the waveform for the new message
     * and getting the first samples to the sound card. The restart decision is made on
     * the decode thread but playback restarts on the TX worker, so the guard must leave
     * room for that hop — otherwise a swap approved at the very edge of the slack would
     * begin playing past it and clip its own leading Costas array, reintroducing the
     * exact defect this feature exists to avoid.
     */
    static final int RESTART_HEADROOM_MS = 250;

    /**
     * Work that still has to happen after key-up is released and before audio starts:
     * the PTT round trip, waveform generation, and opening the output path. Reserved out
     * of the audio slack so a hold can never eat the margin that keeps the leading Costas
     * sync array intact — the one failure this codebase must never reintroduce.
     *
     * <p>{@code pttDelay} is subtracted separately because it is user-configurable; this
     * covers the rest.
     */
    static final int KEYUP_HOLD_RESERVE_MS = 500;

    /**
     * Latest point in the slot, in ms from the boundary, that key-up may be held to while
     * waiting for the fast decode of the slot that just ended.
     *
     * <p>The waveform occupies {@code slotMillis - audioSlackMillis}, so any start within
     * the slack fits with zero clipping. This spends part of that otherwise-idle headroom —
     * but only the part left after reserving what key-up itself costs, so a held
     * transmission still starts within the slack and clips nothing.
     *
     * <p>Returns 0 (no hold at all) if the reserves already consume the slack, which keeps
     * a mode with little or no slack, or an extreme {@code pttDelay}, strictly at today's
     * behaviour rather than borrowing margin it does not have.
     *
     * @param audioSlackMillis {@link ModeProfile#audioSlackMillis} — free slack before clipping
     * @param pttDelayMs       {@code GeneralVariables.pttDelay}, the configured PTT settle time
     */
    static long keyUpHoldLimitMs(int audioSlackMillis, int pttDelayMs) {
        long limit = (long) audioSlackMillis - Math.max(0, pttDelayMs) - KEYUP_HOLD_RESERVE_MS;
        return Math.max(0, limit);
    }

    /**
     * Absolute instant to stop waiting for the fast decode, or {@code boundaryMs} (i.e. no
     * wait) when there is no headroom to spend.
     *
     * @param boundaryMs       wall-clock instant of the slot boundary this TX belongs to
     * @param audioSlackMillis see {@link #keyUpHoldLimitMs}
     * @param pttDelayMs       see {@link #keyUpHoldLimitMs}
     */
    static long keyUpHoldDeadline(long boundaryMs, int audioSlackMillis, int pttDelayMs) {
        return boundaryMs + keyUpHoldLimitMs(audioSlackMillis, pttDelayMs);
    }

    /** Set by MainViewModel once the listener exists; null until then (and in tests). */
    private volatile FastDecodeGate fastDecodeGate;

    public void setFastDecodeGate(FastDecodeGate gate) {
        this.fastDecodeGate = gate;
    }

    /**
     * Block briefly, if needed, so this transmission carries the result of the fast decode
     * of the slot that just ended. No-op when nothing is decoding.
     *
     * <p>Runs on the cycle-timer's pooled callback thread. Blocking there is safe — the
     * pool creates threads on demand and this timer fires once per slot — and the wait is
     * hard-bounded by {@link #keyUpHoldDeadline}, so a decode that never finishes delays
     * key-up by at most the spare slack rather than stalling the cycle.
     */
    private void holdForFastDecode(long utc) {
        FastDecodeGate gate = fastDecodeGate;
        if (gate == null || !gate.inFlight()) return;
        ModeProfile mode = GeneralVariables.currentMode();
        long nowMs = System.currentTimeMillis();
        // Anchor the deadline to THIS slot's boundary, derived from the same corrected
        // clock the cycle timer fires on, so a clock correction cannot make the hold
        // measure from the wrong place.
        long boundaryMs = nowMs - (UtcTimer.getSystemTime() % mode.slotMillis);
        long deadline = keyUpHoldDeadline(boundaryMs, mode.audioSlackMillis,
                GeneralVariables.pttDelay);
        if (deadline <= nowMs) return;
        boolean landed = gate.awaitIdle(deadline, nowMs);
        long heldMs = System.currentTimeMillis() - nowMs;
        if (heldMs > 0) {
            GeneralVariables.fileLog("QSO: held key-up " + heldMs + "ms for fast decode ("
                    + (landed ? "landed" : "timed out") + ")");
        }
    }

    /**
     * Whether the playback path these modes select can actually be interrupted mid-buffer.
     *
     * <p>Only the sound-card paths can. {@code playViaUsbAudio} and {@code
     * playViaAudioTrack} both poll the cancel flags {@link #requestTxRestart} sets and
     * unwind within a chunk. The other two branches of {@code playFT8Signal} do not:
     *
     * <ul>
     *   <li>NETWORK hands the message to the ICOM network transmit callback and then
     *       spins {@code while (isTransmitting)} for up to 13.1 s;
     *   <li>CAT audio (controlMode CAT on a rig whose connector reports
     *       {@code supportTransmitOverCAT()}) does the same for up to 13.0 s.
     * </ul>
     *
     * <p>Neither observes {@code txAudioCancelled}, and {@link #requestTxRestart}
     * deliberately leaves {@code isTransmitting} set, so a swap requested on those paths
     * would not interrupt anything — it would sit queued until the wait expired and then
     * replay ~13 s into the slot, where the clip math strips almost the whole message.
     * That is worse than not swapping at all, so refuse up front and let the sequencer
     * pick the change up next cycle as it did before.
     *
     * @param connectMode    {@code GeneralVariables.connectMode} (see {@link ConnectMode})
     * @param controlMode    {@code GeneralVariables.controlMode} (see {@link ControlMode})
     * @param catAudioInUse  whether the connector actually transmits audio over CAT
     */
    static boolean playbackSupportsMidCycleRestart(int connectMode, int controlMode,
                                                   boolean catAudioInUse) {
        if (connectMode == ConnectMode.NETWORK) return false;
        return !(controlMode == ControlMode.CAT && catAudioInUse);
    }

    /**
     * Whether an in-flight transmission should be aborted and restarted with a different
     * message (the late-decode TX race).
     *
     * <p>With early decode on, the fast pass delivers ~13.5&nbsp;s into the slot and the
     * auto-sequencer keys up ~0.45&nbsp;s into the next one. The late full-slot pass
     * (issue #363) routinely delivers its recovered decodes 0&ndash;3.5&nbsp;s into that
     * next slot — i.e. AFTER key-up. When one of those recovered decodes is the partner's
     * reply, the sequencer advances the over a few hundred milliseconds too late and we
     * spend the whole cycle re-sending the message we had already sent, instead of the
     * RR73 that would have finished the QSO.
     *
     * <p>The swap is free inside the audio slack. The waveform occupies
     * {@code slotMillis - audioSlackMillis}, so a restart at any {@code msInCycle} within
     * the slack still plays the new message COMPLETE and ends on the boundary — the
     * receiver simply sees it at a slightly larger DT, which every FT8 decoder searches
     * anyway. Past the slack the new message could not fit without clipping its leading
     * sync array, so we let the original over finish rather than put a mutilated signal
     * on the air; the sequencer picks the change up on the next cycle as it does today.
     *
     * <p>PTT is deliberately NOT dropped for the swap — see {@link #requestTxRestart}.
     *
     * @param transmitting      whether an over is currently on the air
     * @param playbackRestartable whether this playback path can be interrupted at all —
     *                          see {@link #playbackSupportsMidCycleRestart}
     * @param transmitFreeText  whether free text is armed — its content does not depend on
     *                          {@code functionOrder}, so a swap would replay the identical
     *                          message and put a discontinuity on the air for nothing
     * @param orderAtKeyUp      {@code functionOrder} captured when we keyed up
     * @param orderNow          {@code functionOrder} after this decode pass
     * @param msInCycle         ms elapsed since the current slot boundary (&gt;= 0)
     * @param audioSlackMillis  {@link ModeProfile#audioSlackMillis} — free slack before clipping
     */
    static boolean shouldRestartForNewOrder(boolean transmitting, boolean playbackRestartable,
                                            boolean transmitFreeText,
                                            int orderAtKeyUp, int orderNow, long msInCycle,
                                            int audioSlackMillis) {
        if (!transmitting) return false;
        if (!playbackRestartable) return false;
        if (transmitFreeText) return false;
        // Nothing new to say: same over we already keyed up with. Also covers the
        // "no reply decoded" case, where the sequencer leaves functionOrder alone.
        if (orderNow == orderAtKeyUp) return false;
        // orderAtKeyUp is only -1 before the first key-up of a run; without a known
        // starting point we cannot tell a real change from initialization.
        if (orderAtKeyUp == -1) return false;
        if (msInCycle < 0) return false;
        return msInCycle + RESTART_HEADROOM_MS <= audioSlackMillis;
    }

    /**
     * Build the replacement cycle timer for a new operating mode, carrying the manual
     * TX-delay offset ({@link UtcTimer#getTime_sec()}) from the outgoing timer onto the
     * fresh one. A new {@link UtcTimer} starts with {@code time_sec = 0}, so without this
     * carry-over the saved TX Delay loaded at startup (or set before a mode switch) is
     * silently discarded — the running signal falls back to a 0 ms offset until the value
     * is edited again. Preserving it here fixes both the startup case and FT8/FT4/FT2
     * runtime mode switches.
     *
     * <p>Package-visible and static so the offset carry-over is unit-testable via
     * {@code getTime_sec()} without constructing a full {@link FT8TransmitSignal}.
     *
     * @param oldTimer the timer being retired (its offset is read, then it is deleted)
     * @param mode     the mode whose {@link ModeProfile#slotMillis} sets the new period
     * @param callback the cycle-trigger callback for the new timer
     * @return the new, not-yet-started timer with the carried-over offset applied
     */
    static UtcTimer rebuildTimerPreservingOffset(UtcTimer oldTimer, ModeProfile mode,
            OnUtcTimer callback) {
        int prevDelay = oldTimer.getTime_sec();
        oldTimer.delete();
        UtcTimer next = new UtcTimer(mode.slotMillis, false, callback);
        next.setTime_sec(prevDelay);
        return next;
    }

    /**
     * Transmit immediately.
     */
    //@RequiresApi(api = Build.VERSION_CODES.N)
    public void transmitNow() {
        if (!isCallsignReadyToTransmit(GeneralVariables.myCallsign)) {
            ToastMessage.show(GeneralVariables.getStringFromResource(R.string.callsign_error));
            return;
        }
        ToastMessage.show(String.format(GeneralVariables.getStringFromResource(R.string.adjust_call_target)
                , toCallsign.callsign));

        // reset signal report related values
        resetTargetReport();

        if (UtcTimer.getNowSequential() == sequential) {
            ModeProfile mode = GeneralVariables.currentMode();
            long msInCycle = UtcTimer.getSystemTime() % mode.slotMillis;
            ManualTxGate gate = decideManualTx(msInCycle, mode.audioSlackMillis,
                    mode.slotMillis, GeneralVariables.lateStartTolerance);
            if (gate.transmit) {
                setTransmitting(false);
                doTransmit();
            } else {
                // Too late for this cycle even with the configured tolerance. Give explicit
                // feedback instead of silently falling through to wait for the next slot.
                ToastMessage.show(String.format(
                        GeneralVariables.getStringFromResource(R.string.late_start_deferred),
                        gate.clipMs));
            }
        }
    }

    // transmit signal
    //@RequiresApi(api = Build.VERSION_CODES.N)
    public void doTransmit() {
        if (!activated) {
            return;
        }
        // check if it is a blacklisted frequency (WSPR-2 frequency); frequency = rig frequency + audio frequency
        if (BaseRigOperation.checkIsWSPR2(
                GeneralVariables.band + Math.round(GeneralVariables.getBaseFrequency()))) {
            ToastMessage.show(String.format(GeneralVariables.getStringFromResource(R.string.use_wspr2_error)
                    , BaseRigOperation.getFrequencyAllInfo(GeneralVariables.band)));
            setActivated(false);
            return;
        }
        Log.d(TAG, "doTransmit: Starting transmit...");
        if (functionOrder == 4 || functionOrder == 5) {
            finalAckSends++;
        }
        // Record exactly what goes on the air this cycle, alongside the existing
        // serial.send TX1/TX0 keying lines, so the QSO trace shows the message text.
        GeneralVariables.fileLog("QSO: TX slot=" + sequential + " order=" + functionOrder
                + " msg=[" + getFunctionCommand(functionOrder).getMessageText() + "]");
        // Baseline for the mid-cycle swap: anything that moves functionOrder off this
        // value while we are on the air is a late decode we keyed up too early for.
        orderAtKeyUp = functionOrder;
        txRestartPending = false;
        doTransmitThreadPool.execute(doTransmitRunnable);

        mutableFunctions.postValue(snapshotForUi(functionList));
    }

    /**
     * Set up the call and generate the transmit message list.
     *
     * @param transmitCallsign target callsign
     * @param functionOrder    command order
     * @param toMaidenheadGrid target grid
     */
    @SuppressLint("DefaultLocale")
    //@RequiresApi(api = Build.VERSION_CODES.N)
    public void setTransmit(TransmitCallsign transmitCallsign
            , int functionOrder, String toMaidenheadGrid) {

        messageStartTime = 0;// reset start time

        Log.d(TAG, "Preparing transmit data...");
        if (GeneralVariables.checkFun1(toMaidenheadGrid)) {
            this.toMaidenheadGrid = toMaidenheadGrid;
        } else {
            this.toMaidenheadGrid = "";
        }
        mutableToCallsign.postValue(transmitCallsign);// set the call target (includes report, sequence, frequency, callsign)
        toCallsign = transmitCallsign;// set the call target
        //mutableToCallsign.postValue(toCallsign);// set the call target

        // Working a station ends the idle CQ run, so the CQ Watchdog count starts
        // over. Every caller pickup lands here and returns before the idle-CQ
        // branch of parseMessageToFunctionInner, which never sees the change.
        GeneralVariables.cqNoReplyCount = 0;

        // Starting a fresh QSO with the station the Max 73 Sends cap gated
        // (their new CQ/grid, or the user tapping their decode) lifts the gate.
        if (!cappedCallsign.isEmpty() && cappedCallsign.equals(transmitCallsign.callsign)) {
            cappedCallsign = "";
        }

        if (functionOrder == -1) {// this is a reply message
            // at this point toMaidenheadGrid is extraInfo
            this.functionOrder = GeneralVariables.checkFunOrderByExtraInfo(toMaidenheadGrid) + 1;
            if (this.functionOrder == 6) {// if already at 73, switch to message 1
                this.functionOrder = 1;
            }
        } else {
            this.functionOrder = functionOrder;// current command sequence number
        }

        if (transmitCallsign.frequency == 0) {
            transmitCallsign.frequency = GeneralVariables.getBaseFrequency();
        }
        // Same-frequency mode moves our TX offset onto the station we answer — unless
        // "Hold TX freq" is on (WSJT-X "Hold Tx Freq"), in which case we keep calling
        // on our own offset. Tester reported the auto-move felt inverted.
        if (shouldFollowTargetFreq(GeneralVariables.synFrequency, GeneralVariables.holdTxFreq)) {
            setBaseFrequency(transmitCallsign.frequency);
        }

        sequential = (toCallsign.sequential + 1) % 2;// transmit sequence
        mutableSequential.postValue(sequential);// notify transmit sequence change
        generateFun();
        mutableFunctionOrder.postValue(functionOrder);

        GeneralVariables.fileLog("QSO: setTransmit to=" + toCallsign.callsign
                + " order=" + this.functionOrder + " slot=" + sequential);
    }

    @SuppressLint("DefaultLocale")
    public void setBaseFrequency(float freq) {
        GeneralVariables.setBaseFrequency(freq);
        // write to database
        databaseOpr.writeConfig("freq", String.format("%.0f", freq), null);
    }

    /**
     * Whether to move our TX offset onto the frequency of the station we're about to
     * answer. True only in TX=RX (synFrequency) mode AND when "Hold TX freq" is off —
     * holding TX freq (WSJT-X "Hold Tx Freq") keeps us calling on our own offset.
     * Pure decision logic so it can be unit-tested without the Android runtime.
     */
    static boolean shouldFollowTargetFreq(boolean synFrequency, boolean holdTxFreq) {
        return synFrequency && !holdTxFreq;
    }

    /**
     * Build an Ft8Message for a Field Day exchange (i3=0, n3=3 or 4).
     *
     * @param toCall  the remote station's callsign
     * @param rFlag   0 for initial exchange, 1 for R+exchange (acknowledging receipt)
     * @return fully populated FD message ready for packing
     */
    static Ft8Message buildFieldDayMessage(String toCall, int rFlag) {
        Ft8Message fdMsg = new Ft8Message(0, rFlag == 0 ? 3 : 4,
                toCall, GeneralVariables.myCallsign, "");
        fdMsg.r_flag = rFlag;
        fdMsg.eu_serial = GeneralVariables.fieldDayNumTx;
        fdMsg.arrl_class = GeneralVariables.fieldDayClass;
        fdMsg.arrl_rac = GeneralVariables.fieldDaySection;
        fdMsg.utcTime = UtcTimer.getSystemTime();
        return fdMsg;
    }

    /**
     * Generate the corresponding message based on the message number.
     *
     * @param order message number
     * @return FT8 message
     */
    public Ft8Message getFunctionCommand(int order) {
        switch (order) {
            // transmit mode 1: BG7YOY BG7YOZ OL50  (or FD exchange)
            case 1:
                resetTargetReport();// reset the signal report record for the other party to -100
                if (GeneralVariables.fieldDayMode) {
                    return buildFieldDayMessage(toCallsign.callsign, 0);
                }
                return new Ft8Message(1, 0, toCallsign.callsign, GeneralVariables.myCallsign
                        , GeneralVariables.getMyMaidenhead4Grid());
            // transmit mode 2: BG7YOY BG7YOZ -10  (or FD exchange)
            case 2:
                if (GeneralVariables.fieldDayMode) {
                    return buildFieldDayMessage(toCallsign.callsign, 0);
                }
                sentTargetReport = toCallsign.snr;

                return new Ft8Message(1, 0, toCallsign.callsign
                        , GeneralVariables.myCallsign, toCallsign.getSnr());
            // transmit mode 3: BG7YOY BG7YOZ R-10  (or FD R+exchange)
            case 3:
                if (GeneralVariables.fieldDayMode) {
                    return buildFieldDayMessage(toCallsign.callsign, 1);
                }
                sentTargetReport = toCallsign.snr;
                return new Ft8Message(1, 0, toCallsign.callsign
                        , GeneralVariables.myCallsign, "R" + toCallsign.getSnr());
            // transmit mode 4: BG7YOY BG7YOZ RRR — unchanged for FD (standard)
            case 4:
                return new Ft8Message(1, 0, toCallsign.callsign
                        , GeneralVariables.myCallsign, "RR73");
            // transmit mode 5: BG7YOY BG7YOZ 73 — unchanged for FD (standard)
            case 5:
                return new Ft8Message(1, 0, toCallsign.callsign
                        , GeneralVariables.myCallsign, "73");
            // transmit mode 6: CQ BG7YOZ OL50  (or CQ FD)
            case 6:
                resetTargetReport();// reset sent and received signal report records to -100
                if (GeneralVariables.fieldDayMode) {
                    Ft8Message fdCq = new Ft8Message(1, 0, "CQ", GeneralVariables.myCallsign
                            , GeneralVariables.getMyMaidenhead4Grid());
                    fdCq.modifier = "FD";
                    return fdCq;
                }
                Ft8Message msg = new Ft8Message(1, 0, "CQ", GeneralVariables.myCallsign
                        , GeneralVariables.getMyMaidenhead4Grid());
                msg.modifier = GeneralVariables.toModifier;
                return msg;
        }

        return new Ft8Message("CQ", GeneralVariables.myCallsign
                , GeneralVariables.getMyMaidenhead4Grid());
    }

    /**
     * Generate the command sequence.
     */
    public void generateFun() {
        // Only reset the no-reply counter when the target callsign actually
        // changes. Previously this was unconditional, so Hunt re-targeting the
        // SAME station (still calling CQ) would reset the counter every cycle,
        // preventing the retry limit from ever triggering.
        String currentTarget = (toCallsign != null && toCallsign.callsign != null) ? toCallsign.callsign : "";
        if (shouldResetNoReplyCount(currentTarget, lastNoReplyTarget)) {
            GeneralVariables.noReplyCount = 0;
            finalAckSends = 0;
            lastNoReplyTarget = currentTarget;
        }
        synchronized (functionList) {
            functionList.clear();
            for (int i = 1; i <= 6; i++) {
                if (functionOrder == 6) {// if current command is 6 (CQ), generate only one message
                    functionList.add(new FunctionOfTransmit(6, getFunctionCommand(6), false));
                    break;
                } else {
                    functionList.add(new FunctionOfTransmit(i, getFunctionCommand(i), false));
                }
            }
        }
        mutableFunctions.postValue(snapshotForUi(functionList));
        setCurrentFunctionOrder(functionOrder);// set current message
    }

    /**
     * Defensive copy of {@link #functionList} for LiveData publication. The live
     * list is rebuilt in place (clear() + add() in {@link #generateFun()}) by the
     * auto-sequencer on background threads, while Compose's TxSelector iterates
     * whatever instance it last observed — publishing the live list is a
     * ConcurrentModificationException during recomposition (seen in the field).
     * Every {@code mutableFunctions.postValue} must go through this, mirroring
     * the caller-queue publications which already post copies.
     *
     * <p>Synchronizes on the list so a snapshot taken while another thread is
     * mid-rebuild doesn't itself throw. Package-visible for testing.
     */
    static ArrayList<FunctionOfTransmit> snapshotForUi(ArrayList<FunctionOfTransmit> live) {
        synchronized (live) {
            return new ArrayList<>(live);
        }
    }

    /**
     * Mark the entry matching {@code order} as current, under the list's own
     * monitor. setCurrentFunctionOrder() is called from the UI (TxSelector tap)
     * while the auto-sequencer may be mid-rebuild in {@link #generateFun()};
     * an unguarded index iteration can read a size from before the rebuild's
     * clear() and then get(i) past the shrunken list — IndexOutOfBoundsException.
     * The LiveData publication stays outside the lock (callers post a
     * {@link #snapshotForUi} copy afterwards). Package-visible for testing.
     */
    static void markCurrentOrder(ArrayList<FunctionOfTransmit> live, int order) {
        synchronized (live) {
            for (int i = 0; i < live.size(); i++) {
                live.get(i).setCurrentOrder(order);
            }
        }
    }

    /**
     * Scale a slice of the generated waveform by the TX volume, returning a new
     * buffer of exactly {@code playLength} samples.
     *
     * <p>This is the single source of truth for TX level. Both output paths use
     * it: the AudioTrack path (because {@code AudioTrack.setVolume()} is a no-op
     * when the track is routed to a USB Audio Class device, so the gain must be
     * baked into the samples) and the USB-direct path. Pure function, no Android
     * or native dependencies — covered by unit tests.
     *
     * @param source     full generated waveform
     * @param skipSamples leading samples to drop (late-start trim); clamped to 0
     * @param playLength number of samples to emit (source.length - skipSamples)
     * @param volume     gain 0.0-1.0; 0 yields digital silence
     * @return new float[playLength] of scaled samples
     */
    /**
     * Highest channel count the chosen output device reports, or
     * {@link AudioChannelCapability#UNKNOWN} when it reports nothing usable (or
     * there is no explicit device).
     */
    static int outputMaxChannels(AudioDeviceInfo device) {
        if (device == null) return AudioChannelCapability.UNKNOWN;
        return AudioChannelCapability.maxChannelCount(device.getChannelCounts());
    }

    /**
     * The channel layout this transmission's {@code AudioTrack} opens with, for
     * the operator's current TX selection and the sink they picked. Shared by
     * the FT8 over and the tune carrier. See {@link TxChannelLayout#resolve} for
     * why the Default sink always gets the mono layout.
     *
     * @param preferredOutputDevice the explicitly chosen sink, or null for
     *                              Android's Default
     */
    static TxChannelLayout resolveTxLayout(AudioDeviceInfo preferredOutputDevice) {
        return TxChannelLayout.resolve(
                GeneralVariables.txAudioChannel,
                GeneralVariables.audioOutputDeviceId > 0,
                outputMaxChannels(preferredOutputDevice));
    }

    static float[] applyVolume(float[] source, int skipSamples, int playLength, float volume) {
        if (skipSamples < 0) skipSamples = 0;
        float[] out = new float[playLength];
        for (int i = 0; i < playLength; i++) {
            out[i] = source[skipSamples + i] * volume;
        }
        return out;
    }

    /**
     * Convert 32-bit float to 16-bit integer for maximum compatibility;
     * some sound cards do not support 32-bit float.
     *
     * @param buffer 32-bit float audio
     * @return 16-bit integer
     */
    static short[] float2Short(float[] buffer) {
        short[] temp = new short[buffer.length + 8];// extra 8 zero-padded samples for QP-7C RP2040 audio detection compatibility
        for (int i = 0; i < buffer.length; i++) {
            float x = buffer[i];
            if (x > 1.0)
                x = 1.0f;
            else if (x < -1.0)
                x = -1.0f;
            temp[i] = (short) (x * 32767.0);
        }
        return temp;
    }

    /**
     * Convert the first {@code length} float samples to 16-bit, with no trailing
     * zero padding. Used by the chunked MODE_STREAM playback loop, which writes
     * many chunks per cycle; the 8-sample QP-7C pad must be appended once at the
     * very end of the message, not after every chunk (see {@link #float2Short}).
     * Pure function — covered by unit tests.
     *
     * @param buffer source samples
     * @param length number of samples to convert (≤ buffer.length)
     * @return new short[length] of clipped, scaled samples
     */
    static short[] floatToInt16NoPad(float[] buffer, int length) {
        short[] out = new short[length];
        for (int i = 0; i < length; i++) {
            float x = buffer[i];
            if (x > 1.0f) x = 1.0f;
            else if (x < -1.0f) x = -1.0f;
            out[i] = (short) (x * 32767.0);
        }
        return out;
    }

    /**
     * Play (or hand off) one over's waveform. Returns {@code true} when the over was
     * actually transmitted (network/CAT/QMX/sound-card paths), {@code false} when it
     * bailed without putting anything on the air — currently the failed-generation
     * ({@code buffer == null}) path. The TX worker uses this to avoid logging a QSO
     * whose RR73/73 was never sent.
     */
    private boolean playFT8Signal(Ft8Message msg) {

        if (GeneralVariables.connectMode == ConnectMode.NETWORK) {// network mode does not play audio locally
            Log.d(TAG, "playFT8Signal: Entering network transmit mode, waiting for audio to send.");


            if (onDoTransmitted != null) {// process audio data for ICOM network mode transmission
                onDoTransmitted.onTransmitByWifi(msg);
            }


            long now = System.currentTimeMillis();
            while (isTransmitting) {// wait for audio packets to finish sending before exiting, to trigger afterTransmitting
                try {
                    Thread.sleep(1);
                    long current = System.currentTimeMillis() - now;
                    if (current > 13100) {// actual transmit duration
                        isTransmitting = false;
                        break;
                    }
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }
            }
            Log.d(TAG, "playFT8Signal: Exiting network audio transmission.");
            afterPlayAudio();
            return true;
        }

        // enter CAT serial port audio transmission mode
        // 2023-08-16 Modification submitted by DS1UFX (based on v0.9), for (tr)uSDX audio over CAT support.
        if (GeneralVariables.controlMode == ControlMode.CAT) {
            Log.d(TAG, "playFT8Signal: try to transmit over CAT");

            if (onDoTransmitted != null) {// process audio data for truSDX CAT mode transmission
                if (onDoTransmitted.supportTransmitOverCAT()) {
                    onDoTransmitted.onTransmitOverCAT(msg);

                    long now = System.currentTimeMillis();
                    while (isTransmitting) {// wait for audio packets to finish before exiting, to trigger afterTransmitting
                        try {
                            Thread.sleep(1);
                            long current = System.currentTimeMillis() - now;
                            if (current > 13000) {// actual transmit duration
                                isTransmitting = false;
                                break;
                            }
                        } catch (InterruptedException e) {
                            e.printStackTrace();
                        }
                    }
                    Log.d(TAG, "playFT8Signal: transmitting over CAT is finished.");
                    afterPlayAudio();
                    return true;
                }
            }
        }


        // QMX CAT tones: the radio makes the FSK itself from TA commands, no audio.
        if (onDoTransmitted != null && onDoTransmitted.supportQmxCatTones()) {
            // Fresh cancel state for this cycle, as the sound-card path below does;
            // a stale flag from the previous over would skip every symbol.
            txAudioCancelled = false;
            runPlaybackWithTeardown(() -> playViaQmxCatTones(msg), this::afterPlayAudio);
            return true;
        }

        // enter sound card mode
        float[] buffer;
        buffer = GenerateFT8.generateFt8(msg, GeneralVariables.getBaseFrequency()
                , GeneralVariables.audioSampleRate);
        if (buffer == null) {
            // Waveform generation failed: nothing goes on the air, so the caller must
            // not log this as a completed QSO.
            afterPlayAudio();
            return false;
        }

        // Fresh cancel state for this cycle's playback (consumed by the chunked
        // AudioTrack loop below; the USB path has its own cancel via
        // UsbAudioNative.resetCancel/cancelWrite).
        txAudioCancelled = false;

        // USB audio output path. Logged so a dev-screen reader can see
        // which branch was taken — the difference between TX going out
        // the USB radio (this branch) vs. Android's default sink (the
        // AudioTrack branch below) was the whole reason for #84, and we
        // currently have no way to tell from debug.log which one fired.
        GeneralVariables.fileLog(String.format(
                "playFT8Signal: TX path branch: audioOutputDeviceId=%d "
                        + "usbAudioOutputVidPid=%04X:%04X volume=%.0f%% autoVolume=%b",
                GeneralVariables.audioOutputDeviceId,
                GeneralVariables.usbAudioOutputVendorId,
                GeneralVariables.usbAudioOutputProductId,
                GeneralVariables.volumePercent * 100f,
                GeneralVariables.autoVolumeEnabled));
        if (GeneralVariables.audioOutputDeviceId == -1
                && GeneralVariables.usbAudioOutputVendorId != 0) {
            GeneralVariables.fileLog("playFT8Signal: using USB audio (direct) output");
            playViaUsbAudio(buffer);
            return true;
        }
        GeneralVariables.fileLog(
                "playFT8Signal: using AudioTrack output (Android default sink)");

        // Own the whole sound-card branch under a guaranteed single teardown.
        // Everything below claims audio focus and keeps PTT keyed, then builds
        // and drives an AudioTrack — any of which can throw on a bad route/rate,
        // a DEAD_OBJECT, or an uninitialized track. DoTransmitRunnable (the TX
        // worker) has no top-level try/catch, so an escaping exception would
        // crash the app AND strand PTT keyed + audio focus held. Mirrors
        // playTuneTone's try/catch/finally.
        runPlaybackWithTeardown(() -> playViaAudioTrack(buffer), this::afterPlayAudio);
        return true;
    }

    /**
     * Sound-card (Android default sink) FT8 TX playback: claim exclusive audio
     * focus, build and drive the streaming AudioTrack, and drain the tail. Must
     * run under {@link #runPlaybackWithTeardown} so PTT/focus/track teardown
     * ({@link #afterPlayAudio}) always happens, even if an AudioTrack call
     * throws. Sibling of {@link #playViaUsbAudio}.
     */
    private void playViaAudioTrack(float[] buffer) {
        // This branch shares Android's mixer with every other app, so claim
        // exclusive focus for the transmission. Denial is log-only: TX must
        // still go out.
        boolean focusGranted = txAudioFocus.acquire(GeneralVariables.getMainContext());
        GeneralVariables.fileLog("playFT8Signal: audio focus "
                + (focusGranted ? "granted (exclusive)" : "NOT granted — other-app audio may mix into TX"));

        // Resolve the preferred sink up front: the TX channel selection needs its
        // channel count before the track is built, and the same AudioDeviceInfo is
        // handed to setPreferredDevice below.
        final AudioDeviceInfo preferredOutputDevice = GeneralVariables.audioOutputDeviceId > 0
                ? findAudioDeviceById(GeneralVariables.audioOutputDeviceId,
                        AudioManager.GET_DEVICES_OUTPUTS)
                : null;
        // Which side of a stereo sink carries the waveform. "Both" — the default
        // and, on a mono or unknown device, the only possibility — keeps the
        // historical MONO open: the framework duplicates it to every channel, so
        // that path is byte-for-byte what it always was. This matters more than
        // it looks; see the FT8 TX audio pipeline notes in AGENTS.md for how
        // little it takes to turn an audible transmission into an undecodable one.
        final TxChannelLayout layout = resolveTxLayout(preferredOutputDevice);

        Log.d(TAG, String.format("playFT8Signal: Preparing sound card playback... bit depth: %s, sample rate: %d, channels: %d"
                , GeneralVariables.audioOutput32Bit ? "Float32" : "Int16"
                , GeneralVariables.audioSampleRate, layout.channels));
        if (layout.isStereo()) {
            GeneralVariables.fileLog(
                    "playFT8Signal: stereo TX open, channel select=" + layout.selection);
        }
        attributes = buildTxAudioAttributes();

        int encoding = GeneralVariables.audioOutput32Bit
                ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT;
        myFormat = new AudioFormat.Builder().setSampleRate(GeneralVariables.audioSampleRate)
                .setEncoding(encoding)
                .setChannelMask(layout.channelMask).build();

        // MODE_STREAM (was MODE_STATIC) with a deliberately SMALL buffer so we can
        // apply TX volume live: we feed the generated waveform out in ~50ms chunks,
        // re-reading volumePercent for each chunk, and a blocking write only commits
        // a chunk once the device has room. The buffer depth (~200ms) bounds how much
        // audio is already queued at the old level, i.e. the worst-case latency from
        // a slider move to the level changing on air — instant enough to pull drive
        // down and protect the rig mid-over, which baking volume into a one-shot
        // MODE_STATIC write could not do (the slider only took effect next cycle).
        int bytesPerSample = GeneralVariables.audioOutput32Bit ? 4 : 2;
        // ~200ms at whatever channel count the layout opened with.
        int targetBufBytes = layout.bufferBytes(GeneralVariables.audioSampleRate, bytesPerSample);
        int minBuf = AudioTrack.getMinBufferSize(GeneralVariables.audioSampleRate,
                layout.channelMask, encoding);
        int bufBytes = Math.max(targetBufBytes, minBuf > 0 ? minBuf : targetBufBytes);
        audioTrack = buildTxAudioTrack(attributes, myFormat, bufBytes, "playFT8Signal");

        // set preferred output device
        if (GeneralVariables.audioOutputDeviceId > 0) {
            boolean ok = audioTrack.setPreferredDevice(preferredOutputDevice); // null resets to default
            // Logs the REQUESTED id (what was persisted) and the RESOLVED one separately --
            // see MicRecorder's matching reinit log for why these can legitimately differ.
            GeneralVariables.fileLog(String.format(
                    "playFT8Signal: AudioTrack preferredDevice requestedId=%d resolvedId=%d ok=%b deviceFound=%b",
                    GeneralVariables.audioOutputDeviceId,
                    preferredOutputDevice == null ? -1 : preferredOutputDevice.getId(),
                    ok, preferredOutputDevice != null));
        } else {
            applyDefaultOutputRoutingOverride(audioTrack);
        }

        // Skip leading samples if we started transmitting late, so audio still ends on the cycle boundary.
        int skipSamples = (lateStartSkipMs * GeneralVariables.audioSampleRate) / 1000;
        if (skipSamples < 0) skipSamples = 0;
        if (skipSamples >= buffer.length) skipSamples = 0;
        int playLength = buffer.length - skipSamples;

        // Keep the track at unity: TX level is carried in the sample values (we scale
        // each chunk below). On routes where AudioTrack.setVolume() works (phone
        // speaker) this avoids double-attenuation; on routes where it's a no-op (USB
        // Audio Class sound cards delegating level to device hardware) the in-sample
        // gain is what actually controls the rig's drive.
        audioTrack.play();
        audioTrack.setVolume(1.0f);
        // Put back media volume the phone lowered (issue #985). Media volume is
        // per output device, so this waits until the track is playing on its TX
        // route (SCO dropped, A2DP/preferred device applied) and runs before the
        // first sample is written (Copilot review on #986).
        radio.ks3ckc.ft8af.MediaVolumeRestore.restore(GeneralVariables.getMainContext(), "tx");

        // Stream the waveform in chunks, re-reading volumePercent each chunk so a
        // slider move ramps the on-air level within ~1 chunk + buffer depth.
        final int chunkSamples = Math.max(1, GeneralVariables.audioSampleRate / 20); // ~50ms
        // Stereo scratch, allocated once: the interleave runs every ~50ms and a
        // fresh array per chunk is churn for nothing. Unused (null) on mono.
        final float[] stereoScratch =
                layout.isStereo() ? new float[layout.samplesForFrames(chunkSamples)] : null;
        int framesWritten = 0;
        boolean writeError = false;
        int offset = 0;
        while (offset < playLength) {
            if (txAudioCancelled || !isTransmitting) break;
            int chunkLen = Math.min(chunkSamples, playLength - offset);
            // applyVolume reads volumePercent fresh for this chunk (live gain) and
            // performs the late-start slice at skipSamples + offset.
            float[] chunk = applyVolume(buffer, skipSamples + offset, chunkLen,
                    GeneralVariables.volumePercent);

            // On a stereo open the framework wants interleaved frames, with the
            // channel the operator excluded silenced. Mono hands the chunk
            // straight through — the original single-buffer write.
            float[] toWrite = layout.layOut(chunk, chunkLen, stereoScratch);
            int writeSamples = layout.samplesForFrames(chunkLen);

            int writeResult;
            if (GeneralVariables.audioOutput32Bit) {
                writeResult = audioTrack.write(toWrite, 0, writeSamples, AudioTrack.WRITE_BLOCKING);
            } else {
                short[] audio_data = floatToInt16NoPad(toWrite, writeSamples);
                writeResult = audioTrack.write(audio_data, 0, writeSamples, AudioTrack.WRITE_BLOCKING);
            }

            if (writeResult < 0) {
                Log.e(TAG, String.format("Playback error: %d", writeResult));
                writeError = true;
                break;
            }
            // write() counts samples, getPlaybackHeadPosition() counts frames — the
            // drain wait below compares the two, so convert here.
            framesWritten += layout.framesFromSamples(writeResult);
            offset += chunkLen;
        }

        // Append the 8-sample zero pad once at the end (QP-7C RP2040 audio
        // detection compatibility), only for the int16 path — matches the old
        // float2Short() behavior. Skipped if we errored or were cancelled.
        if (!writeError && !txAudioCancelled && isTransmitting
                && !GeneralVariables.audioOutput32Bit) {
            short[] pad = layout.zeroPad();// 8 frames, whatever the channel count
            int padResult = audioTrack.write(pad, 0, pad.length, AudioTrack.WRITE_BLOCKING);
            if (padResult > 0) framesWritten += layout.framesFromSamples(padResult);
        }

        // Blocking writes return once data is *buffered*, not played. Wait for the
        // tail (up to bufBytes) to actually drain before releasing, so we don't
        // truncate the end of the message. A STOP cancel skips the wait (the UI
        // thread has already paused+flushed for immediate silence).
        if (!writeError && !txAudioCancelled) {
            while (isTransmitting && !txAudioCancelled) {
                int head = audioTrack.getPlaybackHeadPosition();
                if (head >= framesWritten) break;
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }

        // Teardown (drops PTT + releases the track + audio focus) is run by
        // runPlaybackWithTeardown's finally, so it happens on both the normal
        // exit here and any thrown AudioTrack failure above. The UI thread never
        // releases the streaming track — it only flips txAudioCancelled and
        // pauses/flushes — so there's no release race against this write loop.
    }

    /**
     * Runs a sound-card playback {@code body}, then {@code teardown} exactly
     * once — whether the body returns normally or throws. The AudioTrack
     * setup/play/write in the body can throw (device route change, DEAD_OBJECT,
     * an uninitialized track) and the TX worker ({@link DoTransmitRunnable}) has
     * no top-level try/catch, so an escaping exception would crash the app and
     * leave PTT keyed + audio focus held + the track leaked — a stuck carrier is
     * never acceptable. Swallow-and-log the failure and always tear down,
     * mirroring {@link #playTuneTone}.
     *
     * <p>Package-visible for testing. Its parameters are plain {@link Runnable}s,
     * so a test can drive it with no Android dependency beyond the
     * {@link Log} call below — which is a no-op stub under the module's
     * {@code unitTests.returnDefaultValues} setting.
     */
    /**
     * Send this over as QMX TA commands, one per symbol on the symbol clock,
     * then key up with {@code TA0;}. PTT ({@code TX;}/{@code RX;}) stays with
     * the normal keying path. Must run under {@link #runPlaybackWithTeardown}.
     */
    private void playViaQmxCatTones(Ft8Message msg) {
        ModeProfile mode = GeneralVariables.currentMode();
        byte[] a91 = GenerateFT8.generateA91(msg, true);
        if (a91 == null) return;
        byte[] tones = new byte[mode.numTones];
        mode.encode(a91, tones);
        double baseHz = GeneralVariables.getBaseFrequency();
        int skip = QmxCatTones.symbolsToSkip(lateStartSkipMs, mode.symbolPeriod, tones.length);
        long periodNs = (long) (mode.symbolPeriod * 1e9);
        GeneralVariables.fileLog(String.format(java.util.Locale.ROOT,
                "playFT8Signal: QMX CAT tones, %d symbols from %d, base %.1f Hz",
                tones.length, skip, baseHz));

        long startNs = SystemClock.elapsedRealtimeNanos();
        String last = null;
        int sent = 0;
        long worstLateUs = 0;
        boolean stopped = false;
        try {
            for (int i = skip; i < tones.length; i++) {
                if (!isTransmitting || txAudioCancelled) {
                    stopped = true;
                    break;
                }
                long dueNs = startNs + (i - skip) * periodNs;
                sleepUntil(dueNs);
                long lateUs = (SystemClock.elapsedRealtimeNanos() - dueNs) / 1000;
                if (lateUs > worstLateUs) worstLateUs = lateUs;
                String cmd = QmxCatTones.taCommand(
                        QmxCatTones.toneHz(baseHz, tones[i] & 0xFF, mode.symbolPeriod));
                if (!cmd.equals(last)) {
                    onDoTransmitted.sendQmxCatCommand(cmd);
                    last = cmd;
                    sent++;
                }
            }
            // Hold the last symbol for its full period before keying up.
            if (!stopped) sleepUntil(startNs + (tones.length - skip) * periodNs);
        } finally {
            boolean keyUp = QmxCatTones.keyUpAfterTones(txRestartPending, isTransmitting);
            if (keyUp) onDoTransmitted.sendQmxCatCommand(QmxCatTones.KEY_UP);
            GeneralVariables.fileLog(String.format(java.util.Locale.ROOT,
                    "playFT8Signal: QMX CAT tones done, %d TA commands, worst symbol lateness %.1f ms%s",
                    sent, worstLateUs / 1000.0,
                    stopped ? (keyUp ? " (stopped)" : " (swapping message, still keyed)") : ""));
        }
    }

    /** Sleep until {@code elapsedRealtimeNanos} reaches {@code dueNs}; spins the last ms. */
    private static void sleepUntil(long dueNs) {
        while (true) {
            long remainingNs = dueNs - SystemClock.elapsedRealtimeNanos();
            if (remainingNs <= 0) return;
            if (remainingNs > 2_000_000L) {
                try {
                    Thread.sleep((remainingNs - 1_000_000L) / 1_000_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            } else {
                Thread.yield();
            }
        }
    }

    static void runPlaybackWithTeardown(Runnable body, Runnable teardown) {
        try {
            body.run();
        } catch (Exception e) {
            Log.e(TAG, "FT8 AudioTrack playback failed", e);
        } finally {
            teardown.run();
        }
    }

    /**
     * Play FT8 signal through USB audio device.
     */
    private void playViaUsbAudio(float[] buffer) {
        GeneralVariables.fileLog(String.format(
                "playViaUsbAudio: start, VID=%04X PID=%04X samples=%d rate=%d",
                GeneralVariables.usbAudioOutputVendorId,
                GeneralVariables.usbAudioOutputProductId,
                buffer.length, GeneralVariables.audioSampleRate));

        Context context = GeneralVariables.getMainContext();
        if (context == null) {
            GeneralVariables.fileLog("playViaUsbAudio: ABORT no main context");
            afterPlayAudio();
            return;
        }

        UsbDevice device = UsbAudioDevice.findDeviceByVidPid(context,
                GeneralVariables.usbAudioOutputVendorId,
                GeneralVariables.usbAudioOutputProductId);
        if (device == null) {
            GeneralVariables.fileLog(String.format(
                    "playViaUsbAudio: ABORT USB audio output device not found "
                            + "by VID:PID %04X:%04X",
                    GeneralVariables.usbAudioOutputVendorId,
                    GeneralVariables.usbAudioOutputProductId));
            afterPlayAudio();
            return;
        }

        UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usbManager == null) {
            GeneralVariables.fileLog("playViaUsbAudio: ABORT UsbManager is null");
            afterPlayAudio();
            return;
        }
        if (!usbManager.hasPermission(device)) {
            GeneralVariables.fileLog(
                    "playViaUsbAudio: ABORT no USB permission for output device "
                            + "(re-pick (USB direct) in Settings to re-grant)");
            afterPlayAudio();
            return;
        }

        UsbAudioDevice usbDev = new UsbAudioDevice();
        if (!usbDev.open(context, device)) {
            GeneralVariables.fileLog(
                    "playViaUsbAudio: ABORT UsbAudioDevice.open() failed "
                            + "(descriptor parse or claimInterface failed)");
            afterPlayAudio();
            return;
        }

        if (!usbDev.hasOutput()) {
            GeneralVariables.fileLog(
                    "playViaUsbAudio: ABORT device has no output endpoint");
            usbDev.close();
            afterPlayAudio();
            return;
        }

        if (!usbDev.activateOutput(48000)) {
            GeneralVariables.fileLog(
                    "playViaUsbAudio: ABORT activateOutput(48000) failed "
                            + "(alt-setting select or rate setup failed)");
            usbDev.close();
            afterPlayAudio();
            return;
        }
        GeneralVariables.fileLog(
                "playViaUsbAudio: device opened, output activated at 48000 Hz");

        // Skip leading samples if we started transmitting late, so audio still ends on the cycle boundary.
        int skipSamples = (lateStartSkipMs * GeneralVariables.audioSampleRate) / 1000;
        if (skipSamples < 0) skipSamples = 0;
        if (skipSamples >= buffer.length) skipSamples = 0;
        int playLength = buffer.length - skipSamples;

        // Pass the full-scale slice; TX volume is applied live as the buffer
        // drains (native scales each sample in its write loop, the UsbRequest
        // fallback scales per chunk), so the slider attenuates the in-progress
        // TX within tens of ms instead of next cycle. applyVolume at unity here
        // just performs the late-start slice.
        float[] unscaled = applyVolume(buffer, skipSamples, playLength, 1.0f);

        GeneralVariables.fileLog(String.format(
                "playViaUsbAudio: calling writeAudio playLength=%d rate=%d",
                playLength, GeneralVariables.audioSampleRate));
        boolean success = usbDev.writeAudio(unscaled, GeneralVariables.audioSampleRate);
        GeneralVariables.fileLog(buildWriteAudioResultLog(success));
        // A drop is invisible at the rig (it keys and shows normal behavior but
        // transmits dead air), so tell the operator — unless the "failure" is
        // just the user pressing STOP mid-message.
        if (shouldWarnTxDropped(success, UsbAudioNative.writeCancelled)) {
            ToastMessage.show(GeneralVariables.getStringFromResource(R.string.tx_audio_dropped));
        }

        usbDev.close();
        afterPlayAudio();
    }

    /**
     * Whether a failed USB-audio write warrants the on-screen "TX dropped"
     * warning. A cancelled write is the operator's own STOP, not a fault.
     *
     * <p>Package-visible for testing.
     */
    static boolean shouldWarnTxDropped(boolean success, boolean cancelled) {
        return !success && !cancelled;
    }

    /**
     * Builds the debug-log line for a {@code writeAudio} result. A failure here
     * means the USB write dropped this cycle's audio: the rig was keyed (PTT/CAT
     * already sent) but no tones went out, so it transmits dead air for the full
     * 15 s slot. The QSO sequencer is RX-driven and self-corrects next cycle, so
     * this isn't fatal — but it's invisible to the operator (rig keys normally),
     * which is exactly why the dropped case is spelled out rather than logged as
     * a bare "FAILED".
     *
     * <p>Package-visible for testing.
     */
    static String buildWriteAudioResultLog(boolean success) {
        if (success) {
            return "playViaUsbAudio: writeAudio returned OK";
        }
        return "playViaUsbAudio: writeAudio returned FAILED — TX DROPPED, "
                + "no audio sent this cycle (rig keyed but silent)";
    }

    /**
     * Abort the audio currently on the air and replay this same over with the message the
     * sequencer has just chosen. Called from the decode thread when the late full-slot
     * pass advances the QSO after key-up; see {@link #shouldRestartForNewOrder} for when
     * that is safe.
     *
     * <p>Uses the same cancel machinery as a STOP ({@code setTransmitting(false)}) to stop
     * the writers mid-buffer, but deliberately leaves {@code isTransmitting} set and never
     * calls {@code onAfterTransmit}: <strong>PTT stays keyed across the swap</strong>.
     * Dropping and re-raising PTT would add the rig's full key-up delay (plus, on many
     * rigs, a relay cycle) in the middle of a transmission — far more disruptive than the
     * message change itself, and on some rigs enough to miss the slack window entirely.
     * The TX worker's replay loop in {@link DoTransmitRunnable} picks it up from here.
     */
    private void requestTxRestart() {
        txRestartPending = true;
        // Same two writers setTransmitting(false) stops: the native/fallback USB write
        // and the chunked MODE_STREAM AudioTrack loop.
        UsbAudioNative.cancelWrite();
        txAudioCancelled = true;
        AudioTrack t = audioTrack;
        if (t != null) {
            try {
                if (t.getState() != AudioTrack.STATE_UNINITIALIZED
                        && t.getPlayState() != AudioTrack.PLAYSTATE_STOPPED) {
                    t.pause();
                    t.flush();
                }
            } catch (IllegalStateException ignored) {
                // Worker already released the track between our read and here.
            }
        }
    }

    /** One-shot read of the restart request; clears it so each swap replays exactly once. */
    private boolean consumeTxRestart() {
        if (!txRestartPending) return false;
        txRestartPending = false;
        return true;
    }

    /**
     * The message to put on the air right now: the armed free text if one is set,
     * otherwise the standard message for the current {@code functionOrder}. Shared by the
     * initial key-up and the mid-cycle swap replay so both resolve the over identically.
     */
    private Ft8Message currentTransmitMessage() {
        Ft8Message msg;
        if (transmitFreeText) {
            msg = new Ft8Message("CQ", GeneralVariables.myCallsign, freeText);
            msg.i3 = 0;
            msg.n3 = 0;
        } else {
            msg = getFunctionCommand(functionOrder);
        }
        msg.modifier = GeneralVariables.toModifier;
        return msg;
    }

    /** Push the on-air message text to the TX banner / mini-log. */
    @SuppressLint("DefaultLocale")
    private void postTransmittingMessage(Ft8Message msg) {
        mutableTransmittingMessage.postValue(String.format(" (%.0fHz) %s",
                GeneralVariables.getBaseFrequency(), msg.getMessageText()));
    }

    /**
     * Actions after audio playback completes, including the onAfterTransmit callback for closing PTT.
     *
     * <p>A pending mid-cycle message swap takes an early exit that releases only the audio
     * resources: PTT stays keyed, {@code isTransmitting} stays true, and no
     * {@code onAfterTransmit} fires, so the over continues seamlessly with the new message
     * (see {@link #requestTxRestart}). Everything below the exit is genuine end-of-over
     * teardown and must not run mid-swap.
     */
    private void afterPlayAudio() {
        // The swap exit is conditional on STILL TRANSMITTING. A STOP or deactivation
        // (setTransmitting(false) / setActivated(false)) can land between the swap being
        // queued and the writers unwinding; taking the early exit then would skip
        // onAfterTransmit and leave the rig KEYED, and would leave txRestartPending set
        // for a replay the operator just cancelled. Falling through instead drops the
        // swap and runs the real end-of-over teardown, which is what a stop means.
        if (txRestartPending && isTransmitting) {
            if (audioTrack != null) {
                audioTrack.release();
                audioTrack = null;
            }
            txAudioFocus.release();
            return;
        }
        txRestartPending = false;
        if (onDoTransmitted != null) {
            onDoTransmitted.onAfterTransmit(getFunctionCommand(functionOrder), functionOrder);
        }
        // Notify meter protection controller that the TX cycle ended (between-cycle ALC adjust)
        if (meterProtectionController != null) {
            meterProtectionController.onTxCycleEnd();
        }
        isTransmitting = false;
        mutableIsTransmitting.postValue(false);
        if (audioTrack != null) {
            audioTrack.release();
            audioTrack = null;
        }
        txAudioFocus.release();
        // One-shot free text (WSJT-X Tx5 style) just finished sending: stop here
        // instead of repeating it every cycle, and revert to standard messages so
        // the next CQ is a normal CQ. Safe to deactivate now — the audio has already
        // drained (isTransmitting is false above), so setActivated(false)'s
        // setTransmitting(false) is a no-op for playback and just clears the run.
        if (shouldStopAfterOneShot(transmitFreeText, freeTextOneShot)) {
            freeTextOneShot = false;
            transmitFreeText = false;
            setActivated(false);
        }
    }

    // actions when QSO completes successfully
    private void doComplete() {
        messageEndTime = UtcTimer.getSystemTime();// get the end time

        // if the other party has no grid, look it up from the historical callsign-grid mapping
        toMaidenheadGrid = GeneralVariables.getGridByCallsign(toCallsign.callsign, databaseOpr);

        if (messageStartTime == 0) {// if start time is missing, use current time
            messageStartTime = UtcTimer.getSystemTime();
        }


        // look up signal report from history
        // processing signal reports here because saved reports often differ from actual QSO reports
        // Snapshot the shared transmitMessages list once: it is mutated concurrently
        // by the decode thread (add / trimToMessageCount remove(0) / clear), so a live
        // size()-then-get(i) scan can throw IndexOutOfBounds when the list shrinks
        // mid-scan. Iterating a private copy is race-free and preserves the
        // most-recent-first (reverse index) semantics.
        List<Ft8Message> transmitMessagesSnapshot = new ArrayList<>(GeneralVariables.transmitMessages);
        // iterate through received signal reports from the other party
        for (int i = transmitMessagesSnapshot.size() - 1; i >= 0; i--) {
            Ft8Message message = transmitMessagesSnapshot.get(i);
            if ((GeneralVariables.checkFun3(message.extraInfo)
                    || GeneralVariables.checkFun2(message.extraInfo))
                    && (message.callsignFrom.equals(toCallsign.callsign)
                    && GeneralVariables.checkIsMyCallsign(message.callsignTo))) {
                    //&& message.callsignTo.equals(GeneralVariables.myCallsign))) {
                receiveTargetReport = getReportFromExtraInfo(message.extraInfo);
                break;
            }
        }
        // iterate through signal reports I sent to the other party
        for (int i = transmitMessagesSnapshot.size() - 1; i >= 0; i--) {
            Ft8Message message = transmitMessagesSnapshot.get(i);
            if ((GeneralVariables.checkFun3(message.extraInfo)
                    || GeneralVariables.checkFun2(message.extraInfo))
                    && (message.callsignTo.equals(toCallsign.callsign)
                    && GeneralVariables.checkIsMyCallsign(message.callsignFrom))) {
                    //&& message.callsignFrom.equals(GeneralVariables.myCallsign))) {
                sentTargetReport = getReportFromExtraInfo(message.extraInfo);
                break;
            }
        }


        messageEndTime = UtcTimer.getSystemTime();
        if (onDoTransmitted != null) {// for saving QSO records
            onTransmitSuccess.doAfterTransmit(new QSLRecord(
                    messageStartTime,
                    messageEndTime,
                    GeneralVariables.myCallsign,
                    GeneralVariables.getMyMaidenhead4Grid(),
                    toCallsign.callsign,
                    toMaidenheadGrid,
                    sentTargetReport != -100 ? sentTargetReport : sendReport,
                    receiveTargetReport != -100 ? receiveTargetReport : receivedReport,// if signal report for the other party is not -100, use the sent signal report record
                    GeneralVariables.currentMode().displayName,
                    GeneralVariables.band,
                    Math.round(GeneralVariables.getBaseFrequency())
            ));

            GeneralVariables.addQSLCallsign(toCallsign.callsign);// add successfully contacted callsign to the list
            ToastMessage.show(String.format("QSO : %s , at %s", toCallsign.callsign
                    , BaseRigOperation.getFrequencyAllInfo(GeneralVariables.band)));
            mutableQsoCompletedAt.postValue(messageEndTime);// signal UI celebration
        }

    }

    /**
     * Set the current transmit command order.
     *
     * @param order order
     */
    public void setCurrentFunctionOrder(int order) {
        functionOrder = order;
        markCurrentOrder(functionList, order);
        if (order == 1) {
            resetTargetReport();// reset signal reports
        }
        // Moving to RR73/73 no longer logs the QSO here: it's logged when that message is
        // actually transmitted (DoTransmitRunnable), or when the partner sends RR73/73.
        mutableFunctions.postValue(snapshotForUi(functionList));
    }


    /**
     * When the target is a compound callsign (non-standard), JTDX reply may be shortened.
     *
     * @param fromCall the other party's callsign
     * @param toCall   my target callsign
     * @return true/false
     */
    private boolean checkCallsignIsCallTo(String fromCall, String toCall) {
        if (toCall.contains("/")) {// when the callsign contains a slash, JTDX strips characters after /
            return toCall.contains(fromCall);
        } else {
            return fromCall.equals(toCall);
        }
    }

    /**
     * Check the count of the target callsign in the "from" field of messages.
     * Returns 0 if the target callsign is calling me, >1 if the target is calling someone else.
     *
     * @param messages message list
     * @return 0: target is calling me, 1: no messages from the target, >1: target is calling others
     */
    private int checkTargetCallMe(ArrayList<Ft8Message> messages) {
        int fromCount = 1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Ft8Message ft8Message = messages.get(i);
            if (ft8Message.getSequence() == sequential) continue;// skip messages in the same sequence
            if (toCallsign == null) {
                continue;
            }
            //if (ft8Message.getCallsignTo().equals(GeneralVariables.myCallsign)
            if (GeneralVariables.checkIsMyCallsign(ft8Message.getCallsignTo())
                    && checkCallsignIsCallTo(ft8Message.getCallsignFrom(), toCallsign.callsign)) {
                return 0;
            }
            if (checkCallsignIsCallTo(ft8Message.getCallsignFrom(), toCallsign.callsign)) {
                fromCount++;// counter for when "from" is the target callsign
            }
        }
        return fromCount;
    }

    /**
     * Check for the reply message sequence number from the other party in this message list.
     * Returns -1 if not found.
     *
     * @param messages message list
     * @return message sequence number
     */
    private int checkFunctionOrdFromMessages(ArrayList<Ft8Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Ft8Message ft8Message = messages.get(i);
            if (ft8Message.getSequence() == sequential) continue;// skip messages in the same sequence
            if (toCallsign == null) {
                continue;
            }
            // this is call info between both parties
            //if (ft8Message.getCallsignTo().equals(GeneralVariables.myCallsign)
            if (GeneralVariables.checkIsMyCallsign(ft8Message.getCallsignTo())
                    && checkCallsignIsCallTo(ft8Message.getCallsignFrom(), toCallsign.callsign)) {
                //--TODO ---- check if start time is 0; if so, fill in the start time since some calls skip step 1

                // check if this is the signal report from the other party
                if (GeneralVariables.checkFun3(ft8Message.extraInfo)
                        || GeneralVariables.checkFun2(ft8Message.extraInfo)) {
                    // extract signal report from message; if invalid (-100), use the message's report
                    receivedReport = getReportFromExtraInfo(ft8Message.extraInfo);
                    receiveTargetReport = receivedReport;// save the signal report from the other party
                    if (receivedReport == -100) {// if invalid, use the message's report
                        receivedReport = ft8Message.report;
                    }
                }
                sendReport = messages.get(i).hasSnr() ? messages.get(i).snr : 0;// save the received signal

                int order = GeneralVariables.checkFunOrder(ft8Message);// check the message sequence number
                if (order != -1) return order;// successfully parsed the sequence number
            }
        }

        return -1;// no matching message found
    }

    /**
     * Get the signal report from the other party from the extra info. Returns -100 on failure.
     *
     * @param extraInfo extra info
     * @return signal report
     */
    private int getReportFromExtraInfo(String extraInfo) {
        String s = extraInfo.replace("R", "").trim();
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return -100;
        }
    }

    /**
     * Check if the message should be excluded:
     * 1. Same transmit sequence
     * 2. Not on the same band
     * 3. Callsign prefix is in the exclusion list
     *
     * @param msg message
     * @return true/false
     */
    private boolean isExcludeMessage(Ft8Message msg) {
        return msg.getSequence() == sequential || msg.band != GeneralVariables.band
                || GeneralVariables.checkIsExcludeCallsign(msg.callsignFrom);
    }

    /**
     * Check if anyone is CQing me, or if a watched callsign is CQing.
     *
     * @param messages message list
     * @return false = no matching messages, true = matching messages found
     */
    //@RequiresApi(api = Build.VERSION_CODES.N)
    private boolean checkCQMeOrFollowCQMessage(ArrayList<Ft8Message> messages) {
        return checkCQMeOrFollowCQMessage(messages, false);
    }

    /**
     * Whether Hunt (auto-answer) is armed but still idle — i.e. we are in the CQ baseline
     * state ({@code functionOrder == 6}, target null/"CQ") with no station locked to answer.
     *
     * <p>Hunt arms the sequencer with {@code setActivated(true)} so it can reply, but it
     * answers other stations' CQs and must never call CQ itself. In this idle state the
     * transmit slot stays silent and we just keep listening; once
     * {@link #checkCQMeOrFollowCQMessage} locks a caller (order advances past 6 and the
     * target becomes a real callsign) this returns false and the reply transmits normally.
     * When Hunt is off ({@code autoFollowCQ == false}) this is always false, so a normal
     * user CQ run is unaffected.
     *
     * @param autoFollowCQ  the Hunt flag (GeneralVariables.autoFollowCQ)
     * @param functionOrder the current TX sequence step (6 == CQ baseline)
     * @param toCallsign    the current TX target, if any
     */
    static boolean isHuntListeningIdle(boolean autoFollowCQ, int functionOrder,
                                       TransmitCallsign toCallsign) {
        if (!autoFollowCQ) return false;
        if (functionOrder != 6) return false;
        // "no target" == null or the CQ placeholder (see TransmitCallsign.haveTargetCallsign).
        return toCallsign == null || !toCallsign.haveTargetCallsign();
    }

    /**
     * Whether the idle-hunt state should suppress transmission this slot.
     * When {@code huntCallsCQ} is true (Hunt+CQ mode), we let the idle hunt
     * fall through to {@code doTransmit()} which sends CQ. The existing
     * {@code checkCQMeOrFollowCQMessage} path will interrupt CQ to answer
     * any incoming callers.
     */
    static boolean shouldSuppressIdleHunt(boolean huntCallsCQ, boolean autoFollowCQ,
                                          int functionOrder, TransmitCallsign toCallsign) {
        if (huntCallsCQ) return false;
        return isHuntListeningIdle(autoFollowCQ, functionOrder, toCallsign);
    }

    /**
     * Whether toggling the TX time-slot should reset the target callsign back to CQ.
     * Switching slots mid-QSO means the operator is abandoning the current contact,
     * so the sequencer must return to the CQ baseline. When the target is already
     * "CQ" (or absent) there is nothing to abandon, so no reset is needed.
     *
     * <p>The decision is based solely on the target callsign, not on
     * {@code functionOrder}. {@code resetToCQ()} sets {@code functionOrder = 6}
     * but does not post {@code mutableFunctionOrder}, so callers reading the
     * LiveData can see a stale order while the target is already at CQ. Using
     * only the callsign avoids an unnecessary reset (and its side-effects:
     * clearing the caller queue, setting pendingUserCQ) in that case.
     *
     * @param targetCallsign  the current target callsign string, if any
     */
    public static boolean shouldResetTargetOnSlotToggle(String targetCallsign) {
        return targetCallsign != null
                && !targetCallsign.trim().isEmpty()
                && !"CQ".equalsIgnoreCase(targetCallsign.trim());
    }

    private boolean checkCQMeOrFollowCQMessage(ArrayList<Ft8Message> messages, boolean suppressHunt) {
        // these messages are freshly decoded
        // both loops check for CQ-me messages. The first loop prioritizes checking for my target callsign,
        // to prevent replying inconsistently when multiple targets are calling me.
        // check CQ-me, not 73, and is my call target
        for (int i = messages.size() - 1; i >= 0; i--) {// check if anyone is CQing me (TO:ME, not 73)
            Ft8Message msg = messages.get(i);
            if (isExcludeMessage(msg)) continue;// check if this is an excluded message
            if (isCappedContinuation(cappedCallsign, msg.getCallsignFrom(),
                    GeneralVariables.checkFunOrder(msg))) continue;// Max 73 Sends: don't restart the capped loop
            if (toCallsign == null) break;

            //if (msg.getCallsignTo().equals(GeneralVariables.myCallsign)
            if (GeneralVariables.checkIsMyCallsign(msg.getCallsignTo())
                    && msg.getCallsignFrom().equals(toCallsign.callsign)//todo test compound callsign case
                    && !GeneralVariables.checkFun5(msg.extraInfo)) {// CQ me, not 73, sender is my watched target
                // before setting transmit, determine message sequence to avoid starting from the beginning
                setTransmit(new TransmitCallsign(msg.i3, msg.n3, msg.getCallsignFrom(), msg.freq_hz
                                , msg.getSequence(), msg.hasSnr() ? msg.snr : 0)
                        , GeneralVariables.checkFunOrder(msg) + 1
                        , msg.extraInfo);
                return true;
            }
        }

        // check CQ me, not 73
        for (int i = messages.size() - 1; i >= 0; i--) {// check if anyone is CQing me (TO:ME, not 73)
            Ft8Message msg = messages.get(i);
            if (isExcludeMessage(msg)) continue;// check if this is an excluded message
            if (isCappedContinuation(cappedCallsign, msg.getCallsignFrom(),
                    GeneralVariables.checkFunOrder(msg))) continue;// Max 73 Sends: don't restart the capped loop
            //if ((msg.getCallsignTo().equals(GeneralVariables.myCallsign)
            if ((GeneralVariables.checkIsMyCallsign(msg.getCallsignTo())
                    && !GeneralVariables.checkFun5(msg.extraInfo))) {// CQ me, not 73

                // Guard: if we're in an active QSO (not CQ), queue the caller instead of switching
                if (functionOrder != 6 && toCallsign != null && toCallsign.haveTargetCallsign()
                        && !msg.getCallsignFrom().equals(toCallsign.callsign)) {
                    enqueueCaller(msg);
                    continue;
                }

                // before setting transmit, determine message sequence to avoid starting from the beginning
                setTransmit(new TransmitCallsign(msg.i3, msg.n3, msg.getCallsignFrom(), msg.freq_hz
                                , msg.getSequence(), msg.hasSnr() ? msg.snr : 0)
                        , GeneralVariables.checkFunOrder(msg) + 1
                        , msg.extraInfo);
                return true;
            }
        }


        // exit if both auto-call modes are off: Hunt (auto-answer any CQ) and
        // auto-call of followed callsigns. These are now independent — Hunt no
        // longer requires autoCallFollow — so the on-screen HUNT toggle is
        // authoritative on its own.
        // suppressHunt: Auto-CQ forces pure CQ — answer direct callers (loops
        // above) but never auto-follow another station's CQ.
        if (suppressHunt || (!GeneralVariables.autoFollowCQ && !GeneralVariables.autoCallFollow)) {
            return false;
        }

        if (toCallsign == null) {
            return false;
        }
        // when there is already a target callsign, do not react to watched callsigns
        if (toCallsign.haveTargetCallsign()) {
            return false;
        }

        // Auto-answer / auto-call is secondary priority, after stations calling us
        // directly (the two loops above). Scan ONLY this cycle's fresh decodes —
        // never the long-lived transmitMessages history. Scanning history would
        // re-select a CQ heard minutes ago (including the very station the operator
        // just abandoned by pressing CQ), which made auto-answer "randomly" lock
        // onto an inactive station and call it forever. Live decodes only, matching
        // the "calling me" loops.
        //
        // All qualifying CQs are collected (most-recent-first) and the Hunt options
        // (priority, pileup avoidance, min-SNR floor) decide which one to answer via
        // HuntTargetSelector — LATEST with no filters reproduces the historical
        // first-qualifying-match behavior.
        ArrayList<Ft8Message> eligible = new ArrayList<>();
        for (int i = messages.size() - 1; i >= 0; i--) {
            Ft8Message msg = messages.get(i);
            if (isExcludeMessage(msg)) continue;// check if this is an excluded message
            // is CQing, or signing off with someone else when "Treat 73 as CQ" is on
            if (!invitesAutoCall(msg, GeneralVariables.treat73AsCQ)) continue;
            // POTA-only Hunt ("CQ POTA" filter): never auto-call a non-POTA CQ (issue #333).
            // Guard on the flag first so the spot/map lookup in isPotaTarget() only runs when
            // the filter is active (this scan runs every decode cycle).
            if (GeneralVariables.huntPotaOnly
                    && huntFilterExcludes(GeneralVariables.huntPotaOnly,
                    radio.ks3ckc.ft8af.pota.PotaCqClassifier.isPotaTarget(msg))) continue;

            // not already worked, not myself, and either Hunt mode is on
            // (auto-answer any CQ) or this is a followed callsign we auto-call
            if (mayAutoCall(GeneralVariables.autoFollowCQ, GeneralVariables.autoCallFollow,
                    GeneralVariables.callsignInFollow(msg.getCallsignFrom()))// Hunt or followed callsign
                    // skip directional CQs aimed at a different DXCC/continent (opt-in)
                    && (!GeneralVariables.respectDirectionalCQ
                    || GeneralVariables.directionalCQIsForMe(cqTargetOf(msg)))
                    && !GeneralVariables.checkQSLCallsign(msg.getCallsignFrom())// not previously contacted successfully
                    && !GeneralVariables.checkIsMyCallsign(msg.callsignFrom)) {// not myself
                eligible.add(msg);
            }
        }

        if (!eligible.isEmpty()) {
            Ft8Message msg = radio.ks3ckc.ft8af.hunt.HuntTargetSelector.pick(eligible, messages);
            if (msg != null) {
                GeneralVariables.fileLog("QSO: auto-follow " + (msg.checkIsCQ() ? "CQ" : "73")
                        + " from " + msg.getCallsignFrom()
                        + " (Hunt=" + GeneralVariables.autoFollowCQ
                        + ", priority=" + GeneralVariables.huntPriority
                        + ", candidates=" + eligible.size() + ")");
                resetTargetReport();
                setTransmit(new TransmitCallsign(msg.i3, msg.n3, msg.getCallsignFrom(), msg.freq_hz
                        , msg.getSequence(), msg.hasSnr() ? msg.snr : 0), 1, msg.extraInfo);

                return true;
            }
        }

        return false;

    }


    public void updateQSlRecordList(int order, TransmitCallsign toCall) {
        if (toCall == null) return;
        if (toCall.callsign.equals("CQ")) return;

        // Lock the whole lookup-create-complete sequence: with the order-4/5 log now
        // firing from the TX worker thread as well as the decode thread, two threads
        // could otherwise both find record==null (double addQSLRecord) or both pass
        // the !record.saved gate (double doComplete) for the same partner — saving
        // the QSO to the database twice. See qslUpdateLock.
        synchronized (qslUpdateLock) {
        QSLRecord record = GeneralVariables.qslRecordList.getRecordByCallsign(toCall.callsign);
        if (record == null) {
            toMaidenheadGrid = GeneralVariables.getGridByCallsign(toCallsign.callsign, databaseOpr);
            record = GeneralVariables.qslRecordList.addQSLRecord(new QSLRecord(
                    messageStartTime,
                    messageEndTime,
                    GeneralVariables.myCallsign,
                    GeneralVariables.getMyMaidenhead4Grid(),
                    toCallsign.callsign,
                    toMaidenheadGrid,
                    sentTargetReport != -100 ? sentTargetReport : sendReport,
                    receiveTargetReport != -100 ? receiveTargetReport : receivedReport,// if signal report is not -100, use the sent signal report record
                    GeneralVariables.currentMode().displayName,
                    GeneralVariables.band,
                    Math.round(GeneralVariables.getBaseFrequency()
                    )));
        }
        // update content based on message sequence
        switch (order) {
            case 1:// update grid and other party's message SNR
                record.setToMaidenGrid(toMaidenheadGrid);
                record.setSendReport(sentTargetReport != -100 ? sentTargetReport : sendReport);
                GeneralVariables.qslRecordList.deleteIfSaved(record);
                break;

            case 2:// update returned signal report from the other party
            case 3:
                record.setSendReport(sentTargetReport != -100 ? sentTargetReport : sendReport);
                record.setReceivedReport(receiveTargetReport != -100 ? receiveTargetReport : receivedReport);
                GeneralVariables.qslRecordList.deleteIfSaved(record);
                break;

            // when in RR73 or 73 state, save the log
            case 4:
            case 5:
                if (!record.saved) {
                    doComplete();// save to database
                    record.saved = true;
                }

                break;
        }
        }

    }

    /**
     * Mark the active run as a single tapped QSO: started by tapping a decode
     * (or the QsoSheet "Call" button) to work one specific station. When that
     * QSO completes, {@link #parseMessageToFunction} stops transmitting instead
     * of idling on CQ — unless Hunt or Auto-CQ-after-QSO is enabled, or a direct
     * caller / Hunt target keeps the run alive. Cleared by {@link #userResetToCQ}
     * (a CQ run) and {@link #setActivated}(false).
     */
    public void beginSingleQso() {
        singleQsoMode = true;
    }

    /**
     * Decide whether to stop transmitting after a QSO completes.
     *
     * <p>A QSO started by tapping a decode ({@code singleQsoMode}) is a single
     * shot: when it finishes we stop rather than idling on CQ. The operator
     * keeps the run going by enabling Hunt ({@code autoFollowCQ}) or Auto-CQ
     * after QSO ({@code autoCQAfterQSO}); a queued caller or Hunt target that
     * already picked up the next contact ({@code continued}) also keeps us
     * active. A run that did not start as a single tapped QSO (e.g. pressing CQ)
     * is never stopped here.
     *
     * @param continued      a dequeued caller or Hunt/auto-follow already set up the next QSO
     * @param autoCQAfterQSO the Auto-CQ-after-QSO setting (keep calling CQ)
     * @param autoFollowCQ   the Hunt toggle (auto-answer any CQ)
     * @param singleQsoMode  the active run started as a single tapped QSO
     * @return true if TX should be deactivated now
     */
    static boolean shouldStopAfterQso(boolean continued, boolean autoCQAfterQSO,
                                      boolean autoFollowCQ, boolean singleQsoMode) {
        return singleQsoMode && !continued && !autoCQAfterQSO && !autoFollowCQ;
    }

    /**
     * Entry point for changing the transmit program based on decoded messages from the watch list.
     *
     * @param msgList message list
     */
    //@RequiresApi(api = Build.VERSION_CODES.N)
    public void parseMessageToFunction(ArrayList<Ft8Message> msgList) {
        parseMessageToFunction(msgList, false);
    }

    /**
     * Parse decoded messages and drive the QSO state machine.
     *
     * <p>When {@code evidenceOnly} is true (deep / subtraction / late-pass decodes,
     * see issue: sequencer blind to deep decodes), the messages may contribute
     * <em>positive evidence</em> — the partner replied, someone is calling me —
     * but never <em>absence-of-evidence</em> decisions (no-reply counting,
     * give-up, "partner went silent" completions). The fast pass already made
     * this cycle's absence calls; letting a deep pass repeat them would
     * double-count no-replies within one cycle.
     *
     * @param msgList      message list (a single decode pass's deliveries)
     * @param evidenceOnly true for deep/late-pass decodes
     */
    public void parseMessageToFunction(ArrayList<Ft8Message> msgList, boolean evidenceOnly) {
        parseMessageToFunctionInner(msgList, evidenceOnly);

        // Mid-cycle message swap. Only the evidence-only (deep/late) pass can land after
        // key-up — the fast pass delivers before the slot boundary, in time for the normal
        // TX decision — so only it can leave us transmitting last over's message. Checked
        // here, outside the body, so EVERY path that moves functionOrder above is covered
        // (RR73 reply, completion, give-up) rather than just the ones we remembered to
        // instrument. See shouldRestartForNewOrder for the safety window.
        if (!evidenceOnly) return;
        ModeProfile mode = GeneralVariables.currentMode();
        long msInCycle = UtcTimer.getSystemTime() % mode.slotMillis;
        boolean playbackRestartable = playbackSupportsMidCycleRestart(
                GeneralVariables.connectMode, GeneralVariables.controlMode,
                onDoTransmitted != null && onDoTransmitted.supportTransmitOverCAT());
        if (shouldRestartForNewOrder(isTransmitting, playbackRestartable, transmitFreeText,
                orderAtKeyUp, functionOrder, msInCycle, mode.audioSlackMillis)) {
            GeneralVariables.fileLog("QSO: late decode advanced order " + orderAtKeyUp
                    + " -> " + functionOrder + " at " + msInCycle
                    + "ms into slot; restarting TX with the new message");
            requestTxRestart();
        }
    }

    private void parseMessageToFunctionInner(ArrayList<Ft8Message> msgList, boolean evidenceOnly) {
        if (GeneralVariables.myCallsign.length() < 3) {
            return;
        }
        if (msgList.size() == 0) return;// no messages to parse, return

        // Own-slot early-out: only for the fast pass. An evidence list can mix
        // slots (stashed deep decodes replayed after TX ends), so it relies on
        // the per-message sequence checks inside the matchers instead.
        if (!evidenceOnly && msgList.get(0).getSequence() == sequential) {
            GeneralVariables.fileLog("QSO: skip cycle, newest decode in own slot " + sequential);
            return;
        }
        ArrayList<Ft8Message> messages = new ArrayList<>(msgList);// prevent thread conflicts

        if (GeneralVariables.houndMode) {// DXpedition Hound: dedicated QSO handler
            if (evidenceOnly) return;// Hound sequencing stays fast-pass-only
            handleHoundCycle(messages);
            return;
        }

        int newOrder = checkFunctionOrdFromMessages(messages);// check reply message sequence from the other party; -1 means not received
        // Per-cycle spine of the QSO trace: current state, what (if anything) the
        // other party sent us this cycle, who we're working, and the no-reply count.
        GeneralVariables.fileLog(String.format("QSO: cycle%s slot=%d order=%d newOrder=%d to=%s noReply=%d/%d 73tx=%d/%d",
                evidenceOnly ? "(deep)" : "",
                sequential, functionOrder, newOrder,
                toCallsign != null ? toCallsign.callsign : "null",
                GeneralVariables.noReplyCount, GeneralVariables.noReplyLimit,
                finalAckSends, GeneralVariables.max73Sends));
        if (newOrder != -1) {// if there is a message sequence, reply received; reset error counter
            GeneralVariables.noReplyCount = 0;
        }

        // Who else is calling me this pass, and who has stopped. Done before any
        // branch below returns, so the queue reflects live callers on every cycle
        // of a QSO — not just the ones where the partner went quiet.
        refreshCallerQueue(messages);

        // update the QSO list; if not already recorded, save it
        updateQSlRecordList(newOrder, toCallsign);

        // User cap on RR73/73 transmissions (Max 73 Sends setting). Based on our
        // own send count — deterministic, not partner silence — so it applies on
        // every pass and also bounds the loops the no-reply caps can't reach:
        // the partner re-sending R+report at our RR73, or repeating RR73 at our
        // 73 (each received RR73 would otherwise re-trigger a 73 reply forever).
        boolean ackCapReached = hasReachedMax73Sends(
                GeneralVariables.max73Sends, finalAckSends, functionOrder);

        // FT8 protocol: when we receive RR73/RRR (order 4), always reply with
        // 73 (order 5) before completing the QSO. This handler fires before
        // the completion check so that we never skip the 73 reply — unless the
        // Max 73 Sends cap is reached, in which case we fall through and
        // complete instead of re-sending yet another 73.
        if (newOrder == 4 && !ackCapReached) {
            GeneralVariables.fileLog("QSO: rx RR73 from "
                    + (toCallsign != null ? toCallsign.callsign : "?") + " -> reply 73");
            functionOrder = 5;
            mutableFunctions.postValue(snapshotForUi(functionList));
            mutableFunctionOrder.postValue(functionOrder);
            setCurrentFunctionOrder(functionOrder);
            return;
        }

        // determine QSO success: other party replied 73 (5) || I am at 73 (5) and other party did not reply (-1)
        // or I am at RR73 (4) and no-reply threshold reached with no-reply limit enabled
        // or I am at RR73 (4) and the other party started calling someone else, to prevent RR73 deadlock
        if (ackCapReached || shouldCompleteQso(evidenceOnly, functionOrder, newOrder,
                GeneralVariables.noReplyCount, GeneralVariables.noReplyLimit,
                functionOrder == 4 && checkTargetCallMe(messages) > 1)) {
            if (ackCapReached) {
                GeneralVariables.fileLog("QSO: max 73 sends reached ("
                        + finalAckSends + "/" + GeneralVariables.max73Sends + ")");
                // Gate this station's continuation messages out of the
                // caller-pickup scans below, or their leftover RR73/R+report
                // would restart the QSO in this very cycle.
                cappedCallsign = toCallsign != null && toCallsign.callsign != null
                        ? toCallsign.callsign : "";
            }
            GeneralVariables.fileLog("QSO: complete with "
                    + (toCallsign != null ? toCallsign.callsign : "?")
                    + " (order=" + functionOrder + " newOrder=" + newOrder + ") -> reset to CQ");
            // enter CQ state
            resetToCQ();

            // Auto-CQ: refresh the watchdog on each completed QSO so the run
            // keeps going without a re-tap. An idle CQ (no answers) still times out.
            if (GeneralVariables.autoCQAfterQSO) {
                GeneralVariables.resetLaunchSupervision();
            }

            // try queued callers first, then answer direct callers. When Auto-CQ
            // is on, suppress Hunt so we stay on our run frequency calling CQ
            // instead of chasing someone else's CQ. `continued` is true when one
            // of these picked up the next contact.
            boolean continued = dequeueNextCaller()
                    || checkCQMeOrFollowCQMessage(messages, GeneralVariables.autoCQAfterQSO);
            // A QSO started by tapping a decode is a single shot: once it
            // completes, stop transmitting rather than idling on CQ — unless the
            // operator enabled Hunt or Auto-CQ after QSO, or a caller/Hunt target
            // already kept the run alive.
            if (shouldStopAfterQso(continued, GeneralVariables.autoCQAfterQSO,
                    GeneralVariables.autoFollowCQ, singleQsoMode)) {
                GeneralVariables.fileLog("QSO: single tapped QSO done, Hunt & Auto-CQ off -> stop TX");
                setActivated(false);
            }
            setCurrentFunctionOrder(functionOrder);// set current message
            mutableFunctionOrder.postValue(functionOrder);
            return;
        }


        if (newOrder != -1) {//message received but QSO not yet complete
            // A deep/late/stashed pass may re-deliver a decode we already acted on
            // (e.g. the partner's opening grid replayed a cycle after we advanced to
            // RR73). Applying it would walk the QSO backwards and re-send a message
            // the partner has already answered. Evidence-only passes advance, never rewind.
            if (isStaleEvidence(evidenceOnly, functionOrder, newOrder)) {
                GeneralVariables.fileLog("QSO: ignore stale evidence order " + functionOrder
                        + " newOrder=" + newOrder
                        + " with " + (toCallsign != null ? toCallsign.callsign : "?"));
                return;
            }

            // originally newOrder == 1, but sometimes the other party sends a signal report directly, i.e. message 2
            if (newOrder == 1 || newOrder == 2) {// this is the first reply from the other party
                resetTargetReport();// reset the signal reports
                generateFun();
            }

            GeneralVariables.fileLog("QSO: advance order " + functionOrder + "->" + (newOrder + 1)
                    + " with " + (toCallsign != null ? toCallsign.callsign : "?"));
            functionOrder = newOrder + 1;// execute the next message in sequence
            mutableFunctions.postValue(snapshotForUi(functionList));
            mutableFunctionOrder.postValue(functionOrder);
            setCurrentFunctionOrder(functionOrder);// set current message
            return;
        }


        // at this point I am not yet in message 6 state; check if anyone is calling me
        // 2022-09-22 if someone is calling me or auto-follow is active, set up a new transmit message list
        if (!pendingUserCQ && checkCQMeOrFollowCQMessage(messages)) {
            return;
        }

        // Everything below reacts to the ABSENCE of a reply this cycle (queue
        // rotation while CQing, no-reply counting, give-up). Those decisions
        // belong to the fast pass alone; a deep pass finding nothing new is not
        // a second no-reply.
        if (evidenceOnly) {
            return;
        }

        // at this point, no reply messages were received
        // if I am in CQ state, newOrder must be -1
        if (functionOrder == 6) {// I am in CQ state
            if (pendingUserCQ) {
                pendingUserCQ = false;
            } else if (!dequeueNextCaller()) {
                checkCQMeOrFollowCQMessage(messages);
            }
            // CQ Watchdog: count a cycle toward cqNoReplyLimit only if we're
            // STILL idle-CQ after the caller-pickup attempts above -- either
            // one succeeding changed functionOrder away from 6, which is
            // real progress and must reset the counter, same as a direct
            // reply resets noReplyCount below. Same fairness exemption as
            // that counter: a weak-signal cycle isn't a real miss.
            if (functionOrder == 6) {
                if (!messages.get(0).isWeakSignal) {
                    GeneralVariables.cqNoReplyCount++;
                    GeneralVariables.fileLog(String.format("QSO: CQ no-reply %d/%d",
                            GeneralVariables.cqNoReplyCount, GeneralVariables.cqNoReplyLimit));
                    if (shouldGiveUpCq(GeneralVariables.cqNoReplyLimit, GeneralVariables.cqNoReplyCount)) {
                        GeneralVariables.fileLog("QSO: CQ Watchdog limit reached ("
                                + GeneralVariables.cqNoReplyCount + "/" + GeneralVariables.cqNoReplyLimit
                                + ") -> stop calling CQ");
                        setActivated(false);
                    }
                }
            } else {
                GeneralVariables.cqNoReplyCount = 0;
            }
            return;
        }


        // at this point, no reply; increment error count (weak signal detection does not count as no-reply)
        if (!messages.get(0).isWeakSignal) {
            GeneralVariables.noReplyCount++;
        }
        GeneralVariables.fileLog(String.format("QSO: no-reply %d (order=%d to=%s)",
                GeneralVariables.noReplyCount, functionOrder,
                toCallsign != null ? toCallsign.callsign : "?"));

        // Give up the current target and fall back to CQ / next caller when
        // the user-configured no-reply limit is hit (noReplyLimit > 0). When
        // the limit is "unlimited" (0), honour the user's choice — the TX
        // supervision timeout (launchSupervision) already acts as the ultimate
        // safety net. (Order 4/RR73 has its own cap in the completion check
        // above; order 5/73 already completes there.)
        // Orders 4 (RR73) and 5 (73) have dedicated completion caps in the
        // check above (noReplyLimit * 2 / RR73_GIVEUP_CYCLES); don't let the
        // generic limit fire first at a lower threshold.
        if (functionOrder < 4
                && shouldGiveUpTarget(GeneralVariables.noReplyLimit, GeneralVariables.noReplyCount)) {
            GeneralVariables.fileLog("QSO: give up calling " + toCallsign.callsign
                    + " (order=" + functionOrder + ", limit) -> CQ/next");
            // try queued callers first, then check watched messages, then fall back to CQ
            if (!dequeueNextCaller()) {
                if (!getNewTargetCallsign(messages)) {//check CQ messages in watch list; returns true if a new target is found
                    functionOrder = 6;
                    toCallsign.callsign = "CQ";
                }
            }
            generateFun();
            setCurrentFunctionOrder(functionOrder);// set current message
            mutableToCallsign.postValue(toCallsign);
            mutableFunctionOrder.postValue(functionOrder);

        }

    }

    // ==================== FT8 DXpedition Hound ====================

    /**
     * Begin DXpedition Hound operation: call the Fox high (1000-4000 Hz) and let
     * {@link #handleHoundCycle} auto-QSY and sequence the QSO. The caller sets
     * {@code GeneralVariables.houndMode = true} first.
     *
     * @param foxCall    the Fox's base callsign
     * @param callFreqHz initial Hound TX audio frequency (1000-4000 Hz)
     */
    public void startHound(String foxCall, float callFreqHz) {
        int i3 = GenerateFT8.checkI3ByCallsign(GeneralVariables.myCallsign);
        // Seed the Fox callsign's hashes. DXpedition combo messages carry the Fox
        // only as a 10-bit hash, so without this the combo renders "<...>" in the
        // UI and handleHoundCycle can't tell whose combo it is. (No-op for a
        // compound Fox whose combo hashes its full call while the user enters the
        // base call — handleHoundCycle degrades gracefully in that case.)
        Ft8Message.hashList.addHash(FT8Package.getHash22(foxCall), foxCall);
        Ft8Message.hashList.addHash(FT8Package.getHash12(foxCall), foxCall);
        Ft8Message.hashList.addHash(FT8Package.getHash10(foxCall), foxCall);
        // Fox transmits in the even/1st slot (sequential 0); setTransmit derives
        // our slot as (fox.sequential + 1) % 2 = 1 (odd), which is where Hounds
        // are required to transmit.
        resetTargetReport();
        setTransmit(new TransmitCallsign(i3, 0, foxCall, callFreqHz, 0, 0), 1, "");
        setBaseFrequency(callFreqHz);// call Fox at the chosen high frequency
        setActivated(true);
        GeneralVariables.fileLog("HOUND: start, fox=" + foxCall
                + " callFreq=" + Math.round(callFreqHz) + "Hz slot=" + sequential);
    }

    /**
     * DXpedition Hound per-cycle handler. Reacts to the Fox's reply to us:
     * <ul>
     *   <li>RR73 to me (combo where I'm the acknowledged call, or an explicit
     *       standard RR73 from Fox) -&gt; log + complete.</li>
     *   <li>Report/invite to me (combo where I'm the invited second call, or a
     *       standard "&lt;me&gt; &lt;fox&gt; -rpt") -&gt; QSY to the frequency Fox
     *       called me on and reply "&lt;fox&gt; &lt;me&gt; R-rpt".</li>
     *   <li>Otherwise keep calling at the current order (grid-call or R+rpt).</li>
     * </ul>
     */
    private void handleHoundCycle(ArrayList<Ft8Message> messages) {
        if (toCallsign == null || !toCallsign.haveTargetCallsign()) return;
        String fox = toCallsign.callsign;

        for (int i = messages.size() - 1; i >= 0; i--) {
            Ft8Message msg = messages.get(i);
            if (msg.getSequence() == sequential) continue;// our own slot
            if (msg.band != GeneralVariables.band) continue;

            boolean combo = (msg.i3 == 0 && msg.n3 == 1);// Fox DXpedition combo
            boolean toMe = GeneralVariables.checkIsMyCallsign(msg.getCallsignTo());

            // A combo names the Fox only by a 10-bit hash. If that hash resolves
            // to a known callsign that isn't our Fox, it belongs to a different
            // Fox's pileup — skip it so we don't QSY/log against the wrong station.
            if (combo && !comboFromOurFox(msg, fox)) continue;

            // 1) RR73 to me => QSO complete & logged. Combo: I'm the acknowledged
            //    (first) call. Standard: an explicit RR73 addressed to me by Fox.
            if ((combo && toMe)
                    || (msg.i3 == 1 && toMe
                        && checkCallsignIsCallTo(msg.getCallsignFrom(), fox)
                        && GeneralVariables.checkFun4(msg.extraInfo))) {
                GeneralVariables.fileLog("HOUND: RR73 from " + fox + " -> complete");
                houndComplete();
                return;
            }

            // 2) Fox reported / invited me => reply R+rpt at Fox's frequency.
            //    Combo: I'm the invited second call (dx_call_to2), report = msg.report.
            //    Standard: "<me> <fox> -rpt" or "<me> <fox> R-rpt".
            String invited = msg.dx_call_to2 == null ? ""
                    : msg.dx_call_to2.replace("<", "").replace(">", "");
            boolean invitedByCombo = combo && GeneralVariables.checkIsMyCallsign(invited);
            boolean reportStd = msg.i3 == 1 && toMe
                    && checkCallsignIsCallTo(msg.getCallsignFrom(), fox)
                    && (GeneralVariables.checkFun2(msg.extraInfo)
                        || GeneralVariables.checkFun3(msg.extraInfo));
            if (invitedByCombo || reportStd) {
                int rpt = invitedByCombo ? msg.report : getReportFromExtraInfo(msg.extraInfo);
                if (rpt != -100) {
                    receivedReport = rpt;
                    receiveTargetReport = rpt;
                }
                toCallsign.snr = msg.hasSnr() ? msg.snr : 0;// Fox's SNR as I hear it -> goes in my R+rpt
                setBaseFrequency(msg.freq_hz);// auto-QSY to where Fox called me
                functionOrder = 3;// "<fox> <me> R-rpt"
                generateFun();
                setCurrentFunctionOrder(functionOrder);
                mutableFunctionOrder.postValue(functionOrder);
                GeneralVariables.fileLog(String.format(
                        "HOUND: report from %s rpt=%d -> QSY %.0fHz, send R%s",
                        fox, rpt, msg.freq_hz, toCallsign.getSnr()));
                return;
            }
        }
        // Nothing relevant this cycle: keep calling at the current order.
    }

    /** Hound QSO complete: log it, fire the celebration, and stop transmitting. */
    private void houndComplete() {
        if (toCallsign == null) return;
        doComplete();// saves the QSL record + posts mutableQsoCompletedAt
        setActivated(false);// worked the Fox; stop calling
        GeneralVariables.fileLog("HOUND: QSO logged with " + toCallsign.callsign);
    }

    /**
     * Whether a DXpedition combo can be attributed to our Fox. The combo names
     * the Fox only by a 10-bit hash; if that hash resolves to a known callsign
     * that doesn't match our Fox (base or compound), it's a different Fox's combo.
     * Returns true when the hash is unknown/unresolved, so we never reject a valid
     * QSO just because the Fox's (possibly compound) call hasn't been hashed yet.
     */
    private boolean comboFromOurFox(Ft8Message msg, String fox) {
        String resolved = Ft8Message.hashList
                .getCallsign(new long[]{msg.callFromHash10})
                .replace("<", "").replace(">", "");
        if (resolved.isEmpty() || resolved.equals("...")) return true;// unknown -> allow
        return resolved.equals(fox) || resolved.contains(fox) || fox.contains(resolved);
    }

    // ==================== End FT8 DXpedition Hound ====================

    /**
     * Whether we're allowed to auto-call a station that's calling CQ, given the auto-call
     * settings. Hunt ({@code autoFollowCQ}) answers any CQ; with Hunt off, auto-call-follow
     * answers only CQs from {@code isFollowed} callsigns; with both off we never auto-call.
     * Shared rule so the give-up fallback ({@link #getNewTargetCallsign}) and the live
     * auto-answer scan ({@link #checkCQMeOrFollowCQMessage}) agree on who we'll call.
     */
    static boolean mayAutoCall(boolean autoFollowCQ, boolean autoCallFollow, boolean isFollowed) {
        if (autoFollowCQ) return true;
        return autoCallFollow && isFollowed;
    }

    /**
     * Whether this decode invites an auto-call: a CQ always does, and with
     * {@code treat73AsCQ} on so does a station sending 73 or RR73 to someone else — its
     * QSO is ending, so it can be called right away instead of after its next CQ.
     *
     * <p>Only standard and nonstandard-call frames (i3 1, 2, 4) count as a sign-off: free
     * text that happens to end in 73 has no reliable sender, and a DXpedition combo's
     * "RR73" means the Fox is already working the next Hound. RRR is not a sign-off
     * either; the sender still expects a 73. A 73 sent by or to us is the end of our own
     * QSO, never a new target, and an unresolved hash gives us no callsign to call.
     */
    public static boolean invitesAutoCall(Ft8Message msg, boolean treat73AsCQ) {
        if (msg.checkIsCQ()) return true;
        if (!treat73AsCQ || msg.extraInfo == null) return false;
        if (msg.i3 != 1 && msg.i3 != 2 && msg.i3 != 4) return false;
        String extra = msg.extraInfo.trim();
        if (!extra.equals("73") && !extra.equals("RR73")) return false;
        String from = msg.getCallsignFrom();
        return !from.isEmpty() && !from.contains("...")
                && !GeneralVariables.checkIsMyCallsign(from)
                && !GeneralVariables.checkIsMyCallsign(msg.getCallsignTo());
    }

    /**
     * Whether the POTA-only Hunt filter excludes this CQ. When the operator has the
     * "CQ POTA" decode filter active ({@code huntPotaOnly} mirrors it), Hunt must skip
     * any CQ that isn't a POTA CQ so it never auto-calls a general (non-POTA) station.
     * Shared by both auto-call scans so they agree on who's eligible. Issue #333.
     */
    static boolean huntFilterExcludes(boolean huntPotaOnly, boolean isPotaCq) {
        return huntPotaOnly && !isPotaCq;
    }

    /**
     * Check watch list for active CQ messages that are not my current target callsign.
     *
     * @param messages watched message list
     * @return true if new target found, false otherwise
     */
    public boolean getNewTargetCallsign(ArrayList<Ft8Message> messages) {
        if (toCallsign == null) return false;
        // Only auto-pick a fresh CQ target when an auto-call mode is on. With Hunt
        // (autoFollowCQ) and auto-call-follow both off, a manually-started QSO that gets no
        // reply must fall back to idle/CQ — it must NOT start answering some other station's
        // CQ. (This is the give-up fallback after the no-reply limit; it previously chased
        // any CQ regardless of the Hunt toggle.)
        if (!GeneralVariables.autoFollowCQ && !GeneralVariables.autoCallFollow) {
            return false;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            Ft8Message ft8Message = messages.get(i);
            if (ft8Message.band != GeneralVariables.band) {//ignore messages not on the same band
                continue;
            }
            // not CQ (nor a sign-off we treat as one), ignore
            if (!invitesAutoCall(ft8Message, GeneralVariables.treat73AsCQ)) {
                continue;
            }
            // POTA-only Hunt ("CQ POTA" filter): the give-up fallback must also skip
            // non-POTA CQs so it never re-targets a general station (issue #333).
            // Guard on the flag first so isPotaTarget()'s spot/map lookup only runs when active.
            if (GeneralVariables.huntPotaOnly
                    && huntFilterExcludes(GeneralVariables.huntPotaOnly,
                    radio.ks3ckc.ft8af.pota.PotaCqClassifier.isPotaTarget(ft8Message))) {
                continue;
            }
            // With Hunt off but auto-call-follow on, only auto-call *followed* callsigns —
            // mirror checkCQMeOrFollowCQMessage so the two paths agree on who we'll call.
            if (!mayAutoCall(GeneralVariables.autoFollowCQ, GeneralVariables.autoCallFollow,
                    GeneralVariables.callsignInFollow(ft8Message.getCallsignFrom()))) {
                continue;
            }
            // not the current target callsign, and no previous successful QSO
            if ((!ft8Message.getCallsignFrom().equals(toCallsign.callsign)
                    && (!GeneralVariables.checkQSLCallsign(ft8Message.getCallsignFrom())))) //no previous successful QSO
            {
                functionOrder = 1;
                toCallsign.callsign = ft8Message.getCallsignFrom();
                return true;
            }


        }
        return false;
    }

    /**
     * Get the target callsign string for UI display.
     * @return callsign string or null if no target
     */
    public String getToCallsignString() {
        return toCallsign != null ? toCallsign.callsign : null;
    }

    /**
     * The signal report recorded as sent to the current target (set when a
     * "-NN" / "R-NN" message is built), or -100 when none has gone out yet.
     * Raw value: SNR_UNKNOWN is left as-is. For UI display see sentReportOrNull.
     */
    public int getSentTargetReport() {
        return sentTargetReport;
    }

    public boolean isSynFrequency() {
        return GeneralVariables.synFrequency;
    }


    public boolean isActivated() {
        return activated;
    }

    public void setActivated(boolean activated) {
        // Block activation if SWR lockout is active
        if (activated && meterProtectionController != null
                && meterProtectionController.isSwrLocked()) {
            ToastMessage.show(GeneralVariables.getStringFromResource(R.string.swr_lockout_toast));
            return;
        }
        if (activated) {
            // Tune and FT8 TX are mutually exclusive (issue #408): arming the
            // sequencer ends a running tune so the scheduled TX can key cleanly.
            tuneController.requestStop(TuneController.STOP_TX);
        }
        this.activated = activated;
        if (!this.activated) {//force stop transmitting
            setTransmitting(false);
            clearCallerQueue();
            singleQsoMode = false;
            // Reset retry counters so a fresh run to the same callsign
            // doesn't inherit a stale noReplyCount from the previous session.
            GeneralVariables.noReplyCount = 0;
            GeneralVariables.cqNoReplyCount = 0;
            finalAckSends = 0;
            cappedCallsign = "";
            lastNoReplyTarget = "";
        }
        mutableIsActivated.postValue(activated);
    }

    public boolean isTransmitting() {
        return isTransmitting;
    }

    /**
     * Whether {@code myCallsign} is a callsign transmit can start with — the guard
     * {@link #setTransmitting} and {@link #transmitNow} apply before keying. Extracted
     * as a pure predicate so the free-text one-shot arming check (issue #401) provably
     * matches the check that would otherwise silently block the transmission.
     */
    static boolean isCallsignReadyToTransmit(String myCallsign) {
        return myCallsign != null && myCallsign.length() >= 3;
    }

    public void setTransmitting(boolean transmitting) {
        if (!isCallsignReadyToTransmit(GeneralVariables.myCallsign) && transmitting) {
            ToastMessage.show(GeneralVariables.getStringFromResource(R.string.callsign_error));
            // A refused TX start never reaches afterPlayAudio(), whose
            // shouldStopAfterOneShot() is what normally clears an armed free-text
            // one-shot — so disarm it here or the stale free text leaks into the
            // next standard/CQ over (issue #401).
            if (freeTextOneShot) {
                freeTextOneShot = false;
                transmitFreeText = false;
            }
            return;
        }

        if (!transmitting) {//stop transmitting
            // Abort any in-progress USB-audio write so TX audio stops immediately.
            // The native/fallback writers run on the transmit worker thread and
            // would otherwise drain the full ~12.6s message; this signals them to
            // bail out. When the writer returns, playViaUsbAudio's afterPlayAudio()
            // drops PTT. No-op when not transmitting over USB audio.
            UsbAudioNative.cancelWrite();

            // Abort the chunked MODE_STREAM AudioTrack playback. We must NOT release
            // the track here: the transmit worker thread may be blocked in a
            // WRITE_BLOCKING call, and releasing it underneath would race/crash.
            // Instead flip the cancel flag (the write loop checks it each chunk) and
            // pause()+flush() for immediate silence. flush() also discards the queued
            // buffer so a blocked write returns at once instead of deadlocking on a
            // full, paused buffer. The worker then breaks out and its afterPlayAudio()
            // does the actual stop()/release() + PTT drop.
            txAudioCancelled = true;
            AudioTrack t = audioTrack;
            if (t != null) {
                try {
                    if (t.getState() != AudioTrack.STATE_UNINITIALIZED
                            && t.getPlayState() != AudioTrack.PLAYSTATE_STOPPED) {
                        t.pause();
                        t.flush();
                    }
                } catch (IllegalStateException ignored) {
                    // Worker already released the track between our read and here.
                }
            }
            // Clear the "currently transmitting" message on TX end. It's only shown while
            // transmitting (banner), and clearing it means the next transmission's rising
            // edge starts from empty rather than the previous over's text — so the mini-log
            // logs each transmission's REAL message instead of, on a new-and-different over,
            // the stale prior one. (mutableTransmittingMessage is posted fresh at TX start.)
            mutableTransmittingMessage.postValue("");
        }

        if (transmitting) {
            // Tune must yield to a real transmission (issue #408).
            tuneController.requestStop(TuneController.STOP_TX);
        }
        mutableIsTransmitting.postValue(transmitting);
        isTransmitting = transmitting;
    }

    /**
     * Reset transmit sequence to 6; the timing sequence will also change.
     */
    //@RequiresApi(api = Build.VERSION_CODES.N)
    public void restTransmitting() {
        if (!isCallsignReadyToTransmit(GeneralVariables.myCallsign)) {
            return;
        }
        clearCallerQueue();
        //must determine my callsign type to set i3n3 !!!
        int i3 = GenerateFT8.checkI3ByCallsign(GeneralVariables.myCallsign);
        setTransmit(new TransmitCallsign(i3, 0, "CQ", UtcTimer.getNowSequential())
                , 6, "");

    }

    /**
     * Reset the signal report records for the other party to -100.
     */
    public void resetTargetReport() {
        receiveTargetReport = -100;
        sentTargetReport = -100;
    }

    /**
     * Reset transmit sequence to 6 without changing the timing sequence.
     */
    //@RequiresApi(api = Build.VERSION_CODES.N)
    public void resetToCQ() {
        resetTargetReport();
        // A fresh CQ run (the operator's own Call CQ press, or returning to
        // CQ after a completed/given-up QSO) starts the CQ Watchdog's count
        // over, same as starting a new target resets noReplyCount.
        GeneralVariables.cqNoReplyCount = 0;
        if (toCallsign == null) {
            //must determine my callsign type to set i3n3 !!!
            int i3 = GenerateFT8.checkI3ByCallsign(GeneralVariables.myCallsign);
            // Use the operator's chosen slot (sequential) instead of
            // getNowSequential(), which can flip the slot based on the
            // current time — breaking the method's contract of resetting
            // to CQ without changing the timing sequence.
            setTransmit(new TransmitCallsign(i3, 0, "CQ", sequential)
                    , 6, "");
        } else {
            functionOrder = 6;
            toCallsign.callsign = "CQ";
            mutableToCallsign.postValue(toCallsign);// set the call target
            generateFun();
        }
    }

    /**
     * Called when the user explicitly presses CQ. Clears the caller queue and
     * sets a flag so that the first decode cycle after pressing CQ will not
     * auto-follow or dequeue — the CQ message transmits cleanly first.
     */
    public void userResetToCQ() {
        // Pick a clear TX offset BEFORE the CQ baseline is generated so the very
        // first CQ already transmits in the gap (issue #418). No-op unless the
        // auto-clear setting is on and the history says the current spot is taken.
        maybeSelectClearCqOffset();
        resetToCQ();
        clearCallerQueue();
        pendingUserCQ = true;
        // A user-initiated CQ run is not a single tapped QSO: it should keep
        // calling CQ after each contact, so clear the one-shot flag.
        singleQsoMode = false;
    }

    // =========================================================================
    // Clear-CQ-slot selection (issue #418). The scoring/occupancy logic lives
    // in ClearFrequencyFinder (pure, unit-tested); this is the wiring: decode
    // deliveries feed the history, CQ start consults it, and a mid-CQ re-check
    // relocates (hold-down-paced) when the chosen spot becomes occupied.
    // See docs/clear-cq-slot-selection.md for the design note.
    // =========================================================================

    /**
     * Feed one decode delivery's kept messages into the occupancy history and,
     * when a CQ run is idling on an offset that has become occupied, relocate
     * it (at most once per hold-down window). Called from afterDecode for every
     * pass — deep passes see signals the fast pass missed.
     */
    public void recordBandActivity(ArrayList<Ft8Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        long slotMillis = GeneralVariables.currentMode().slotMillis;
        long newestUtc = Long.MIN_VALUE;
        for (Ft8Message m : messages) {
            clearFrequencyFinder.record(m.freq_hz, m.utcTime, slotMillis);
            if (m.checkIsCQ()) lastCqTargets.put(m.getCallsignFrom(), m.callsignTo);
            if (m.utcTime > newestUtc) {
                newestUtc = m.utcTime;
            }
        }
        if (shouldAutoPickCqOffset(GeneralVariables.autoClearTxFreq, activated,
                isTransmitting, functionOrder, toCallsign)
                && clearFrequencyFinder.shouldRelocate(
                        GeneralVariables.getBaseFrequency(), newestUtc)) {
            Float pick = pickClearCqOffset();
            if (pick != null) {
                applyClearCqOffset(pick, newestUtc, "occupied");
            }
        }
    }

    /** Band or mode changed: the accumulated occupancy belongs to another band. */
    public void clearBandActivity() {
        clearFrequencyFinder.clear();
        lastCqTargets.clear();
    }

    /** Last CQ heard from each station on this band, e.g. W9XYZ -> "CQ EU" (LRU-bounded). */
    private final Map<String, String> lastCqTargets = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > 1000;
                }
            });

    /**
     * Who the sender is calling: the CQ itself, or for a 73/RR73 the last CQ heard from
     * that station, so signing off with a European doesn't turn its "CQ EU" into an open
     * call. Null (answerable) when we never heard it CQ.
     */
    private String cqTargetOf(Ft8Message msg) {
        return msg.checkIsCQ() ? msg.callsignTo : lastCqTargets.get(msg.getCallsignFrom());
    }

    /**
     * Gate for the mid-CQ relocation: only while the auto-clear setting is on
     * and the sequencer is idling at the CQ baseline (order 6, no station
     * locked) between transmissions — a live QSO must never QSY. Pure
     * predicate so it can be unit-tested without the Android runtime.
     */
    static boolean shouldAutoPickCqOffset(boolean enabled, boolean activated,
                                          boolean transmitting, int functionOrder,
                                          TransmitCallsign toCallsign) {
        if (!enabled || !activated || transmitting) {
            return false;
        }
        if (functionOrder != 6) {
            return false;
        }
        // "no target" == null or the CQ placeholder (same convention as
        // isHuntListeningIdle / TransmitCallsign.haveTargetCallsign).
        return toCallsign == null || !toCallsign.haveTargetCallsign();
    }

    /** CQ-start hook: apply a clear-slot pick when the feature is enabled. */
    private void maybeSelectClearCqOffset() {
        if (!GeneralVariables.autoClearTxFreq) {
            return;
        }
        Float pick = pickClearCqOffset();
        if (pick != null) {
            applyClearCqOffset(pick, UtcTimer.getSystemTime(), "cq-start");
        }
    }

    /** Ask the finder for a clear offset at or above the operator's floor (#938). */
    private Float pickClearCqOffset() {
        clearFrequencyFinder.setMinOffsetHz(GeneralVariables.autoClearTxMinFreq);
        return clearFrequencyFinder.selectClearOffset(GeneralVariables.getBaseFrequency());
    }

    private void applyClearCqOffset(float offsetHz, long utcMs, String reason) {
        float from = GeneralVariables.getBaseFrequency();
        setBaseFrequency(offsetHz);
        clearFrequencyFinder.noteMoved(utcMs);
        GeneralVariables.fileLog(String.format(
                "CLEARFREQ: %s moved TX offset %.0f -> %.0f Hz (history=%d)",
                reason, from, offsetHz, clearFrequencyFinder.observationCount()));
        ToastMessage.show(String.format(
                GeneralVariables.getStringFromResource(R.string.cq_offset_moved),
                Math.round(offsetHz)));
    }

    /**
     * Arm the sequencer for Hunt: enter the CQ baseline and clear the caller queue, but do
     * NOT set {@code pendingUserCQ}. Unlike {@link #userResetToCQ()} (a user-initiated CQ,
     * which deliberately skips one cycle so the CQ transmits cleanly first), Hunt should be
     * able to lock onto and answer a CQ on the very next decode cycle, so it must not
     * suppress the first {@code checkCQMeOrFollowCQMessage} pass.
     */
    public void armForHunt() {
        resetToCQ();
        clearCallerQueue();
    }

    /**
     * Force-log the current QSO and move on.
     * Called when the user taps "LOG" to skip waiting for a 73 reply.
     *
     * @param nextCallsign if non-null, dequeue and start this specific caller
     *                     instead of the head of the queue.
     */
    public void forceLogAndMoveOn(String nextCallsign) {
        // Only log and celebrate if the QSO progressed enough (at least one
        // report exchanged, i.e. order >= 3). Skipping to the next caller at
        // order 1 or 2 means no real QSO took place — logging it would show a
        // bogus contact and the celebration animation would be misleading.
        if (shouldForceLog(functionOrder)) {
            updateQSlRecordList(4, toCallsign);
        }

        // Mirror the normal QSO-completion path from parseMessageToFunction
        resetToCQ();

        if (GeneralVariables.autoCQAfterQSO) {
            GeneralVariables.resetLaunchSupervision();
        }

        boolean continued = (nextCallsign != null)
                ? dequeueSpecificCaller(nextCallsign)
                : dequeueNextCaller();

        // Same single-shot rule as the normal completion path: a tapped QSO that
        // the user force-logs should stop afterwards unless Hunt or Auto-CQ is on
        // or a caller was queued. (Force-log never auto-follows a CQ, so Hunt
        // keeps us active to pick up on a later cycle rather than chasing now.)
        if (shouldStopAfterQso(continued, GeneralVariables.autoCQAfterQSO,
                GeneralVariables.autoFollowCQ, singleQsoMode)) {
            GeneralVariables.fileLog("QSO: force-logged single tapped QSO, Hunt & Auto-CQ off -> stop TX");
            setActivated(false);
        }

        setCurrentFunctionOrder(functionOrder);
        mutableFunctionOrder.postValue(functionOrder);
    }

    /** Convenience overload: log and move on to the head of the queue. */
    public void forceLogAndMoveOn() {
        forceLogAndMoveOn(null);
    }

    /**
     * Whether the no-reply counter should be reset when generating the transmit
     * command list. Only resets when the target callsign has actually changed.
     *
     * <p>Package-visible for testing.
     */
    static boolean shouldResetNoReplyCount(String currentTarget, String lastTarget) {
        if (currentTarget == null) return lastTarget != null;
        return !currentTarget.equals(lastTarget);
    }

    /**
     * Whether to give up calling the current target based on the retry limit.
     * When the user selects "unlimited" (noReplyLimit == 0), we never give up
     * via this check — the TX supervision timeout is the ultimate safety net.
     *
     * <p>Package-visible for testing.
     */
    static boolean shouldGiveUpTarget(int noReplyLimit, int noReplyCount) {
        return noReplyLimit > 0 && noReplyCount >= noReplyLimit;
    }

    /**
     * CQ Watchdog: whether to stop calling CQ based on cqNoReplyLimit. Same
     * "0 == unlimited" convention as {@link #shouldGiveUpTarget}, so an
     * unattended/"robot" CQ operation is unaffected unless the operator
     * explicitly opts into a cap. Deliberately a separate limit/counter from
     * {@code noReplyLimit}/{@code noReplyCount} above -- those only ever
     * apply once a target is picked; a bare CQ with nobody answering has no
     * give-up concept of its own otherwise (confirmed: functionOrder == 6
     * returns early, above, before any of the noReplyCount logic below it
     * runs). Also distinct from the time-based {@code launchSupervision}
     * ("TX Watchdog" in Settings): this is a count of unanswered CQ cycles,
     * not elapsed minutes.
     *
     * <p>Package-visible for testing.
     */
    static boolean shouldGiveUpCq(int cqNoReplyLimit, int cqNoReplyCount) {
        return cqNoReplyLimit > 0 && cqNoReplyCount >= cqNoReplyLimit;
    }

    /**
     * Whether the current cycle completes the QSO (reset to CQ / next caller).
     *
     * <p>The first two arms are positive evidence — the partner sent 73, or (at
     * RR73) started calling someone else — and apply to every pass. The
     * remaining arms conclude the QSO from the partner's <em>silence</em>
     * (order 5 with no reply, RR73 no-reply caps); those are fast-pass-only
     * decisions, so they are suppressed when {@code evidenceOnly} is set: a
     * deep pass that merely failed to find anything new must not complete a
     * QSO.
     *
     * <p>Package-visible for testing.
     *
     * @param evidenceOnly        this is a deep/late-pass parse (positive evidence only)
     * @param functionOrder       my current message order (1-6)
     * @param newOrder            order of the partner's message this pass, -1 if none
     * @param noReplyCount        consecutive cycles without a reply
     * @param noReplyLimit        user no-reply limit (0 = unlimited)
     * @param targetCallingOthers at RR73 and the partner is calling someone else
     */
    static boolean shouldCompleteQso(boolean evidenceOnly, int functionOrder, int newOrder,
                                     int noReplyCount, int noReplyLimit,
                                     boolean targetCallingOthers) {
        if (newOrder == 5) return true;// target replied 73 to me
        if (targetCallingOthers) return true;// RR73 deadlock: target moved on
        if (evidenceOnly) return false;// absence-of-evidence arms below are fast-pass-only
        return (functionOrder == 5 && newOrder == -1)// I am at 73 and no reply
                || (functionOrder == 4 && (noReplyCount > noReplyLimit * 2)
                && (noReplyLimit > 0))// I am at RR73, no-reply threshold reached, limit enabled
                || (functionOrder == 4 && (noReplyCount > RR73_GIVEUP_CYCLES)
                && (noReplyLimit == 0));// no-reply "ignore" at RR73: QSO already logged, don't hold the run frequency for minutes
    }

    /**
     * Whether the user's "Max 73 Sends" cap ends the QSO this cycle. The cap
     * counts actual RR73/73 (order 4/5) transmissions — unlike the no-reply
     * caps in {@link #shouldCompleteQso}, it therefore also bounds the loops
     * where the partner keeps transmitting (re-sent R+report, repeated RR73)
     * and {@code noReplyCount} keeps getting reset. 0 == Auto: cap disabled,
     * classic no-reply-based behavior only. Deterministic own-send evidence,
     * so it applies to fast and deep passes alike.
     *
     * <p>Package-visible for testing.
     *
     * @param max73Sends    user cap on RR73/73 transmissions (0 = Auto/off)
     * @param finalAckSends RR73/73 transmissions so far for the current target
     * @param functionOrder my current message order (1-6)
     */
    static boolean hasReachedMax73Sends(int max73Sends, int finalAckSends, int functionOrder) {
        return max73Sends > 0
                && (functionOrder == 4 || functionOrder == 5)
                && finalAckSends >= max73Sends;
    }

    /**
     * Whether a message is a continuation (R+report / RR73, order 3-4) of the
     * QSO the Max 73 Sends cap just ended, and must therefore be ignored by the
     * caller-pickup scans instead of restarting the capped loop. Only orders 3
     * and 4 are gated: a fresh CQ from the capped station (order 6) is a new QSO
     * attempt and must still be answered, and an exact "73" (order 5) is a QSO
     * end already filtered by the scans — so neither is treated as a
     * continuation here.
     *
     * <p>Package-visible for testing.
     *
     * @param cappedCallsign station the cap ended a QSO with ("" = none)
     * @param fromCallsign   sender of the candidate message
     * @param msgOrder       the message's sequence order (GeneralVariables.checkFunOrder)
     */
    static boolean isCappedContinuation(String cappedCallsign, String fromCallsign, int msgOrder) {
        return cappedCallsign != null && !cappedCallsign.isEmpty()
                && cappedCallsign.equals(fromCallsign)
                && (msgOrder == 3 || msgOrder == 4);
    }

    /**
     * Whether a deep/late-pass decode describes a QSO state we have already moved
     * past, and must therefore be ignored.
     *
     * <p>Deep, subtraction and stashed passes re-deliver decodes out of order: a
     * pass finishing during our transmission is replayed after key-up, by which
     * time the fast pass may already have advanced the QSO on newer evidence. The
     * partner's opening grid (order 1) replayed after we reached RR73 (order 4)
     * would otherwise set us back to order 2 and re-send a signal report the
     * partner already answered — the sequencer walking backwards mid-QSO.
     *
     * <p>Only evidence-only passes are gated. The fast pass observes the current
     * cycle and its verdict is authoritative even when it lowers the order (the
     * partner really did fall back a step). Order 6 is the CQ baseline rather
     * than the top of the ladder, so a QSO starting from CQ is never "stale".
     *
     * <p>Package-visible for testing.
     *
     * @param evidenceOnly  this is a deep/late/stashed parse (positive evidence only)
     * @param functionOrder my current message order (1-6)
     * @param newOrder      order of the partner's message this pass (never -1 here)
     * @return true when the pass would move the QSO backwards and should be dropped
     */
    static boolean isStaleEvidence(boolean evidenceOnly, int functionOrder, int newOrder) {
        if (!evidenceOnly) return false;// fast pass is authoritative for its own cycle
        if (functionOrder == 6) return false;// CQ baseline: any reply legitimately starts a QSO
        return newOrder + 1 < functionOrder;// would rewind the sequence
    }

    /**
     * Whether a force-log should actually save the QSO record and trigger the
     * celebration. A QSO that never progressed past order 2 (no report
     * exchanged) is not a real contact.
     *
     * <p>Package-visible for testing.
     */
    static boolean shouldForceLog(int functionOrder) {
        // Orders 3-5 indicate a real QSO in progress (report exchanged).
        // Order 6 is the CQ baseline (idle) — not a real contact.
        return functionOrder >= 3 && functionOrder != 6;
    }

    /**
     * Whether a just-finished over should be logged as a completed QSO from the TX
     * worker. True only when the over was actually transmitted (not a failed
     * waveform generation or a skipped send), was not a free-text macro (free text
     * never completes a QSO even if the sequencer is parked at order 4/5), and the
     * sequencer is at our RR73/RRR (order 4) or 73 (order 5) step.
     *
     * <p>Package-visible for testing.
     */
    static boolean shouldLogCompletedQso(boolean transmitted, boolean freeText, int functionOrder) {
        return transmitted && !freeText && (functionOrder == 4 || functionOrder == 5);
    }

    // ==================== Caller Queue Methods ====================

    /**
     * Add a caller to the queue. Deduplicates by callsign (updates SNR/freq if already present).
     * Skips callers that are excluded, already QSL'd, or our own callsign.
     */
    public void enqueueCaller(Ft8Message msg) {
        String callsign = msg.getCallsignFrom();
        if (callsign == null || callsign.isEmpty()) return;
        if (GeneralVariables.checkIsMyCallsign(callsign)) return;
        if (GeneralVariables.checkIsExcludeCallsign(callsign)) return;
        if (GeneralVariables.checkQSLCallsign(callsign)) return;
        if (isCappedContinuation(cappedCallsign, callsign,
                GeneralVariables.checkFunOrder(msg))) return;// Max 73 Sends: don't queue the capped loop

        synchronized (callerQueue) {
            // Update existing entry if callsign already queued
            for (int i = 0; i < callerQueue.size(); i++) {
                if (callerQueue.get(i).callsign.equals(callsign)) {
                    QueuedCaller existing = callerQueue.get(i);
                    // They called again: refresh SNR and the given-up clock. Only
                    // publish a snapshot when something the UI or the pick policy
                    // can see actually changed — refreshCallerQueue() runs this for
                    // every pass, and a deep pass re-delivering the same decode
                    // would otherwise post an identical list each time.
                    if (existing.refresh(msg.hasSnr() ? msg.snr : 0, msg.utcTime)) {
                        mutableCallerQueue.postValue(new ArrayList<>(callerQueue));
                    }
                    return;
                }
            }
            // Add new entry if not at capacity
            if (callerQueue.size() < MAX_QUEUE_SIZE) {
                callerQueue.add(new QueuedCaller(
                        callsign, msg.freq_hz, msg.getSequence(), msg.hasSnr() ? msg.snr : 0,
                        msg.i3, msg.n3, msg.extraInfo, msg.utcTime));
                mutableCallerQueue.postValue(new ArrayList<>(callerQueue));
                GeneralVariables.fileLog("QSO: enqueue caller " + callsign
                        + " (queue size " + callerQueue.size() + ")");
            }
        }
    }

    /**
     * Keep the caller queue in step with the stations actually calling us this
     * pass: every decode addressed to me from someone other than the current
     * partner is enqueued (or, if already queued, has its last-heard slot
     * refreshed), and anyone who has stopped calling is pruned.
     *
     * <p>Before this, callers were only enqueued on cycles where the partner went
     * silent (the scan lived behind the "no reply" branch), so a smooth QSO never
     * recorded who was waiting, and nothing ever removed a caller who had given
     * up. Runs on every pass — fast and evidence-only alike, since deep passes
     * find callers the fast pass missed — while a QSO is in progress. In the CQ
     * baseline direct callers are answered on the spot instead.
     *
     * @param messages this pass's decodes
     */
    private void refreshCallerQueue(ArrayList<Ft8Message> messages) {
        if (functionOrder == 6 || toCallsign == null || !toCallsign.haveTargetCallsign()) {
            pruneGivenUpCallers();
            return;
        }
        for (Ft8Message msg : messages) {
            if (isExcludeMessage(msg)) continue;// own slot / other band / excluded prefix
            if (!GeneralVariables.checkIsMyCallsign(msg.getCallsignTo())) continue;
            if (GeneralVariables.checkFun5(msg.extraInfo)) continue;// a 73 is not a call
            if (checkCallsignIsCallTo(msg.getCallsignFrom(), toCallsign.callsign)) continue;// the partner
            enqueueCaller(msg);
        }
        pruneGivenUpCallers();
    }

    /**
     * Drop queued callers that have not called us within the last full cycle —
     * they have given up, and calling them wastes overs while a live caller waits
     * (see {@link CallerQueueOrdering#hasGivenUp}). Publishes the queue when it
     * changes so the QSO panel's chips track who is actually still calling.
     */
    private void pruneGivenUpCallers() {
        synchronized (callerQueue) {
            List<QueuedCaller> gone = CallerQueueOrdering.pruneGivenUp(callerQueue,
                    UtcTimer.getSystemTime(), GeneralVariables.currentMode().slotMillis);
            if (!gone.isEmpty()) {
                StringBuilder names = new StringBuilder();
                for (QueuedCaller c : gone) {
                    if (names.length() > 0) names.append(", ");
                    names.append(c.callsign);
                }
                GeneralVariables.fileLog("QSO: dropped queued caller(s) no longer calling: "
                        + names + " (" + callerQueue.size() + " left in queue)");
                mutableCallerQueue.postValue(new ArrayList<>(callerQueue));
            }
        }
    }

    /** Package-visible for tests: a snapshot of the callsigns currently queued. */
    ArrayList<String> queuedCallsigns() {
        ArrayList<String> out = new ArrayList<>();
        synchronized (callerQueue) {
            for (QueuedCaller c : callerQueue) out.add(c.callsign);
        }
        return out;
    }

    /**
     * Dequeue the next caller and start a QSO with them via setTransmit().
     * Callers who have stopped calling are pruned first, then stale/excluded ones
     * skipped. Returns true if a caller was started; false when nobody fresh is
     * waiting — the caller falls back to CQ (or a direct caller this cycle).
     */
    public boolean dequeueNextCaller() {
        pruneGivenUpCallers();
        synchronized (callerQueue) {
            while (!callerQueue.isEmpty()) {
                // Pileup pick order: FIFO by default, or the strongest waiting
                // caller when the operator has turned that on (issue #333 sibling).
                int idx = CallerQueueOrdering.pickNextIndex(
                        callerQueue, GeneralVariables.pileupStrongestFirst);
                if (idx < 0) break;
                QueuedCaller caller = callerQueue.remove(idx);
                mutableCallerQueue.postValue(new ArrayList<>(callerQueue));

                // Skip if caller is now excluded or already worked
                if (GeneralVariables.checkIsExcludeCallsign(caller.callsign)) continue;
                if (GeneralVariables.checkQSLCallsign(caller.callsign)) continue;

                // Start QSO with this caller
                GeneralVariables.fileLog("QSO: dequeue caller " + caller.callsign
                        + " (" + callerQueue.size() + " left in queue)");
                resetTargetReport();
                setTransmit(new TransmitCallsign(caller.i3, caller.n3, caller.callsign,
                                caller.frequency, caller.sequential, caller.snr),
                        GeneralVariables.checkFunOrderByExtraInfo(caller.extraInfo) + 1,
                        caller.extraInfo);
                return true;
            }
        }
        return false;
    }

    /**
     * Remove a specific caller from the queue by callsign and start a QSO with them.
     * Returns true if the caller was found and started.
     */
    public boolean dequeueSpecificCaller(String callsign) {
        if (callsign == null || callsign.isEmpty()) return false;
        synchronized (callerQueue) {
            for (int i = 0; i < callerQueue.size(); i++) {
                if (callerQueue.get(i).callsign.equals(callsign)) {
                    QueuedCaller caller = callerQueue.remove(i);
                    mutableCallerQueue.postValue(new ArrayList<>(callerQueue));

                    resetTargetReport();
                    setTransmit(new TransmitCallsign(caller.i3, caller.n3, caller.callsign,
                                    caller.frequency, caller.sequential, caller.snr),
                            GeneralVariables.checkFunOrderByExtraInfo(caller.extraInfo) + 1,
                            caller.extraInfo);
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Clear the entire caller queue.
     */
    public void clearCallerQueue() {
        synchronized (callerQueue) {
            callerQueue.clear();
            mutableCallerQueue.postValue(new ArrayList<>(callerQueue));
        }
    }

    // ==================== End Caller Queue Methods ====================

    /**
     * Set transmit time delay; this delay also provides decoding time for the previous cycle.
     *
     * @param sec milliseconds
     */
    public void setTimer_sec(int sec) {
        utcTimer.setTime_sec(sec);
    }

    public boolean isTransmitFreeText() {
        return transmitFreeText;
    }

    public void setFreeText(String freeText) {
        this.freeText = freeText;
    }

    public void setTransmitFreeText(boolean transmitFreeText) {
        this.transmitFreeText = transmitFreeText;
        if (transmitFreeText) {
            ToastMessage.show(GeneralVariables.getStringFromResource(R.string.trans_free_text_mode));
        } else {
            ToastMessage.show((GeneralVariables.getStringFromResource(R.string.trans_standard_messge_mode)));
        }
    }

    /**
     * Send a free-text message ONCE, mirroring WSJT-X's free-text (Tx5) behavior:
     * free text is an alternative to a 73, not a repeating CQ. The message goes out
     * this cycle if we're early enough in the slot (immediate TX, like tapping a
     * decode), otherwise at the next slot boundary, and then the sequencer
     * auto-stops in {@link #afterPlayAudio()} instead of keying up again each cycle.
     */
    public void sendFreeTextOnce(String text) {
        // Check the callsign BEFORE arming: setActivated() doesn't validate it (only
        // SWR lockout), so with a short/empty callsign activation would "succeed" and
        // the guard below wouldn't clean up — while setTransmitting()/transmitNow()
        // would refuse to key, so afterPlayAudio()/shouldStopAfterOneShot() never runs
        // and the armed free text would leak into the next standard/CQ over (issue #401).
        if (!isCallsignReadyToTransmit(GeneralVariables.myCallsign)) {
            ToastMessage.show(GeneralVariables.getStringFromResource(R.string.callsign_error));
            return;
        }
        setFreeText(text);
        transmitFreeText = true;
        freeTextOneShot = true;
        setActivated(true);
        if (!activated) {
            // SWR lockout blocked activation — don't leave the one-shot armed.
            freeTextOneShot = false;
            transmitFreeText = false;
            return;
        }
        GeneralVariables.resetLaunchSupervision();
        // transmitNow() (and the status toast) dereference toCallsign, which stays
        // null until the first setTransmit/resetToCQ. A free-text one-shot can be the
        // very first TX action of a session (before any CQ or decode tap), so seed a
        // CQ baseline here to avoid an NPE. The free-text message itself is built
        // independently of toCallsign, so this only provides the baseline target.
        if (toCallsign == null) {
            resetToCQ();
        }
        transmitNow();// fire this cycle if within the late-start tolerance window
    }

    /**
     * Whether the sequencer should auto-stop after the transmission that just
     * completed. True only for a one-shot free-text send (WSJT-X Tx5 style), which
     * goes out once and then stops rather than repeating like a CQ. Extracted as a
     * pure predicate so it can be unit-tested without the Android runtime.
     */
    static boolean shouldStopAfterOneShot(boolean transmitFreeText, boolean freeTextOneShot) {
        return transmitFreeText && freeTextOneShot;
    }

    // =========================================================================
    // Tune: on-demand single-tone carrier for antenna/amplifier tuning
    // (issue #408). Reuses the FT8 keying path (OnDoTransmitted.onTuneKeyDown/
    // Up -> MainViewModel beginKeying/endKeying) and the chunked MODE_STREAM
    // AudioTrack pattern from playFT8Signal; the samples come from
    // TuneToneGenerator instead of the native FT8 encoder, and the loop runs
    // until the operator stops it or TuneController's hard timeout fires.
    // =========================================================================

    /** Why a tune request was refused; NONE means it may start. */
    enum TuneBlockReason {
        NONE,
        TX_ACTIVE,
        SWR_LOCKED,
        WSPR_FREQUENCY,
        UNSUPPORTED_ROUTE,
    }

    /**
     * Pure gate for starting the tune carrier. Ordered by severity: an armed or
     * live FT8 TX wins (tune must never fight the sequencer for the rig), then
     * the same protections the FT8 path applies (SWR lockout, WSPR sub-band
     * blacklist — tune must not be a backdoor around TX inhibits), then route
     * support (MVP plays through the Android AudioTrack sink only; the truSDX
     * CAT-audio, network-rig, and USB-direct routes are follow-ups).
     */
    static TuneBlockReason tuneBlockReason(boolean txActiveOrArmed,
                                           boolean swrLocked,
                                           boolean wsprFrequency,
                                           boolean catAudioRoute,
                                           boolean networkRoute,
                                           boolean usbDirectRoute) {
        if (txActiveOrArmed) return TuneBlockReason.TX_ACTIVE;
        if (swrLocked) return TuneBlockReason.SWR_LOCKED;
        if (wsprFrequency) return TuneBlockReason.WSPR_FREQUENCY;
        if (catAudioRoute || networkRoute || usbDirectRoute) {
            return TuneBlockReason.UNSUPPORTED_ROUTE;
        }
        return TuneBlockReason.NONE;
    }

    public boolean isTuning() {
        return tuneController.isActive();
    }

    /**
     * Whether SWR readings should be attributed to the tune carrier. Wider than
     * {@link #isTuning()}: also covers the ramp-out/key-up tail and a short settle
     * window after PTT drops (issue #943). Never true during an FT8 over. See
     * {@link TuneController#suppressesSwrHalt(boolean)}.
     */
    public boolean isTuneSwrExempt() {
        return tuneController.suppressesSwrHalt(isTransmitting);
    }

    /** Milliseconds until the tune safety timeout fires; 0 when not tuning. */
    public long tuneRemainingMs() {
        return tuneController.remainingMs();
    }

    /**
     * Start the tune carrier: key PTT, play a steady tone at the current TX
     * offset until {@link #stopTune()}, the max-on timeout, or an FT8 TX start.
     * Returns false (with an operator toast) when blocked.
     */
    public boolean startTune() {
        TuneBlockReason block = tuneBlockReason(
                isTransmitting || activated,
                meterProtectionController != null && meterProtectionController.isSwrLocked(),
                BaseRigOperation.checkIsWSPR2(
                        GeneralVariables.band + Math.round(GeneralVariables.getBaseFrequency())),
                onDoTransmitted != null && onDoTransmitted.supportTransmitOverCAT(),
                GeneralVariables.connectMode == ConnectMode.NETWORK,
                GeneralVariables.audioOutputDeviceId == -1
                        && GeneralVariables.usbAudioOutputVendorId != 0);
        // showTuneToast, not ToastMessage: the Compose launcher never displays
        // the latter, so a refused TUNE tap used to do nothing at all on screen.
        switch (block) {
            case TX_ACTIVE:
                radio.ks3ckc.ft8af.TuneFeedbackKt.showTuneToast(
                        GeneralVariables.getStringFromResource(R.string.tune_blocked_tx));
                return false;
            case SWR_LOCKED:
                radio.ks3ckc.ft8af.TuneFeedbackKt.showTuneToast(
                        GeneralVariables.getStringFromResource(R.string.swr_lockout_toast));
                return false;
            case WSPR_FREQUENCY:
                radio.ks3ckc.ft8af.TuneFeedbackKt.showTuneToast(String.format(
                        GeneralVariables.getStringFromResource(R.string.use_wspr2_error)
                        , BaseRigOperation.getFrequencyAllInfo(GeneralVariables.band)));
                return false;
            case UNSUPPORTED_ROUTE:
                radio.ks3ckc.ft8af.TuneFeedbackKt.showTuneToast(
                        GeneralVariables.getStringFromResource(R.string.tune_unavailable_route));
                return false;
            case NONE:
            default:
                break;
        }
        long session = tuneController.tryStartSession(GeneralVariables.tuneMaxOnSeconds);
        if (session == TuneController.NO_SESSION) {
            return false; // already tuning
        }
        // A quick stop-then-tune lands while the last worker is still ramping
        // out; the new one waits for every unfinished worker to unkey (issue #982).
        // Filled before start(), which publishes it to the worker.
        final List<Thread> previous = new ArrayList<>();
        Thread worker = new Thread(() -> playTuneTone(session, previous), "TuneTone");
        previous.addAll(tuneController.registerWorker(worker));
        worker.start();
        return true;
    }

    /** Operator stop: the worker ramps the tone down and unkeys. */
    public void stopTune() {
        tuneController.requestStop(TuneController.STOP_USER);
    }

    /**
     * TUNE on a QMX with CAT tones: one steady TA at the TX offset until the
     * tune controller says stop, then {@code TA0;}. No audio, so the tune
     * level setting does not apply. Returns how long the carrier was up in ms,
     * or -1 if it never came up.
     */
    private long runQmxCatTune(long session, float offsetHz) {
        GeneralVariables.fileLog(String.format(java.util.Locale.ROOT,
                "TUNE: QMX CAT tone %.1f Hz", offsetHz));
        onDoTransmitted.sendQmxCatCommand(QmxCatTones.taCommand(offsetHz));
        long carrierOnAt = markTuneCarrierOn(session) ? SystemClock.elapsedRealtime() : -1;
        int lastPostedSec = -1;
        try {
            while (tuneController.shouldContinue(session)) {
                int remainingSec = (int) Math.ceil(tuneController.remainingMs() / 1000.0);
                if (remainingSec != lastPostedSec) {
                    lastPostedSec = remainingSec;
                    mutableTuneRemainingSec.postValue(remainingSec);
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            onDoTransmitted.sendQmxCatCommand(QmxCatTones.KEY_UP);
        }
        return carrierOnAt < 0 ? -1 : SystemClock.elapsedRealtime() - carrierOnAt;
    }

    /**
     * Whether the tune tone has started playing out. Buffered samples don't
     * count: until the output pulls them, no tone has reached the rig.
     *
     * <p>The playback head (frames rendered since {@code play()}) is the direct
     * signal. Some devices leave it at 0 for a while after {@code play()}, and
     * the setup timeout would end a tune that is in fact on the air, so there is
     * a second one: a blocking write only returns once the track has room, so
     * more frames accepted than the track's buffer holds means the output has
     * taken some.
     *
     * @param playbackHeadFrames {@code AudioTrack.getPlaybackHeadPosition()}
     * @param framesWritten      frames accepted by blocking writes so far
     * @param bufferFrames       the track's buffer capacity in frames; 0 or
     *                           less when unknown, which disables that signal
     */
    static boolean tuneToneReachedOutput(int playbackHeadFrames, long framesWritten,
                                         int bufferFrames) {
        if (playbackHeadFrames > 0) {
            return true;
        }
        return bufferFrames > 0 && framesWritten > bufferFrames;
    }

    /**
     * The most frames the tune track can hold before a blocking write has to
     * wait for the output, for {@link #tuneToneReachedOutput}. The larger of the
     * two figures Android reports: the effective size can be set below the
     * capacity, and counting a tone as on the air too early is the unsafe side.
     *
     * @param bufferSizeFrames     {@code AudioTrack.getBufferSizeInFrames()}
     * @param bufferCapacityFrames {@code AudioTrack.getBufferCapacityInFrames()},
     *                             or 0 where it doesn't exist (API 23)
     */
    static int tuneTrackBufferFrames(int bufferSizeFrames, int bufferCapacityFrames) {
        return Math.max(bufferSizeFrames, bufferCapacityFrames);
    }

    /**
     * The tune carrier is up: start the max-on clock now, so PTT/audio setup
     * doesn't eat into the operator's tune time (issue #982). Logs the setup
     * latency and shows the full timeout on the chip straight away. Returns
     * false when the clock didn't start: already on, or setup outran
     * {@link TuneController#SETUP_TIMEOUT_MS} and the session ended instead.
     */
    private boolean markTuneCarrierOn(long session) {
        long setupMs = tuneController.markCarrierOn(session);
        if (setupMs < 0) {
            return false;
        }
        GeneralVariables.fileLog(String.format(java.util.Locale.ROOT,
                "TUNE: carrier on after %d ms", setupMs));
        mutableTuneRemainingSec.postValue(
                (int) Math.ceil(tuneController.remainingMs() / 1000.0));
        return true;
    }

    /** The tune level (0..100) resolved from settings, as an amplitude 0..1. */
    private static float currentTuneAmplitude() {
        return radio.ks3ckc.ft8af.TuneLevelKt.currentTuneLevel() / 100f;
    }

    /**
     * Tune audio worker. Owns keying and the AudioTrack for its whole life;
     * every exit path (stop, timeout, write error, exception) releases PTT and
     * the track via the finally block — a stuck carrier is never acceptable.
     *
     * <p>{@code session} scopes every controller call, so this worker's
     * teardown can't end a session started after it was stopped. It keys only
     * once every worker in {@code previous} has unkeyed.
     */
    private void playTuneTone(long session, List<Thread> previous) {
        long startedAt = System.currentTimeMillis();
        long startedAtElapsed = SystemClock.elapsedRealtime();
        // When the carrier came up and how long it stayed up, for the stop log
        // line; -1 if it never did.
        long carrierOnAt = -1;
        long carrierMs = -1;
        float offsetHz = GeneralVariables.getBaseFrequency();
        AudioTrack track = null;
        boolean countedKeyed = false;
        boolean keyed = false;
        // Own instance (not the TX field): tune and FT8 playback teardowns
        // must not release each other's focus.
        TxAudioFocus tuneFocus = new TxAudioFocus();
        try {
            GeneralVariables.fileLog(String.format(
                    "TUNE: start offset=%.0fHz level=%d%% maxOn=%ds rate=%d",
                    offsetHz, radio.ks3ckc.ft8af.TuneLevelKt.currentTuneLevel(),
                    TuneController.clampMaxOnSeconds(GeneralVariables.tuneMaxOnSeconds),
                    GeneralVariables.audioSampleRate));
            if (!TuneController.awaitPreviousWorkers(previous, TuneController.KEYUP_TAIL_MAX_MS)) {
                // The old worker never unkeyed; keying on top of it is worse
                // than refusing this tune.
                Log.e(TAG, "Tune: previous worker still keyed, not starting");
                tuneController.requestStop(session, TuneController.STOP_ERROR);
                return; // finally below cleans up
            }
            if (!tuneController.shouldContinue(session)) {
                return; // stopped while waiting; never keyed
            }
            long waitedMs = SystemClock.elapsedRealtime() - startedAtElapsed;
            // Key-down can block (CAT write, SCO teardown, RX pause): it has
            // KEY_DOWN_TIMEOUT_MS from here.
            tuneController.markKeyed(session);
            countedKeyed = true;
            onDoTransmitted.onTuneKeyDown();
            keyed = true;
            // The carrier has SETUP_TIMEOUT_MS from here; the time key-down
            // took doesn't come out of it.
            tuneController.markKeyDownDone(session);
            // Setup timing, phase by phase: a carrier that comes up late (or not
            // at all) shows here which step the time went to (#982).
            GeneralVariables.fileLog(String.format(java.util.Locale.ROOT,
                    "TUNE: keyed after %d ms (waited %d ms for the previous tune)",
                    SystemClock.elapsedRealtime() - startedAtElapsed, waitedMs));
            if (!tuneController.shouldContinue(session)) {
                // Stopped, or key-down overran, while it blocked: no carrier,
                // not even a QMX TA blip. finally below unkeys.
                return;
            }
            // Full max-on (the clock hasn't started), not the last tune's value.
            // Skipped if this session was stopped (and maybe replaced) while
            // key-down blocked: the button must not flip back to Stop.
            tuneController.publishTuningState(session, true, () -> {
                mutableTuneRemainingSec.postValue(
                        (int) Math.ceil(tuneController.remainingMs() / 1000.0));
                mutableIsTuning.postValue(true);
            });

            if (onDoTransmitted.supportQmxCatTones()) {
                carrierMs = runQmxCatTune(session, offsetHz);
                return; // finally below unkeys
            }

            // Same mixer-sharing exposure as the FT8 AudioTrack branch; keep
            // other apps' audio out of the carrier. Denial is log-only.
            boolean tuneFocusGranted = tuneFocus.acquire(GeneralVariables.getMainContext());
            GeneralVariables.fileLog("TUNE: audio focus "
                    + (tuneFocusGranted ? "granted (exclusive)" : "NOT granted"));

            int sampleRate = GeneralVariables.audioSampleRate;
            AudioAttributes tuneAttributes = buildTxAudioAttributes();
            int encoding = GeneralVariables.audioOutput32Bit
                    ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT;
            // Same TX channel layout as the FT8 over: on a splitter cable the
            // tune carrier must key only the rig the operator picked, exactly as
            // the over does — a mono open here would have the framework
            // duplicate the carrier onto the other rig's mic input.
            final AudioDeviceInfo tuneOutputDevice = GeneralVariables.audioOutputDeviceId > 0
                    ? findAudioDeviceById(GeneralVariables.audioOutputDeviceId,
                            AudioManager.GET_DEVICES_OUTPUTS)
                    : null;
            final TxChannelLayout layout = resolveTxLayout(tuneOutputDevice);
            if (layout.isStereo()) {
                GeneralVariables.fileLog("TUNE: stereo open, channel select=" + layout.selection);
            }
            AudioFormat tuneFormat = new AudioFormat.Builder().setSampleRate(sampleRate)
                    .setEncoding(encoding)
                    .setChannelMask(layout.channelMask).build();
            // Same small-buffer MODE_STREAM sizing as playFT8Signal: the buffer
            // depth bounds the latency from a level change (or stop) to the air.
            int bytesPerSample = GeneralVariables.audioOutput32Bit ? 4 : 2;
            int targetBufBytes = layout.bufferBytes(sampleRate, bytesPerSample);
            int minBuf = AudioTrack.getMinBufferSize(sampleRate,
                    layout.channelMask, encoding);
            int bufBytes = Math.max(targetBufBytes, minBuf > 0 ? minBuf : targetBufBytes);
            track = buildTxAudioTrack(tuneAttributes, tuneFormat, bufBytes, "TUNE");
            if (GeneralVariables.audioOutputDeviceId > 0) {
                boolean ok = track.setPreferredDevice(tuneOutputDevice);
                GeneralVariables.fileLog(String.format(
                        "TUNE: AudioTrack preferredDevice requestedId=%d resolvedId=%d ok=%b deviceFound=%b",
                        GeneralVariables.audioOutputDeviceId,
                        tuneOutputDevice == null ? -1 : tuneOutputDevice.getId(),
                        ok, tuneOutputDevice != null));
            } else {
                applyDefaultOutputRoutingOverride(track);
            }
            track.play();
            track.setVolume(1.0f);
            // Same as the FT8 over: restore media volume on the routed track,
            // before the carrier starts (issue #985).
            radio.ks3ckc.ft8af.MediaVolumeRestore.restore(GeneralVariables.getMainContext(), "tune");
            final int bufferFrames = tuneTrackBufferFrames(track.getBufferSizeInFrames(),
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? track.getBufferCapacityInFrames() : 0);
            GeneralVariables.fileLog(String.format(java.util.Locale.ROOT,
                    "TUNE: track playing after %d ms (buffer %d frames)",
                    SystemClock.elapsedRealtime() - startedAtElapsed, bufferFrames));

            TuneToneGenerator generator = new TuneToneGenerator(offsetHz, sampleRate,
                    Math.max(1, sampleRate / 200)); // ~5ms ramp
            final int chunkSamples = Math.max(1, sampleRate / 20); // ~50ms
            float[] chunk = new float[chunkSamples];
            final float[] stereoScratch =
                    layout.isStereo() ? new float[layout.samplesForFrames(chunkSamples)] : null;
            int lastPostedSec = -1;
            boolean carrierOn = false;
            long framesWritten = 0;
            while (true) {
                if (!tuneController.shouldContinue(session)) {
                    if (carrierOnAt >= 0 && carrierMs < 0) {
                        carrierMs = SystemClock.elapsedRealtime() - carrierOnAt;
                    }
                    generator.requestStop(); // final chunk(s) ramp to zero
                }
                // Level read fresh per chunk so a settings change lands mid-tune,
                // exactly like the FT8 volume slider.
                int written = generator.nextChunk(chunk, chunkSamples, currentTuneAmplitude());
                if (written <= 0) {
                    break;
                }
                float[] toWrite = layout.layOut(chunk, written, stereoScratch);
                int writeSamples = layout.samplesForFrames(written);
                int writeResult;
                if (GeneralVariables.audioOutput32Bit) {
                    writeResult = track.write(toWrite, 0, writeSamples, AudioTrack.WRITE_BLOCKING);
                } else {
                    short[] pcm = floatToInt16NoPad(toWrite, writeSamples);
                    writeResult = track.write(pcm, 0, writeSamples, AudioTrack.WRITE_BLOCKING);
                }
                if (writeResult < 0) {
                    Log.e(TAG, "Tune playback error: " + writeResult);
                    tuneController.requestStop(session, TuneController.STOP_ERROR);
                    break;
                }
                framesWritten += layout.framesFromSamples(writeResult);
                // play() on an empty stream track renders nothing, and a write
                // only buffers; the carrier is on once the output takes samples.
                if (!carrierOn && tuneToneReachedOutput(track.getPlaybackHeadPosition(),
                        framesWritten, bufferFrames)) {
                    carrierOn = true;
                    if (markTuneCarrierOn(session)) {
                        carrierOnAt = SystemClock.elapsedRealtime();
                    }
                }
                if (!tuneController.ownsSession(session)) {
                    continue; // ramping out; the chip belongs to the new session
                }
                int remainingSec = (int) Math.ceil(tuneController.remainingMs() / 1000.0);
                if (remainingSec != lastPostedSec) {
                    lastPostedSec = remainingSec;
                    mutableTuneRemainingSec.postValue(remainingSec);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Tune worker failed: " + e);
            tuneController.requestStop(session, TuneController.STOP_ERROR);
        } finally {
            // Single point of teardown: whatever happened above, the carrier
            // stops and PTT drops here. Scoped: a no-op if the operator has
            // already started the next tune.
            tuneController.requestStop(session, TuneController.STOP_ERROR);
            if (carrierOnAt >= 0 && carrierMs < 0) {
                // Left the loop on a write error or an exception, mid-carrier.
                carrierMs = SystemClock.elapsedRealtime() - carrierOnAt;
            }
            if (track != null) {
                try {
                    track.stop();
                } catch (IllegalStateException ignored) {
                }
                track.release();
            }
            tuneFocus.release();
            if (keyed) {
                try {
                    onDoTransmitted.onTuneKeyUp();
                } catch (Exception e) {
                    Log.e(TAG, "Tune key-up failed: " + e);
                }
            }
            // Starts the SWR settle window; keyed on countedKeyed, not keyed,
            // because markKeyed() runs before onTuneKeyDown(), which may throw.
            if (countedKeyed) {
                tuneController.markUnkeyed();
            }
            // A newer session owns the UI state once it's been started.
            tuneController.publishTuningState(session, false,
                    () -> mutableIsTuning.postValue(false));
            String reason = tuneController.stopReason(session);
            // carrierMs is the tone's time on the air (what the timeout caps);
            // durationMs also counts keying, audio setup and teardown.
            GeneralVariables.fileLog(String.format(java.util.Locale.ROOT,
                    "TUNE: stop reason=%s carrierMs=%d durationMs=%d offset=%.0fHz",
                    reason, carrierMs, System.currentTimeMillis() - startedAt, offsetHz));
            // A tune that ended on its own says why, on screen: without this a
            // short or missing carrier looks like a timer that can't count.
            radio.ks3ckc.ft8af.TuneFeedbackKt.showTuneToast(
                    radio.ks3ckc.ft8af.TuneFeedbackKt.tuneStopMessage(reason,
                            TuneController.clampMaxOnSeconds(GeneralVariables.tuneMaxOnSeconds)));
        }
    }


    /**
     * TX audio attributes. Still {@code USAGE_MEDIA}/{@code
     * CONTENT_TYPE_MUSIC} -- real hardware (a QRP Labs QMX) showed this
     * resolving to {@code AUDIO_STREAM_MUSIC}, which on that device got a
     * fixed -6 dB cut from the platform's own volume-curve policy (applied
     * per volume-source, independent of the app's own volume index --
     * confirmed happening at max index, 15/15), plus an OEM "Dolby Listener"
     * enhancement effect inserted into the output's mix chain -- but {@code
     * USAGE_VOICE_COMMUNICATION} was tried and reverted: it resolves to
     * {@code AUDIO_STREAM_VOICE_CALL}, which on real hardware was confirmed
     * sitting at its MINIMUM index (1 of 8) for this USB output, with no
     * ordinary way for the operator to raise it outside an active call --
     * tens of dB worse than the music curve's -6 dB, not better. Caught via
     * {@code dumpsys audio} before an on-air test, not by actually
     * transmitting at the lower level.
     *
     * <p>{@code FLAG_LOW_LATENCY} is still requested, as an attempt at the
     * Dolby chain specifically -- see {@link #buildTxAudioTrack} -- though
     * it is not expected to touch the -6 dB curve itself, which applies
     * regardless of mixer path, and effects already attached to an output's
     * session-0 (global mix) chain commonly make AudioFlinger deny the FAST
     * path outright for that output, silently, with no error surfaced to
     * the app.
     *
     * <p>Finding a usage/content-type that both avoids the music volume
     * curve AND doesn't land on a stream the operator can't easily turn up
     * (or that gets silenced by ring/notification volume or Do Not Disturb,
     * which TX audio must never be) needs real per-device volume-curve data
     * before trying another candidate -- not left as a TODO lightly, just
     * not safe to guess a third time without it.
     */
    private static AudioAttributes buildTxAudioAttributes() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .setFlags(AudioAttributes.FLAG_LOW_LATENCY)
                .build();
    }

    /**
     * Builds the TX {@code AudioTrack} via {@link AudioTrack.Builder} (the
     * legacy constructor has no equivalent) so {@link
     * AudioTrack#PERFORMANCE_MODE_LOW_LATENCY} can be requested, and with a
     * dedicated generated session id rather than the literal {@code 0} the
     * legacy constructor used -- {@code 0} implicitly joins the output's
     * global/master session, which is exactly the session (session-0) real
     * hardware showed carrying the OEM Dolby effect; a dedicated session is
     * less likely to inherit an effect chain already attached there.
     *
     * <p>Logs the ACTUAL granted performance mode: a denied low-latency
     * request fails silently otherwise (no exception, no log visible to the
     * app -- confirmed on real hardware that AudioFlinger can deny the FAST
     * path per-output with zero signal to the caller either way).
     *
     * <p>Performance modes only exist from Android 8.0 (API 26); minSdk is 23.
     * Below 26 the track is built without one: calling
     * {@code setPerformanceMode}/{@code getPerformanceMode} there throws
     * {@code NoSuchMethodError}, an Error the TX paths' {@code catch (Exception)}
     * doesn't catch, so every sound-card over and TUNE crashed the app.
     *
     * <p>Package-visible for testing.
     */
    static AudioTrack buildTxAudioTrack(AudioAttributes attributes, AudioFormat format,
                                        int bufBytes, String logTag) {
        AudioTrack.Builder builder = new AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setSessionId(AudioManager.AUDIO_SESSION_ID_GENERATE);
        // The SDK_INT check is inline on purpose so Android lint (NewApi) sees it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            AudioTrack track = builder.build();
            GeneralVariables.fileLog(logTag + ": AudioTrack performanceMode="
                    + performanceModeName(track.getPerformanceMode()));
            return track;
        }
        GeneralVariables.fileLog(logTag + ": AudioTrack performanceMode=n/a (API "
                + Build.VERSION.SDK_INT + ", needs 26)");
        return builder.build();
    }

    /**
     * Human-readable form of an {@code AudioTrack#getPerformanceMode()}
     * result, for logs. Package-private: visible for {@code
     * performanceModeNameTest}-style direct tests.
     */
    static String performanceModeName(int mode) {
        switch (mode) {
            case AudioTrack.PERFORMANCE_MODE_LOW_LATENCY: return "LOW_LATENCY (granted)";
            case AudioTrack.PERFORMANCE_MODE_POWER_SAVING: return "POWER_SAVING";
            case AudioTrack.PERFORMANCE_MODE_NONE: return "NONE (low-latency NOT granted)";
            default: return "UNKNOWN(" + mode + ")";
        }
    }

    /**
     * Find AudioDeviceInfo by device ID.
     */
    private static AudioDeviceInfo findAudioDeviceById(int deviceId, int deviceType) {
        Context context = GeneralVariables.getMainContext();
        if (context == null) return null;
        AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) return null;
        AudioDeviceInfo[] devices = audioManager.getDevices(deviceType);
        int[] ids = new int[devices.length];
        String[] names = new String[devices.length];
        for (int i = 0; i < devices.length; i++) {
            ids[i] = devices[i].getId();
            CharSequence name = devices[i].getProductName();
            names[i] = name == null ? null : name.toString();
        }
        // Falls back to matching by the persisted output VID:PID (via its
        // current product name) when the exact id isn't found -- a USB
        // device's numeric AudioDeviceInfo id is not stable across a
        // replug/power-cycle re-enumeration. See
        // UsbAudioDevice.resolveDeviceIndex.
        UsbDevice fallback = GeneralVariables.usbAudioOutputVendorId == 0 ? null
                : UsbAudioDevice.findDeviceByVidPid(context,
                        GeneralVariables.usbAudioOutputVendorId,
                        GeneralVariables.usbAudioOutputProductId);
        int idx = UsbAudioDevice.resolveDeviceIndex(ids, names, deviceId,
                fallback == null ? null : fallback.getProductName());
        return idx < 0 ? null : devices[idx];
    }

    /**
     * When the user picked "Default" output and <em>this app</em> is holding a
     * Bluetooth SCO link, pin the AudioTrack to the A2DP endpoint of the same
     * Bluetooth device. On Android 8.1 (issue #759 follow-up) the OS routes the
     * USAGE_MEDIA stream through SCO while the hands-free link is active,
     * leaving TX inaudible on a rig that only listens for the A2DP music
     * channel — the tester's exact "audio received, not transmitted" report,
     * cured by manually picking A2DP. Leaves routing to the OS whenever the
     * conditions aren't met; see {@link AudioOutputRoutingPolicy} for why the
     * enumerated device types alone are not enough to decide.
     */
    private static void applyDefaultOutputRoutingOverride(final AudioTrack track) {
        Context context = GeneralVariables.getMainContext();
        if (context == null) return;
        AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) return;
        AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        // The enumeration-to-policy-to-track wiring (and the address gating for
        // API < 28 / a denied BLUETOOTH_CONNECT) lives in DefaultOutputRouting so
        // it is covered by DefaultOutputRoutingTest; only the real track and the
        // debug log are supplied from here.
        DefaultOutputRouting.apply(outputs, scoHeldForThisTx(), scoAddressForThisTx(),
                new DefaultOutputRouting.Sink() {
                    @Override
                    public boolean setPreferredDevice(AudioDeviceInfo device) {
                        return track.setPreferredDevice(device);
                    }

                    @Override
                    public void log(String line) {
                        GeneralVariables.fileLog(line);
                    }
                });
    }

    /**
     * Whether the app's own SCO link was up when this over was keyed, per the
     * snapshot {@code MainViewModel.beginKeying()} takes before it calls
     * {@code stopSco()} ({@code TxScoLatch}). Not the tracker's live answer:
     * by the time this runs — after {@code onBeforeTransmit()} /
     * {@code onTuneKeyDown()} and the PTT settle sleep — the posted
     * {@code requestOff()} has normally already flipped the tracker to
     * DISCONNECTED, so a live query said "no" in exactly the case the steering
     * exists for, and became a race against the main looper otherwise (Copilot
     * review on #790). Deliberately not {@code AudioManager.isBluetoothScoOn()}
     * either, which only mirrors the legacy force-use flag and is not trusted
     * anywhere else in this codebase — see {@code ScoPolicy} /
     * {@code ScoLinkCoordinator}. Returns false when the view model isn't up
     * yet, which correctly means "no SCO session of ours".
     */
    private static boolean scoHeldForThisTx() {
        MainViewModel viewModel = MainViewModel.peekInstance();
        return viewModel != null && viewModel.isScoHeldForTx();
    }

    /**
     * Address of the device that SCO link was on at keying time, or null when
     * the platform withheld it; lets the policy pick <em>that</em> device's A2DP
     * endpoint when more than one hands-free device is connected.
     */
    private static String scoAddressForThisTx() {
        MainViewModel viewModel = MainViewModel.peekInstance();
        return viewModel == null ? null : viewModel.scoAddressForTx();
    }

    private static class DoTransmitRunnable implements Runnable {
        FT8TransmitSignal transmitSignal;

        public DoTransmitRunnable(FT8TransmitSignal transmitSignal) {
            this.transmitSignal = transmitSignal;
        }

        @SuppressLint("DefaultLocale")
        @Override
        public void run() {
            //todo may need modification here: maintain a list recording each callsign, grid, time, and band
            if (transmitSignal.functionOrder == 1 || transmitSignal.functionOrder == 2) {// when message is at 1 or 2, QSO has started
                transmitSignal.messageStartTime = UtcTimer.getSystemTime();
            }
            if (transmitSignal.messageStartTime == 0) {// if no start time, use current time
                transmitSignal.messageStartTime = UtcTimer.getSystemTime();
            }

            // for displaying the message content to be transmitted.
            // Capture the order and free-text state of THIS over at message-selection
            // time, not after the ~12.6 s transmit: a late decode can advance
            // functionOrder mid-over (e.g. 3 -> 4 on a non-restartable path that doesn't
            // replay), and reading it afterwards would log a completed QSO for an over
            // that only sent the report. A one-shot free-text send also clears
            // transmitFreeText inside currentTransmitMessage(), so capture it first too.
            boolean freeTextThisOver = transmitSignal.transmitFreeText;
            int orderThisOver = transmitSignal.functionOrder;
            Ft8Message msg = transmitSignal.currentTransmitMessage();

            // A real over is about to key: any SWR reading from here on is its own,
            // so a just-ended tune's tail/settle window must not exempt it (#943).
            transmitSignal.tuneController.revokeSwrExemption();
            if (transmitSignal.onDoTransmitted != null) {
                // handle PTT and other events here
                transmitSignal.onDoTransmitted.onBeforeTransmit(msg, transmitSignal.functionOrder);
            }

            transmitSignal.isTransmitting = true;
            transmitSignal.mutableIsTransmitting.postValue(true);


            transmitSignal.postTransmittingMessage(msg);
            // generate signal
//            float[] buffer=GenerateFT8.generateFt8(msg, GeneralVariables.getBaseFrequency());
//            if (buffer==null) {
//                return;
//            }

            // radio actions may have a delay, so timing may not be perfectly accurate
            try {// give the radio a response time
                Thread.sleep(GeneralVariables.pttDelay);// response time after PTT command, default 100ms
            } catch (InterruptedException e) {
                e.printStackTrace();
            }

            // Compute how late we are *vs. when the audio should start*, and only
            // clip leading audio if we'd overrun the cycle otherwise. The numbers
            // are per-mode (see ModeProfile): the slot length and the audio length.
            //
            // FT8 = 79 GFSK symbols at 0.16s each = 12.64s of audio in a 15s slot,
            // so the slack (last moment we can start without overrunning) is
            // 15.00 - 12.64 = 2.36s. FT4 = 105 symbols at 0.048s = 5.04s in a 7.5s
            // slot, slack 2.46s. Any start within the slack fits without clipping.
            //
            // The naive `msLate = position % slotMillis` would treat every
            // millisecond past the cycle boundary as lateness — so a normal
            // on-time TX that fires ~500-800ms into the cycle (totally fine)
            // would chop that many ms off the *start* of the audio buffer, which
            // is exactly where the leading Costas sync array lives. Receivers
            // couldn't lock, and the signal came across as audible-but-undecodable.
            //
            // New behavior: skip only the excess past the slack. On-time and
            // mildly-late TXs send the full waveform; only genuinely late starts
            // begin clipping leading audio.
            // Replay loop for the mid-cycle message swap (the late-decode TX race). The
            // common case runs the body exactly once. When the late full-slot pass
            // advances the QSO while this over is on the air, requestTxRestart() stops
            // the audio and afterPlayAudio() skips its end-of-over teardown, so we come
            // back here with PTT still keyed and send the newly chosen message instead.
            // The clip math below is recomputed each pass, so the replay is timed against
            // when IT starts, not when the original over did.
            do {
                // A decode that advanced the QSO during the PTT settle above — after
                // isTransmitting was raised but before any audio started — has already
                // asked for a swap. Honour it here by picking up the new message before
                // the first sample plays. Otherwise playFT8Signal() resets the cancel
                // flags, plays the OLD over in full, and only then replays the new one
                // ~13 s into the slot, where the clip math strips nearly all of it.
                if (transmitSignal.consumeTxRestart()) {
                    freeTextThisOver = transmitSignal.transmitFreeText;
                    orderThisOver = transmitSignal.functionOrder;
                    msg = transmitSignal.currentTransmitMessage();
                    transmitSignal.orderAtKeyUp = transmitSignal.functionOrder;
                    transmitSignal.postTransmittingMessage(msg);
                    GeneralVariables.fileLog("QSO: TX message updated before audio start, slot="
                            + transmitSignal.sequential + " order=" + transmitSignal.functionOrder
                            + " msg=[" + msg.getMessageText() + "]");
                }
                ModeProfile mode = GeneralVariables.currentMode();
                int msIntoCycle = (int) (UtcTimer.getSystemTime() % mode.slotMillis);
                int msMaxStart = mode.audioSlackMillis; // last moment we can start without overrunning
                int msLate = msIntoCycle - msMaxStart;
                if (msLate < 0) msLate = 0;
                if (msLate >= mode.slotMillis) msLate = mode.slotMillis - 1;
                transmitSignal.lateStartSkipMs = msLate;
                if (msLate > 100) {
                    Log.d(TAG, String.format("Late start: skipping %d ms of leading audio", msLate));
                    ToastMessage.show(String.format("Late start: −%d ms", msLate));
                }

//            if (transmitSignal.onDoTransmitted != null) {//process audio data for ICOM network mode transmission
//                transmitSignal.onDoTransmitted.onAfterGenerate(buffer);
//            }

                // play audio
                //transmitSignal.playFT8Signal(buffer);
                boolean transmitted = transmitSignal.playFT8Signal(msg);

                // Our side of the QSO completes when our RR73/RRR (order 4) or 73 (order 5)
                // actually goes out, so log it here — AFTER the over was transmitted — not
                // when the sequencer merely advances to that step and not merely when TX was
                // attempted. A late R+report arriving after TX had stopped (no-reply limit,
                // or the operator stopped it) used to log a QSO whose RR73 was never sent; a
                // failed generation (buffer==null -> transmitted==false) must not log either;
                // and a free-text over never completes a QSO even if the sequencer sits at
                // order 4/5. A replayed over can't log twice (QSLRecord.saved), and the save
                // is serialised against the decode thread's completion path (qslUpdateLock).
                if (shouldLogCompletedQso(transmitted, freeTextThisOver, orderThisOver)) {
                    transmitSignal.updateQSlRecordList(orderThisOver,
                            transmitSignal.toCallsign);
                }

                // isTransmitting re-checked alongside the flag: a STOP racing the swap
                // request could otherwise replay an over the operator just cancelled.
                if (!transmitSignal.consumeTxRestart() || !transmitSignal.isTransmitting) break;
                // Swap: pick up whatever the sequencer settled on and replay this over.
                freeTextThisOver = transmitSignal.transmitFreeText;
                orderThisOver = transmitSignal.functionOrder;
                msg = transmitSignal.currentTransmitMessage();
                transmitSignal.orderAtKeyUp = transmitSignal.functionOrder;
                transmitSignal.postTransmittingMessage(msg);
                GeneralVariables.fileLog("QSO: TX restart slot=" + transmitSignal.sequential
                        + " order=" + transmitSignal.functionOrder
                        + " at=" + (UtcTimer.getSystemTime() % GeneralVariables.currentMode().slotMillis)
                        + "ms msg=[" + msg.getMessageText() + "]");
            } while (true);
        }
    }
}
