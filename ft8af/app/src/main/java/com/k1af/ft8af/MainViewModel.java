package com.k1af.ft8af;
/**
 * -----2022.5.6-----
 * MainViewModel class for decoding FT8 signals and storing decode-related variable data. Lives for the entire app lifecycle.
 * 1. Total decoded count: decoded_counter and mutable_Decoded_Counter.
 * 2. Decoded message list: Messages displayed as Ft8Message, list implemented with ArrayList generic. ft8Messages, mutableFt8MessageList.
 * 3. Both decoding and recording require time synchronization, with UTC time in 15-second cycles. Sync events are triggered by the UtcTimer class.
 * 4. Current UTC time: timerSec, update frequency (heartbeat) determined by UtcTimer, tentatively 100 milliseconds.
 * 5. Get the current MainViewModel instance via the getInstance class method, ensuring a unique instance.
 * 6. Recording implemented with HamAudioRecorder class; currently records to file then reads file data for the decode module. Needs to be changed to direct array method ----TO DO---
 * 7. Decoding uses JNI interface to call native C code. Interface name is ft8af, maintained by CMakeLists.txt in the cpp folder. Function call interfaces are in decode_ft8.cpp.
 * -----2022.5.9-----
 * If the system is not transmitting, the trigger will initiate recording each cycle. Since starting and stopping recording wastes some time,
 * if the previous recording action is not interrupted, consecutive cycles will have overlapping recording actions, causing the second recording to fail.
 * Therefore, before starting the second cycle's recording, the previous cycle's recording must be stopped, resulting in each recording
 * starting ~300ms after the cycle begins (emulator result). Actual recording length is typically around 14.77 seconds.
 * <p>
 *
 * 2023-08-16 Modified by DS1UFX (based on v0.9), added (tr)uSDX audio over CAT support.
 *
 * @author BG7YOZ
 * @date 2022.8.22
 */

import static com.k1af.ft8af.GeneralVariables.getStringFromResource;

import com.k1af.ft8af.concurrent.SafeExecutor;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import androidx.core.content.ContextCompat;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;
import androidx.lifecycle.ViewModelStoreOwner;

import com.k1af.ft8af.callsign.CallsignDatabase;
import com.k1af.ft8af.callsign.CallsignInfo;
import com.k1af.ft8af.callsign.OnAfterQueryCallsignLocation;
import com.k1af.ft8af.bluetooth.ScoLinkCoordinator;
import com.k1af.ft8af.bluetooth.TxScoLatch;
import com.k1af.ft8af.bluetooth.ScoLinkTracker;
import com.k1af.ft8af.bluetooth.ScoPolicy;
import com.k1af.ft8af.connector.BaseRigConnector;
import com.k1af.ft8af.connector.BluetoothRigConnector;
import com.k1af.ft8af.connector.CableConnector;
import com.k1af.ft8af.connector.CableSerialPort;
import com.k1af.ft8af.connector.ConnectMode;
import com.k1af.ft8af.connector.FlexConnector;
import com.k1af.ft8af.connector.IComWifiConnector;
import com.k1af.ft8af.connector.UsbPermissionThrottle;
import com.k1af.ft8af.connector.X6100Connector;
import com.k1af.ft8af.database.ControlMode;
import com.k1af.ft8af.database.DatabaseOpr;
import com.k1af.ft8af.database.OnAfterQueryFollowCallsigns;
import com.k1af.ft8af.database.OperationBand;
import com.k1af.ft8af.database.RigNameList;
import com.k1af.ft8af.database.WorkedModeFilter;
import com.k1af.ft8af.flex.FlexRadio;
import com.k1af.ft8af.flex.RadioTcpClient;
import com.k1af.ft8af.ft8listener.FastPassDisposition;
import com.k1af.ft8af.ft8listener.FT8SignalListener;
import com.k1af.ft8af.ft8listener.OnFt8Listen;
import com.k1af.ft8af.ft8transmit.FT8TransmitSignal;
import com.k1af.ft8af.ft8transmit.MeterProtectionController;
import com.k1af.ft8af.ft8transmit.OnDoTransmitted;
import com.k1af.ft8af.ft8transmit.OnTransmitSuccess;
import com.k1af.ft8af.ft8transmit.TuneMethod;
import com.k1af.ft8af.html.LogHttpServer;
import com.k1af.ft8af.icom.WifiRig;
import com.k1af.ft8af.log.AdifFormat;
import com.k1af.ft8af.log.AdifLogFile;
import com.k1af.ft8af.log.QSLCallsignRecord;
import com.k1af.ft8af.log.QSLRecord;
import com.k1af.ft8af.log.SWLQsoList;
import com.k1af.ft8af.log.ThirdPartyService;
import com.k1af.ft8af.log.WrlApi;
import com.k1af.ft8af.rigs.BaseRig;
import com.k1af.ft8af.rigs.BaseRigOperation;
import com.k1af.ft8af.rigs.CatConnectionState;
import com.k1af.ft8af.rigs.CivAddressConfig;
import com.k1af.ft8af.rigs.RetunePolicy;
import com.k1af.ft8af.rigs.RigDialTarget;
import radio.core.cat.CatLiveness;
import com.k1af.ft8af.rigs.CatLivenessTracker;
import com.k1af.ft8af.rigs.DiscoveryTX500Rig;
import com.k1af.ft8af.rigs.ElecraftRig;
import com.k1af.ft8af.rigs.Flex6000Rig;
import com.k1af.ft8af.rigs.FlexNetworkRig;
import com.k1af.ft8af.rigs.GuoHeQ900Rig;
import com.k1af.ft8af.rigs.HamlibRig;
import com.k1af.ft8af.rigs.IcomRig;
import com.k1af.ft8af.rigs.InstructionSet;
import com.k1af.ft8af.rigs.KenwoodKT90Rig;
import com.k1af.ft8af.rigs.KenwoodTS2000Rig;
import com.k1af.ft8af.rigs.KenwoodTS440Rig;
import com.k1af.ft8af.rigs.KenwoodTS570Rig;
import com.k1af.ft8af.rigs.KenwoodTS590Rig;
import com.k1af.ft8af.rigs.QrpLabsQmxRig;
import com.k1af.ft8af.rigs.OnRigStateChanged;
import com.k1af.ft8af.rigs.TrUSDXRig;
import com.k1af.ft8af.rigs.Wolf_sdr_450Rig;
import com.k1af.ft8af.rigs.XieGu6100NetRig;
import com.k1af.ft8af.rigs.XieGu6100Rig;
import com.k1af.ft8af.rigs.XieGuG106Rig;
import com.k1af.ft8af.rigs.XieGuRig;
import com.k1af.ft8af.rigs.Yaesu2Rig;
import com.k1af.ft8af.rigs.Yaesu2_847Rig;
import com.k1af.ft8af.rigs.Yaesu38Rig;
import com.k1af.ft8af.rigs.Yaesu38_450Rig;
import com.k1af.ft8af.rigs.Yaesu39Rig;
import com.k1af.ft8af.rigs.YaesuDX10Rig;
import com.k1af.ft8af.spectrum.SpectrumListener;
import com.k1af.ft8af.timer.ClockSelfSync;
import com.k1af.ft8af.timer.DecodeDtDisplay;
import com.k1af.ft8af.timer.OnUtcTimer;
import com.k1af.ft8af.timer.UtcTimer;
import com.k1af.ft8af.ui.ToastMessage;
import com.k1af.ft8af.wave.AudioChannelSelect;
import com.k1af.ft8af.wave.HamRecorder;
import com.k1af.ft8af.wave.MicRecorder;
import com.k1af.ft8af.wave.OnGetVoiceDataDone;
import com.k1af.ft8af.x6100.X6100Radio;

import radio.ks3ckc.ft8af.UsbPermissionIntentsKt;
import radio.ks3ckc.ft8af.pskreporter.PskReporterSender;
import radio.ks3ckc.ft8af.sync.CloudlogFailureHint;
import radio.ks3ckc.ft8af.wsjtx.WsjtxCodec;
import radio.ks3ckc.ft8af.wsjtx.WsjtxUdpService;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;


public class MainViewModel extends ViewModel {
    String TAG = "ft8af MainViewModel";
    public final MutableLiveData<Boolean> mutableConfigLoaded = new MutableLiveData<>(false);
    public boolean configIsLoaded = false;

    /** Write debug line to the app's external files debug.log */
    private void fileLog(String msg) {
        try {
            android.content.Context ctx = GeneralVariables.getMainContext();
            if (ctx == null) return;
            java.io.File dir = ctx.getExternalFilesDir(null);
            if (dir == null) return;
            String ts = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date());
            new java.io.FileWriter(new java.io.File(dir, "debug.log"), true)
                    .append(ts + " " + msg + "\n").close();
        } catch (Exception ignored) {}
        Log.d(TAG, msg);
    }

    private static MainViewModel viewModel = null;//current existing instance.
    //public static Application application;


    //public int decoded_counter = 0;//total decoded count
    public final ArrayList<Ft8Message> ft8Messages = new ArrayList<>();//message list
    // "Clear every cycle": a wipe armed at the cycle start and applied with that
    // cycle's first decodes (see beforeListen / appendToMessageList). Holds the slot
    // utc the clear was armed for (0 = none pending) so that a straggling late/deep
    // decode pass from the PREVIOUS slot can't consume the clear armed for the next
    // slot and leave its decodes appended onto the old slot's list (#976). Guarded by
    // ft8Messages.
    private long pendingClearSlotUtc = 0;
    public UtcTimer utcTimer;//timer for sync-triggered actions.

    // Self-syncing clock (opt-in): per-slot median-DT estimator that trims
    // UtcTimer.delay from the band itself. Fed from afterDecode's fast pass;
    // reset by the settings toggle / GPS discipline takeover. Public so
    // TimeSyncSettings can reset it when the operator flips the toggles.
    public final ClockSelfSync clockSelfSync = new ClockSelfSync();

    // Robust, smoothed source for the DT figure the UI shows (clock-sync pill + Time Sync
    // readout). Always on — unlike clockSelfSync it never touches the clock, it only decides
    // what number is honest to display. See DecodeDtDisplay for why the raw per-slot mean
    // this replaced made a perfectly-synced rig look 2 s out.
    public final DecodeDtDisplay decodeDtDisplay = new DecodeDtDisplay();


    //public CallsignDatabase callsignDatabase = null;//callsign information database
    public DatabaseOpr databaseOpr;//configuration info and related data database


    public MutableLiveData<Integer> mutable_Decoded_Counter = new MutableLiveData<>();//total decoded count
    // Per-cycle decode state (label overlay + decode count). Synchronized: slot N's
    // late/deep pass and slot N+1's early pass call afterDecode concurrently (#398).
    private final DecodeCycleState decodeCycleState = new DecodeCycleState();
    public MutableLiveData<ArrayList<Ft8Message>> mutableFt8MessageList = new MutableLiveData<>();//message list
    // Needed-DX alerts: posts sound+vibrate notifications for new DXCC/state CQ stations.
    public final com.k1af.ft8af.alert.DxAlertNotifier dxAlertNotifier =
            new com.k1af.ft8af.alert.DxAlertNotifier(GeneralVariables.getMainContext());
    // Callsign from a tapped Needed-DX notification; the Decode screen observes this to
    // scroll to + highlight that station (pre-select). Set by ComposeMainActivity.
    public MutableLiveData<String> mutablePreselectCallsign = new MutableLiveData<>();
    public MutableLiveData<Long> timerSec = new MutableLiveData<>();//current UTC time. Update frequency determined by UtcTimer, ~100ms when not triggered.
    public MutableLiveData<Boolean> mutableIsRecording = new MutableLiveData<>();//whether currently recording
    public MutableLiveData<Boolean> mutableHamRecordIsRunning = new MutableLiveData<>();//whether HamRecord is running
    public MutableLiveData<Float> mutableTimerOffset = new MutableLiveData<>();//time delay of this cycle
    public MutableLiveData<Boolean> mutableIsDecoding = new MutableLiveData<>();//triggers marker action in spectrum display
    public MutableLiveData<Integer> mutableOperatingMode = new MutableLiveData<>(GeneralVariables.operatingMode);//current mode (FT8/FT4) for Compose observers
    /** Decoded messages in this cycle (used for drawing on spectrum). */
    public ArrayList<Ft8Message> getCurrentMessages() {
        return decodeCycleState.getMessages();
    }

    /** Number of decoded items in this cycle. */
    public int getCurrentDecodeCount() {
        return decodeCycleState.getDecodeCount();
    }

    /** Clear the waterfall label overlay (spectrum views call this when they (re)attach). */
    public void clearCurrentMessages() {
        decodeCycleState.clearMessages();
    }

    public MutableLiveData<Boolean> mutableIsFlexRadio = new MutableLiveData<>();//whether it's a Flex radio
    public MutableLiveData<Boolean> mutableIsXieguRadio = new MutableLiveData<>();//whether it's a XieGu radio

    private final ExecutorService getQTHThreadPool = Executors.newCachedThreadPool();
    private final ExecutorService sendWaveDataThreadPool = Executors.newCachedThreadPool();


    //variables for displaying shared log generation progress
    public MutableLiveData<String> mutableShareInfo=new MutableLiveData<>("");//shared data status
    public MutableLiveData<Integer> mutableSharePosition=new MutableLiveData<>(0);//current position of shared data
    public MutableLiveData<Boolean> mutableShareRunning=new MutableLiveData<>(false);//whether generating shared data
    public MutableLiveData<Integer> mutableShareCount=new MutableLiveData<>(0);//total shared count
    public MutableLiveData<Boolean> mutableImportShareRunning=new MutableLiveData<>(false);//whether importing shared data

    // QSO bottom-sheet persistence (Compose UI). The callsign the sheet is
    // currently bound to (null = no sheet) and whether the user has
    // minimized it (slid down). Lives in the ViewModel so the sheet stays
    // open across navigation away from Decode and back.
    public MutableLiveData<String> qsoSheetCallsign = new MutableLiveData<>(null);
    public MutableLiveData<Boolean> qsoSheetMinimized = new MutableLiveData<>(false);

    // Decode-screen filter selection (Compose UI). Lives in the ViewModel so
    // the chosen filter survives navigation away from Decode and back, rather
    // than resetting to "All" each time the screen is recreated.
    public MutableLiveData<String> decodeFilter = new MutableLiveData<>("All");


    public HamRecorder hamRecorder;//recording object
    public FT8SignalListener ft8SignalListener;//object for listening to and decoding FT8 signals
    public FT8TransmitSignal ft8TransmitSignal;//object for transmitting signals
    // "We keyed the rig and haven't confirmed it back off" — settled by
    // retryPendingUnkey() on reconnect and at slot boundaries.
    private final PttSafetyLatch pttSafetyLatch = new PttSafetyLatch();
    /**
     * Whether our SCO link was up when the current over was keyed — snapshotted
     * in {@code beginKeying()} before {@code stopSco()} tears it down, because
     * the TX path asks after the PTT settle delay, by which time the tracker
     * already says "down" (see {@link TxScoLatch}).
     */
    private final TxScoLatch txScoLatch = new TxScoLatch();
    public MeterProtectionController meterProtectionController;//ALC auto-volume + SWR halt
    public SpectrumListener spectrumListener;//object for drawing the spectrum
    public boolean markMessage = true;//whether to mark messages toggle

    //rig control mode
    public OperationBand operationBand = null;

    private SWLQsoList swlQsoList = new SWLQsoList();//records SWL QSO objects, checks SWL QSOs to prevent duplicates.


    public MutableLiveData<ArrayList<CableSerialPort.SerialPort>> mutableSerialPorts = new MutableLiveData<>();
    private ArrayList<CableSerialPort.SerialPort> serialPorts;//serial port list
    public BaseRig baseRig;//rig
    //Observable CAT connection state for the UI status chip. The callbacks below
    //fire off the UI thread, so LiveData is updated via postValue. catConnectionState
    //is a synchronous mirror of the same value: a failed Bluetooth connect calls
    //onRunError() immediately followed by onDisconnected(), and reading LiveData's
    //value across those two posts would race — so the ERROR-preserving guard reads
    //the synchronous field instead.
    public final MutableLiveData<CatConnectionState> mutableCatConnectionState =
            new MutableLiveData<>(CatConnectionState.DISCONNECTED);
    private volatile CatConnectionState catConnectionState = CatConnectionState.DISCONNECTED;

    private void setCatConnectionState(CatConnectionState state) {
        catConnectionState = state;
        mutableCatConnectionState.postValue(state);
    }
    private final OnRigStateChanged onRigStateChanged = new OnRigStateChanged() {
        @Override
        public void onDisconnected() {
            //disconnected from rig. A failed connect fires onRunError() then
            //onDisconnected(); afterDisconnect() preserves ERROR so the chip can
            //stay red until the next connect attempt (onConnecting) or a success.
            // State write is applied atomically with the tracker stop, so a reply racing
            // the disconnect can't heal the chip back to CONNECTED afterwards.
            stopCatLivenessWatchdog(() -> setCatConnectionState(
                    CatConnectionState.afterDisconnect(catConnectionState)));
            ToastMessage.show(getStringFromResource(R.string.disconnect_rig));
        }

        @Override
        public void onConnecting() {
            //connection attempt started
            setCatConnectionState(CatConnectionState.CONNECTING);
        }

        @Override
        public void onConnected() {
            //connected to rig
            setCatConnectionState(CatConnectionState.CONNECTED);
            ToastMessage.show(getStringFromResource(R.string.connected_rig));
            // A genuinely new link is a new session for the retune rate limit, so its
            // push below must be unthrottleable — otherwise the reconnect case the
            // comment below describes silently regresses.
            //
            // DEBOUNCED, because this callback is itself the ~1 Hz retune driver:
            // CableSerialPort fires it on every successful port open(), and the port was
            // re-opening about once a second on the 2026-07-31 activation. Resetting
            // unconditionally re-armed the limiter on every iteration of the very loop it
            // contains, and retunes went up to 73/min from the 57/min measured before the
            // limit existed. A burst of connects seconds apart is one flapping link; a
            // reconnect after a real outage is minutes later. See
            // RetunePolicy.CONNECT_RESET_DEBOUNCE_MS.
            long connectAtMs = System.currentTimeMillis();
            if (RetunePolicy.shouldResetOnConnect(connectAtMs, lastConnectCallbackAtMs)) {
                resetRetuneRateLimit();
            }
            lastConnectCallbackAtMs = connectAtMs;
            // Push the app's current band/frequency to the rig on every connect —
            // including an automatic reconnect, which previously left the rig on
            // whatever frequency it powered up on ("no frequency set after connecting").
            // setOperationBand() no-ops if the rig isn't actually connected and has its
            // own settle delay, so a short post keeps us off the connect-callback thread
            // without racing the link coming up.
            new Handler(Looper.getMainLooper()).postDelayed(MainViewModel.this::setOperationBand, 1500);
            // (Re)start the liveness watchdog for this connection.
            startCatLivenessWatchdog();
        }

        @Override
        public void onPttChanged(boolean isOn) {

        }

        @Override
        public void onRigResponded() {
            // The rig answered with a valid frequency (changed or not) — the liveness signal.
            // onFreqChanged only fires on a change, so it can't be used here (a stable dial
            // would look dead and falsely trip the watchdog).
            markRigResponded();
        }

        @Override
        public void onFreqChanged(long freq) {
            //current frequency: %s
            ToastMessage.show(String.format(getStringFromResource(R.string.current_frequency)
                    , BaseRigOperation.getFrequencyAllInfo(freq)));
            //write frequency changes back to global variables
            // Compare the meter (wavelength) band, not the band-list index:
            // an off-plan frequency maps to OperationBand's single ad-hoc slot, so the
            // index can stay put across a real band hop (14.2 -> 7.1 MHz, both off-plan)
            // and changes on in-band moves between dials. Wavelength only changes on a
            // real band hop.
            String oldWaveLength = BaseRigOperation.getMeterFromFreq(GeneralVariables.band);
            GeneralVariables.band = freq;
            // Observing a frequency is not the same as choosing one. Adopt it as the dial
            // we COMMAND only while the CAT stream is healthy AND no explicit operator
            // selection is pending — otherwise a reading gets pushed back at the rig by
            // the reassert heartbeat and fights the operator's band selection. Two
            // measured failures: a "?;"-desync reading of 14239985 (took a 30m tap ~59s
            // and four attempts), and a healthy echo of the OLD band overwriting a tap
            // the connected-gate had dropped before it reached the wire (2026-08-04, the
            // heartbeat then re-asserted 20m against 30m taps all evening).
            // See RigDialTarget.
            if (freq == GeneralVariables.commandedBandHz) {
                // The rig confirmed the operator's selection — back to follow mode.
                GeneralVariables.operatorDialAssertedAtMs = 0L;
            }
            if (RigDialTarget.shouldAdoptAsTarget(System.currentTimeMillis(),
                    GeneralVariables.rigRejectedAtMs, freq,
                    GeneralVariables.commandedBandHz,
                    GeneralVariables.operatorDialAssertedAtMs,
                    GeneralVariables.operatorDialDeliveredAtMs)) {
                GeneralVariables.commandedBandHz = freq;
            } else {
                fileLog("rig echo ignored as command target: reported " + freq
                        + " while CAT desynced or operator selection pending;"
                        + " still asserting " + GeneralVariables.commandedBandHz);
            }
            GeneralVariables.bandListIndex = OperationBand.getIndexByFreq(freq);
            GeneralVariables.mutableBandChange.postValue(GeneralVariables.bandListIndex);
            GeneralVariables.mutableBandFreq.postValue(freq);
            String newWaveLength = BaseRigOperation.getMeterFromFreq(freq);

            // A real band hop invalidates the clear-CQ-slot occupancy history —
            // the recorded offsets belong to the old band's activity (issue #418).
            if (ft8TransmitSignal != null && !newWaveLength.equals(oldWaveLength)) {
                ft8TransmitSignal.clearBandActivity();
                // New band = new decode context: tell companion apps to wipe their
                // band + forget our replay history.
                WsjtxUdpService.INSTANCE.sendClear();
                WsjtxUdpService.INSTANCE.clearReplayCache();
            }

            // The rig reported a band change (e.g. the operator turned the dial) —
            // optionally clear the stale decodes + reset the TX target.
            if (shouldClearOnBandChange(GeneralVariables.clearOnBandModeChange,
                    oldWaveLength, newWaveLength)) {
                clearDecodesAndTarget();
            }

            databaseOpr.getAllQSLCallsigns();//read out successfully contacted callsigns

        }

        @Override
        public void onRunError(String message) {
            //rig communication error. ERROR is written atomically with the tracker stop:
            //a reply parsed while the connector still reports connected can't overwrite it.
            stopCatLivenessWatchdog(() -> setCatConnectionState(CatConnectionState.ERROR));
            ToastMessage.show(String.format(getStringFromResource(R.string.radio_communication_error)
                    , message));
        }
    };

    // ===== CAT liveness watchdog =====
    // A Bluetooth/serial CAT link can stay "connected" after the radio is powered off (the
    // BT module keeps the socket up), so the chip stayed green and frequency writes went
    // nowhere. This watchdog periodically reads the rig's frequency and, if a previously-
    // responsive rig goes quiet for too long, flips the chip to error. See CatLiveness for
    // the guard logic (never judges during TX; only arms after the first reply, so a rig
    // that doesn't echo frequency reads is never falsely marked dead).
    private static final long CAT_LIVENESS_TICK_MS = 3000;
    private Timer catLivenessTimer;
    // Arm/trip/recover state lives in the tracker (pure, unit-tested). It is armed ONLY
    // by replies parsed from the rig (BaseRig.setFreq -> onRigResponded); the app's own
    // dial pushes go through BaseRig.setCommandedFreq and never count. A trip is not
    // terminal: probing continues and the next reply flips the chip back to CONNECTED.
    private final CatLivenessTracker catLiveness =
            new CatLivenessTracker(CatLiveness.DEFAULT_TIMEOUT_MS);

    /** Record that the rig just demonstrably responded (called from onRigResponded). */
    private void markRigResponded() {
        // The rig answered after the watchdog had declared it dead: heal the chip. The
        // CONNECTED write happens under the tracker's monitor, atomic with clearing the
        // trip. Only the watchdog's own ERROR is undone here: a connector I/O error stops
        // the tracker (under the same monitor) before writing ERROR, so this can't mask a
        // real link loss.
        catLiveness.onResponse(System.currentTimeMillis(), this::isRigConnected, () -> {
            fileLog("CAT liveness: rig answered again — chip back to CONNECTED");
            setCatConnectionState(CatConnectionState.CONNECTED);
        });
    }

    private synchronized void startCatLivenessWatchdog() {
        stopCatLivenessWatchdog();
        catLiveness.start(System.currentTimeMillis());
        catLivenessTimer = new Timer("cat-liveness");
        catLivenessTimer.schedule(new TimerTask() {
            @Override
            public void run() {
                catLivenessTick();
            }
        }, CAT_LIVENESS_TICK_MS, CAT_LIVENESS_TICK_MS);
    }

    private synchronized void stopCatLivenessWatchdog() {
        stopCatLivenessWatchdog(null);
    }

    /**
     * Stop the watchdog, applying {@code then} (a chip-state write) atomically with the
     * tracker stop — see {@link CatLivenessTracker#stop(CatLivenessTracker.Transition)}.
     */
    private synchronized void stopCatLivenessWatchdog(CatLivenessTracker.Transition then) {
        if (catLivenessTimer != null) {
            catLivenessTimer.cancel();
            catLivenessTimer.purge();
            catLivenessTimer = null;
        }
        // Clear the "rig has answered" flag when the watchdog stops (disconnect, error,
        // or teardown) so hasRigRespondedToCat() can't report a stale true after the rig
        // is unplugged — the USB Diagnostics page would otherwise show "CAT Response: pass"
        // alongside "Device Found: fail". A fresh connect re-arms it in start...().
        catLiveness.stop(then);
    }

    /** One watchdog tick: probe the rig, then declare it dead if it's gone quiet too long. */
    private void catLivenessTick() {
        try {
            // Sample the wall clock once per tick so the re-arm and staleness check reason
            // about the same instant — a clock change mid-tick can't skew the comparison.
            long nowMs = System.currentTimeMillis();
            boolean connected = isRigConnected();
            // A tune counts: a keyed rig may not answer frequency reads, and a
            // long one would otherwise be declared dead mid-carrier.
            boolean transmitting = ft8TransmitSignal != null
                    && carrierLive(ft8TransmitSignal.isTransmitting(),
                            ft8TransmitSignal.isTuneWithinDeadline());
            // A trip writes ERROR under the tracker's monitor, and BEFORE this tick's probe
            // goes out: a fast reply to that probe then always finds the trip applied and
            // heals it, instead of healing first and being overwritten by a late ERROR
            // (which left the chip red with the tracker untripped, unrecoverable).
            CatLivenessTracker.Tick tick = catLiveness.tick(connected, transmitting, nowMs,
                    () -> setCatConnectionState(CatConnectionState.ERROR));
            // Actively probe (a frequency read); the reply lands in onRigResponded ->
            // markRigResponded() (onFreqChanged only fires on a change, so a stable dial
            // can't be used). On a dead-but-powered BT module the write succeeds but no
            // reply comes, so the quiet timer eventually trips. Probing continues while
            // tripped so the next reply can heal the chip.
            if (tick.probe && baseRig != null) {
                baseRig.readFreqFromRig();
            }
            if (tick.event == CatLivenessTracker.Event.TRIPPED) {
                // Watchdog stays running (see markRigResponded for the recovery path).
                fileLog("CAT liveness: no reply to freq reads for " + tick.quietMs
                        + "ms (transport still open) — chip ERROR until the rig answers");
                ToastMessage.show(String.format(
                        getStringFromResource(R.string.radio_communication_error),
                        getStringFromResource(R.string.disconnect_rig)));
            }
        } catch (Exception e) {
            // Never let a probe failure crash the timer thread; a real I/O error already
            // surfaces via onRunError(). Log the exception object (not just getMessage(),
            // which can be null) so the stack trace is preserved.
            Log.w(TAG, "cat liveness tick failed", e);
        }
    }

    //message list for signal transmission
    //public ArrayList<Ft8Message> transmitMessages = new ArrayList<>();
    //public MutableLiveData<ArrayList<Ft8Message>> mutableTransmitMessages = new MutableLiveData<>();
    public MutableLiveData<Integer> mutableTransmitMessagesCount = new MutableLiveData<>();


    public boolean deNoise = false;//suppress noise in the spectrum

    //*********variables needed for log query********************
    public boolean logListShowCallsign = false;//display format in the log query list
    public String queryKey = "";//query keyword
    public int queryFilter = 0;//filter: 0=all, 1=confirmed, 2=unconfirmed
    public MutableLiveData<Integer> mutableQueryFilter = new MutableLiveData<>();
    public ArrayList<QSLCallsignRecord> callsignRecords = new ArrayList<>();
    //public ArrayList<QSLRecordStr> qslRecords=new ArrayList<>();
    //********************************************
    //followed callsign list
    //public ArrayList<String> followCallsign = new ArrayList<>();


    //log management HTTP SERVER
    private final LogHttpServer httpServer;

    /**
     * Get the MainViewModel instance, ensuring a unique instance exists throughout the entire app lifecycle.
     *
     * @param owner ViewModelStoreOwner owner, typically an Activity or Fragment.
     * @return MainViewModel Returns a MainViewModel instance.
     */
    public static MainViewModel getInstance(ViewModelStoreOwner owner) {
        if (viewModel == null) {
            viewModel = new ViewModelProvider(owner).get(MainViewModel.class);
        }
        return viewModel;
    }

    /**
     * Nullable peek at the singleton for observers that must never boot the engine —
     * only ComposeMainActivity may create the instance. The Android Auto screens use
     * this: null means the phone UI hasn't run yet this process, and the car display
     * shows an "open the app on your phone" message instead.
     */
    @Nullable
    public static MainViewModel peekInstance() {
        return viewModel;
    }

    /**
     * The value afterDecode() must post to mutableIsDecoding (the spectrum-display
     * "decoding" marker) once a decode pass finishes. beforeListen() turns the marker
     * on at the start of every cycle, so every pass must turn it back off when done —
     * a silent slot (rawDecodeCount == 0), an all-own-echo slot (keptCount == 0), and a
     * normal slot alike. Routing all three exit paths of afterDecode() through this keeps
     * them in agreement; an early return that skipped it once left the marker stuck on.
     */
    static boolean decodingMarkerAfterPass(int rawDecodeCount, int keptCount) {
        return false;//a completed decode pass always ends the decoding state
    }

    /**
     * Get the specified message from the message list.
     *
     * @param position Position in the Mutable type list.
     * @return Returns a decoded Ft8Message object.
     */
    public Ft8Message getFt8Message(int position) {
        return Objects.requireNonNull(ft8Messages.get(position));
    }

    /**
     * MainViewModel constructor accomplishes the following:
     * 1. Create a UTC-synchronized clock. The clock is UtcTimer class, internally implemented with Timer and TimerTask. Callbacks are multi-threaded; thread safety must be considered.
     * 2. Create Mutable-type decoded message list.
     */
    //@RequiresApi(api = Build.VERSION_CODES.N)
    public MainViewModel() {

        //get configuration info.
        databaseOpr = DatabaseOpr.getInstance(GeneralVariables.getMainContext()
                , "data.db");
        // World Radio League: when an upload finds no saved logbook and the account has
        // exactly one, keep that choice. Uploads run on background threads, so write
        // synchronously rather than through the AsyncTask-based writeConfig.
        WrlApi.setLogbookIdSaver(logbookId -> {
            if (databaseOpr != null) {
                databaseOpr.writeConfigSync(
                        java.util.Collections.singletonMap("wrlLogbookId", logbookId));
            }
        });
        mutableIsDecoding.postValue(false);//decode state
        //create recording object
        hamRecorder = new HamRecorder(null);
        hamRecorder.startRecord();

        mutableIsFlexRadio.setValue(false);
        mutableIsXieguRadio.setValue(false);

        //create timer for displaying time — a 1-second (1000ms) tick, just to refresh the clock.
        utcTimer = new UtcTimer(1000, false, new OnUtcTimer() {
            @Override
            public void doHeartBeatTimer(long utc) {//clock info when not triggered

            }

            @Override
            public void doOnSecTimer(long utc) {//triggered at specified interval
                timerSec.postValue(utc);//send current UTC time
                mutableIsRecording.postValue(hamRecorder.isRunning());
                mutableHamRecordIsRunning.postValue(hamRecorder.isRunning());//send current timer state
            }
        });
        utcTimer.start();//start timer

        //synchronize time. Microsoft's NTP server
        UtcTimer.syncTime(null);

        // Seed with a snapshot, never the live ft8Messages instance. observeAsState
        // compares structurally, and every later snapshot published from
        // publishFt8MessageList() is content-equal to the live list it was copied
        // from — so a UI seeded with the live list stays pinned to it forever
        // (equal values are skipped, the state keeps the old reference) and Compose
        // ends up iterating the very list the decode thread mutates:
        // ConcurrentModificationException in buildQsoLog during recomposition.
        mutableFt8MessageList.setValue(uiSeedSnapshot(ft8Messages));

        //create listener object; callback actions handle decoding, transmitting, adding to followed callsign list, etc.
        ft8SignalListener = new FT8SignalListener(databaseOpr, new OnFt8Listen() {
            @Override
            public void beforeListen(long utc) {
                // "Clear every cycle" mode: wipe the previous slot's decodes at the very
                // start of each cycle, before decoding runs. Doing it here (rather than in
                // afterDecode) means even a silent slot — zero decodes, or everything
                // filtered out as own-TX echoes, both of which return early from
                // afterDecode — still clears, so the list only ever shows the current slot.
                // Deep decodes later in this same cycle augment the cleared list instead of
                // re-wiping it.
                if (GeneralVariables.clearDecodesEveryCycle) {
                    // The wipe is deferred to this cycle's first decodes
                    // (appendToMessageList), so the list goes straight from the old slot to
                    // the new one: clearing here left it empty until decodes arrived, and
                    // the screen flashed "No signals decoded" every slot. If last cycle's
                    // clear is still pending, that slot decoded nothing: clear now, so a
                    // silent slot still empties the list.
                    boolean clearedNow = false;
                    synchronized (ft8Messages) {
                        if (pendingClearSlotUtc != 0) {
                            ft8Messages.clear();
                            clearedNow = true;
                        }
                        // Arm the clear for THIS cycle, keyed by its slot utc. The first
                        // decode pass of this slot applies it; a straggler from the previous
                        // slot (smaller utc) is rejected in appendToMessageList, so it can't
                        // consume this cycle's clear (#976).
                        pendingClearSlotUtc = utc;
                    }
                    decodeCycleState.resetCount();
                    mutable_Decoded_Counter.postValue(0);
                    if (clearedNow) publishFt8MessageList();
                }
                // Backstop for the unkey latch. The reconnect path is the fast
                // route (~2s), but it only fires when the USB attach broadcast
                // arrives; this bounds a stuck key at one slot even if the link
                // recovered without one.
                if (!carrierLive(ft8TransmitSignal.isTransmitting(),
                        ft8TransmitSignal.isTuneWithinDeadline())) {
                    retryPendingUnkey();
                }
                mutableIsDecoding.postValue(true);
            }

            @Override
            public void afterDecode(long utc, float time_sec, int sequential
                    , ArrayList<Ft8Message> decoded, boolean isDeep) {
                if (decoded.size() == 0) {
                    // beforeListen set mutableIsDecoding=true at the start of this cycle;
                    // clear it here so a silent slot doesn't leave the spectrum-display
                    // decoding marker stuck on until the next non-empty cycle (mirrors the
                    // own-echo-only early return below).
                    // Refresh the waterfall label overlay too: a silent normal pass must
                    // clear the previous slot's labels so they aren't re-stamped onto the
                    // waterfall every cycle (worst on the fast FT4/FT2 slots). A silent deep
                    // pass keeps the normal pass's labels. See WaterfallLabelMessages.
                    decodeCycleState.labelsAfterPass(new ArrayList<>(), isDeep);
                    mutableIsDecoding.postValue(decodingMarkerAfterPass(0, 0));
                    return;//no messages decoded, don't trigger action
                }

                // Filter out own-TX loopback echoes. When the rig monitors TX audio to
                // line-out the decoder hears our own transmission and decodes it; a decode
                // whose sender is our own callsign can only be that loopback, so it must
                // not reach the message list, QSO panel, or SWL database. See
                // OwnTxEchoFilter for the rationale. The QSO panel already shows what we
                // send via its synthesized TX entry, and PSKReporter / the auto-sequence
                // already ignore own-callsign messages.
                OwnTxEchoFilter filtered = OwnTxEchoFilter.filter(decoded);
                ArrayList<Ft8Message> messages = filtered.kept;
                // This pass's per-decode DTs (seconds). Feeds both the self-syncing clock
                // (fast pass only, below) and the displayed DT (every pass), so the number
                // on screen and the correction the estimator makes are measured from
                // exactly the same samples.
                final float[] dtSamples = new float[messages.size()];
                for (int i = 0; i < messages.size(); i++) {
                    dtSamples[i] = messages.get(i).time_sec;
                }
                // Full duplex (satellite operating): our own downlink coming back
                // IS the measurement, so put the echoes the filter just dropped
                // back on screen. Strictly display — `display` feeds only the
                // message list, the waterfall labels and the decode counter, while
                // `messages` keeps feeding the auto-sequencer, the SWL/QSO
                // databases, PSKReporter, the WSJT-X broadcast and the clock-sync
                // DT samples, none of which may ever act on our own callsign. With
                // the feature off this is the same list instance as `messages`.
                // See FullDuplexMonitor.
                final ArrayList<Ft8Message> display = FullDuplexMonitor.displayList(
                        messages, filtered.echoes, GeneralVariables.fullDuplexMonitor);
                // Diagnostic for the "missing other station responses" report: record how
                // many decodes survived, how many own-echoes were dropped, and whether any
                // message addressed to us was decoded this cycle. Lets us tell "decoded but
                // mis-rendered" from "never decoded" from a pulled debug.log. Skip deep
                // passes to avoid log spam (they re-report the same cycle).
                if (!isDeep) {
                    fileLog(filtered.decodeLogLine(sequential));

                    // Self-syncing clock (opt-in): sample this slot's per-decode DTs
                    // from the fast pass only — it fires exactly once per slot with
                    // that pass's own (deduped, echo-filtered) messages. Deep/late
                    // passes re-deliver the same slot and are skipped by the isDeep
                    // gate; beginSlot() dedupes by slot utc as a second line of
                    // defense. GPS or NTP discipline owns the clock when enabled, so
                    // this stands down (and clears its state) rather than fight it.
                    if (ClockSelfSync.mayRun(GeneralVariables.autoSyncClockFromDecodes,
                            GeneralVariables.disciplineClockFromGPS,
                            GeneralVariables.disciplineClockFromNtp)) {
                        // onSlot is atomic: slot dedup/ordering + streak update under
                        // one lock, so concurrent adjacent-slot deliveries can't
                        // interleave (out-of-order slots are rejected inside).
                        Integer newDelay =
                                clockSelfSync.onSlot(utc, dtSamples, UtcTimer.delay);
                        if (newDelay != null) {
                            int oldDelay = UtcTimer.delay;
                            // Same three-way fan-out as TimeSyncSettings.apply():
                            // live timer, in-memory config mirror, and DB.
                            UtcTimer.delay = newDelay;
                            GeneralVariables.manualTimeCorrectionMs = newDelay;
                            databaseOpr.writeConfig("timeCorrectionMs",
                                    String.valueOf(newDelay), null);
                            // Status for the Time Sync screen: show the operator that
                            // auto-sync is doing the work, so they stop tapping the
                            // manual "apply suggestion" on top of it.
                            GeneralVariables.selfSyncLastStepMs = newDelay - oldDelay;
                            GeneralVariables.mutableSelfSyncApplied.postValue(UtcTimer.getSystemTime());
                            fileLog("selfSync: applied clock correction "
                                    + oldDelay + " -> " + newDelay + " ms ("
                                    + dtSamples.length + " decodes, slot utc=" + utc + ")");
                        }
                    } else {
                        // Feature off or GPS/NTP disciplining: drop any half-built
                        // confirmation streak so stale state can't act later.
                        clockSelfSync.reset();
                    }
                }
                if (messages.size() == 0) {
                    //nothing left after filtering own echoes
                    if (display.isEmpty()) {
                        // Same overlay refresh as the no-decode case: an all-filtered slot is
                        // visually silent, so clear the previous slot's labels (normal pass)
                        // rather than leaving them to be re-stamped.
                        decodeCycleState.labelsAfterPass(new ArrayList<>(), isDeep);
                        mutableIsDecoding.postValue(decodingMarkerAfterPass(decoded.size(), 0));
                        return;
                    }
                    // Full duplex, and the only thing that decoded this slot was our
                    // own signal — the normal case for a TX slot on a quiet
                    // transponder. Not a silent slot: show the echo on the list and
                    // the waterfall, then stop here. Everything below this point acts
                    // on decodes (sequencer, databases, spotting) and must not see an
                    // own-callsign message, and `messages` is empty anyway.
                    appendToMessageList(display, utc);
                    publishFt8MessageList();
                    finishDisplayPass(display, decoded.size(), isDeep);
                    resolveEchoLocations(display);
                    return;
                }

                // Diagnostic: log every CQ message so we can see what the JNI decoder
                // populates for "CQ DX" / "CQ POTA" style broadcasts.
                for (Ft8Message m : messages) {
                    if (m.checkIsCQ()) {
                        fileLog(String.format(
                                "CQ_DEBUG i3=%d n3=%d to=[%s] from=[%s] extra=[%s] modifier=[%s] msgText=[%s]",
                                m.i3, m.n3,
                                m.callsignTo, m.callsignFrom, m.extraInfo,
                                m.modifier == null ? "null" : m.modifier,
                                m.getMessageText()));
                    }
                }

                appendToMessageList(display, utc);
                publishFt8MessageList();//post an immutable snapshot so the UI recomposes immediately
                // Displayed DT. NOT the slot's raw mean (the `time_sec` argument, kept for
                // the diagnostic below): a mean is at the mercy of one late station's DT, and
                // it was re-posted on every decode pass, so the pill flashed "2.5 s off" on a
                // rig that was working stations perfectly. DecodeDtDisplay applies the same
                // robust measurement the self-syncing clock uses — MAD-rejected median per
                // slot, accumulated across that slot's passes, then the median of the last
                // few slots — and returns null when the reading hasn't meaningfully moved,
                // which is what makes the indicator sit still when the clock is right.
                Float shownDt = decodeDtDisplay.onDecodes(utc, dtSamples, UtcTimer.delay);
                if (shownDt != null && !Float.isNaN(shownDt)) {
                    mutableTimerOffset.postValue(shownDt);
                }
                if (!isDeep) {
                    // Both numbers, once per slot: a debug.log where `raw` swings while
                    // `shown` holds is the smoothing doing its job, not a drifting clock.
                    fileLog(String.format(java.util.Locale.US,
                            "DT: raw=%+.2f shown=%s n=%d",
                            time_sec,
                            decodeDtDisplay.lastPublished() == null
                                    ? "--"
                                    : String.format(java.util.Locale.US, "%+.2f",
                                            decodeDtDisplay.lastPublished()),
                            dtSamples.length));
                }


                findIncludedCallsigns(messages);//find matching messages and add to the call list

                // Clear-CQ-slot occupancy (issue #418): every kept decode (all
                // passes — deep passes see signals the fast pass missed) feeds
                // the history; a CQ idling on a now-occupied offset relocates
                // from inside this call, hold-down-paced.
                ft8TransmitSignal.recordBandActivity(messages);

                //check transmit procedure. Parse transmit procedure from message list
                //if exceeded cycle by 2 seconds, should not parse
                int autoReplyBudgetMs = Math.max(2000, GeneralVariables.lateStartTolerance);
                if (!isDeep) {//deep passes go through the evidence-only path below
                    long replyCostMs = ft8SignalListener.timeSec
                            + GeneralVariables.pttDelay
                            + GeneralVariables.transmitDelay;
                    // Sample TX state ONCE: it is read by the decision and again by the
                    // branch that words the log line, and it can flip between the two.
                    final boolean transmitting = ft8TransmitSignal.isTransmitting();
                    // Never dropped and never deferred — a decode too late to decide
                    // this cycle is parsed right now as evidence, so it can amend the
                    // over already on the air (mid-cycle swap) and inform the next
                    // one. See FastPassDisposition.
                    if (FastPassDisposition.decide(transmitting, replyCostMs, autoReplyBudgetMs)
                            == FastPassDisposition.Action.PARSE) {
                        ft8TransmitSignal.parseMessageToFunction(messages);//parse messages and process
                    } else {
                        fileLog(transmitting
                                ? "QSO: fast decode landed after key-up — parsing "
                                        + messages.size() + " msg(s) as evidence"
                                : "QSO: fast decode over reply budget (" + replyCostMs
                                        + "ms > " + autoReplyBudgetMs + "ms) — parsing as evidence");
                        ft8TransmitSignal.parseMessageToFunction(messages, true);
                    }
                }

                // Deep/subtraction/late passes routinely find replies the fast
                // pass missed; feed them to the sequencer as positive evidence
                // (advance/RR73/complete/enqueue — never no-reply counting, see
                // parseMessageToFunction(list, true)). When they land before TX
                // keys (~:29.0-:29.8 vs key-up ~:29.9) this upgrades the very
                // next transmission; when TX is already playing, the parse
                // advances the order at once and — inside the audio slack —
                // swaps the over on the air for the right message
                // (FT8TransmitSignal.shouldRestartForNewOrder). Past the slack
                // the advanced order simply keys the next cycle. Stashing these
                // for replay after key-up (the previous design) made the swap
                // unreachable and cost a full cycle per late reply.
                if (isDeep) {
                    ft8TransmitSignal.parseMessageToFunction(messages, true);
                }

                // Labels/counts follow what is on screen, so they use `display`:
                // with full duplex on, our own signal has to be stamped on the
                // waterfall too — reading its offset off the waterfall against the
                // TX marker is how the operator measures transponder drift.
                finishDisplayPass(display, decoded.size(), isDeep);


                // A fresh task per dispatch, bound to *this* pass's messages. slot N's
                // late/deep pass and slot N+1's early pass enter afterDecode concurrently
                // (#398, same reason ft8Messages/decodeCycleState are synchronized above):
                // a single shared Runnable whose `messages` field is overwritten per call
                // and re-submitted to the pool loses one pass's list — that pass's QTH
                // lookup (country/grid flags) and Needed-DX alerts are silently dropped,
                // and two pool workers race on the one non-volatile field.
                // Guard against the ViewModel-teardown race: a late deep-decode
                // pass can deliver here after onCleared() shut the pool down,
                // and a raw execute() on a terminated pool throws
                // RejectedExecutionException on this decode thread (crash).
                SafeExecutor.tryExecute(getQTHThreadPool,
                        new GetQTHRunnable(MainViewModel.this, messages));//query location via thread pool
                resolveEchoLocations(display);

                if (GeneralVariables.saveSWLMessage) {
                    databaseOpr.writeMessage(messages);//write SWL messages to database
                }
                //check QSO of SWL, and save to the QSO list in SWLQSOTable
                if (GeneralVariables.saveSWL_QSO) {
                    // findSwlQso scans the "all messages" list with index-based backward
                    // loops (checkPart1/checkPart2: for i = size()-1 .. 0, get(i)). Passing
                    // the live ft8Messages let it iterate off-lock while a concurrent decode
                    // pass (slot N's late/deep pass vs slot N+1's early pass, #398) held
                    // synchronized(ft8Messages) running addAll + trimToMessageCount's
                    // remove(0), shrinking the list mid-scan -> IndexOutOfBoundsException on
                    // the decode thread. Scan a snapshot copied under the same monitor the
                    // writers use (mirrors publishFt8MessageList). The freshly decoded
                    // `messages` were appended to ft8Messages under lock above, so they are
                    // already in this snapshot and QSO detection is unchanged.
                    final ArrayList<Ft8Message> allMessagesSnapshot;
                    synchronized (ft8Messages) {
                        // Own-TX echoes sit in ft8Messages once full duplex has been
                        // on (display only) — and they stay there after it is turned
                        // off, for as long as the list keeps them. findSwlQso pairs a
                        // station's messages into a logged QSO, so leaving ours in
                        // would let it "hear" us working ourselves and write that to
                        // the SWL QSO table. Strip by what the list holds, never by
                        // the live toggle. With no echoes present this is the same
                        // snapshot the scan always saw.
                        allMessagesSnapshot = FullDuplexMonitor.withoutOwnEchoes(ft8Messages);
                    }
                    swlQsoList.findSwlQso(messages, allMessagesSnapshot, new SWLQsoList.OnFoundSwlQso() {
                        @Override
                        public void doFound(QSLRecord record) {
                            databaseOpr.addSWL_QSO(record);//save SWL QSO to database
                            ToastMessage.show(record.swlQSOInfo());
                        }
                    });
                }
                //find callsign-to-grid mapping from the list and add to the table
                getCallsignAndGrid(messages);

                //upload decoded spots to PSKReporter
                PskReporterSender.INSTANCE.enqueue(messages);

                //broadcast decodes over the WSJT-X UDP interface
                broadcastWsjtxDecodes(messages);
            }
        });

        ft8SignalListener.setOnWaveDataListener(new FT8SignalListener.OnWaveDataListener() {
            @Override
            public void getVoiceData(int duration, boolean afterDoneRemove, OnGetVoiceDataDone getVoiceDataDone) {
                hamRecorder.getVoiceData(duration, afterDoneRemove, getVoiceDataDone);
            }
        });


        ft8SignalListener.startListen();

        //start PSKReporter spot upload sender
        PskReporterSender.INSTANCE.start();

        //spectrum listener object
        spectrumListener = new SpectrumListener(hamRecorder);


        //create transmit object; callbacks: before transmit, after transmit, after QSL success.
        ft8TransmitSignal = new FT8TransmitSignal(databaseOpr, new OnDoTransmitted() {
            private boolean needControlSco() {//determine whether SCO needs to be enabled based on control mode
                return ScoPolicy.needControlSco(GeneralVariables.connectMode,
                        GeneralVariables.controlMode,
                        baseRig != null,
                        baseRig != null && baseRig.supportWaveOverCAT());
            }

            // Whether the FT8 over's / the tune carrier's beginKeying() actually
            // paused RX capture, so its endKeying() only resumes what it paused
            // (see shouldPauseRxCaptureForTx's javadoc for why/when). One flag
            // per keying source: arming TX only *requests* a tune stop, so the
            // tune's endKeying() can run after the over's beginKeying(), and a
            // single shared flag would let one consume the other's pause.
            private volatile boolean rxPausedForOver = false;
            private volatile boolean rxPausedForTune = false;

            /**
             * Assert PTT (+ pause SCO) through the configured control path. Shared
             * by the FT8 TX path and the tune carrier (issue #408) so the
             * CAT/RTS/DTR branching lives in one place; with no control path
             * (VOX), this is a no-op and the audio itself keys the rig.
             */
            private void beginKeying(boolean tune) {
                boolean keysViaControlPath = GeneralVariables.controlMode == ControlMode.CAT
                        || GeneralVariables.controlMode == ControlMode.RTS
                        || GeneralVariables.controlMode == ControlMode.DTR;
                // Two different questions (Copilot review on #790):
                //  - needControlSco(): is this a Bluetooth RIG whose TX audio must
                //    not ride SCO? That decides whether the TX path may steer
                //    Default output to the rig's A2DP. It is true for Bluetooth +
                //    VOX too — VOX leaves SCO up, so its media stream is on the
                //    SCO route and needs the steering just as much. A USB/network
                //    rig with a Bluetooth headset picked as its mic also holds a
                //    SCO link of ours, but its audio belongs on the rig: false.
                //  - control-path keying with a rig: the only case that pauses
                //    SCO around PTT (the pre-existing condition, unchanged).
                // keyDown() takes the snapshot BEFORE it stops SCO — the TX worker
                // reads it after the PTT settle delay, when the tracker has already
                // been told to drop the link — and that order lives in TxScoLatch
                // so it is the tested one.
                boolean bluetoothRigTx = needControlSco();
                txScoLatch.keyDown(
                        bluetoothRigTx,
                        keysViaControlPath && baseRig != null && bluetoothRigTx,
                        MainViewModel.this::isScoLinkUpOrPending,
                        MainViewModel.this::routedScoInputAddress,
                        MainViewModel.this::stopSco);
                if (keysViaControlPath && baseRig != null) {
                    // Arm before the write, not after: if setPTT throws or the
                    // process dies mid-key, we still recorded that the rig may
                    // be keyed and the next reconnect settles it.
                    pttSafetyLatch.onKeyed();
                    baseRig.setPTT(true);
                }

                // Last, so nothing above can throw between the pause and the
                // caller's matching endKeying(): the TX audio itself only opens
                // after the PTT settle delay, still well after this.
                boolean pause = hamRecorder != null && shouldPauseRxCaptureForTx(
                        isQmxRig(baseRig),
                        hamRecorder.isMicSource(),
                        hamRecorder.getMicRecorder().isUsingUsbDirect(),
                        GeneralVariables.usbAudioInputVendorId,
                        GeneralVariables.usbAudioInputProductId,
                        GeneralVariables.usbAudioOutputVendorId,
                        GeneralVariables.usbAudioOutputProductId);
                if (pause) {
                    hamRecorder.pauseForTx();
                }
                if (tune) {
                    rxPausedForTune = pause;
                } else {
                    rxPausedForOver = pause;
                }
            }

            /** Release PTT (+ restore SCO); counterpart of {@link #beginKeying(boolean)}. */
            private void endKeying(boolean tune) {
                if (GeneralVariables.controlMode == ControlMode.CAT
                        || GeneralVariables.controlMode == ControlMode.RTS
                        || GeneralVariables.controlMode == ControlMode.DTR) {
                    if (baseRig != null) {
                        baseRig.setPTT(false);
                        // Only a confirmed write clears the latch. A PTT-off issued
                        // at a port that has already gone away leaves the rig keyed,
                        // so keep the debt and let retryPendingUnkey() settle it when
                        // the link is back.
                        pttSafetyLatch.onUnkeyAttempted(lastPttWriteReachedRig());
                        //if (GeneralVariables.connectMode != ConnectMode.NETWORK) startSco();
                        if (needControlSco()) startSco();
                    }
                }
                // The post-TX restart has been requested; the next over takes a
                // fresh snapshot in beginKeying().
                txScoLatch.keyUp();

                boolean paused;
                if (tune) {
                    paused = rxPausedForTune;
                    rxPausedForTune = false;
                } else {
                    paused = rxPausedForOver;
                    rxPausedForOver = false;
                }
                if (paused) {
                    hamRecorder.resumeAfterTx();
                }
            }

            @Override
            public void onBeforeTransmit(Ft8Message message, int functionOder) {
                beginKeying(false);
                if (ft8TransmitSignal.isActivated()) {
                    GeneralVariables.transmitMessages.add(message);
                    //mutableTransmitMessages.postValue(GeneralVariables.transmitMessages);
                    mutableTransmitMessagesCount.postValue(1);
                }
            }

            @Override
            public void onAfterTransmit(Ft8Message message, int functionOder) {
                endKeying(false);
            }

            @Override
            public void onTuneKeyDown() {
                beginKeying(true);
            }

            @Override
            public void onTuneKeyUp() {
                endKeying(true);
            }

            @Override
            public void onTransmitByWifi(Ft8Message msg) {
                if (GeneralVariables.connectMode == ConnectMode.NETWORK) {
                    if (baseRig != null) {
                        if (baseRig.isConnected()) {
                            //send network data packets via thread pool. A fresh task per
                            //dispatch (not a shared, per-call-mutated instance) so a re-entrant
                            //transmit/tune can't race the baseRig/message fields on the pool.
                            SafeExecutor.tryExecute(sendWaveDataThreadPool,
                                    new SendWaveDataRunnable(baseRig, msg));
                        }
                    }
                }
            }

            //2023-08-16 Modified by DS1UFX (based on v0.9), for (tr)uSDX audio over CAT support.
            @Override
            public boolean supportTransmitOverCAT() {
                if (GeneralVariables.controlMode != ControlMode.CAT) {
                    return false;
                }
                if (baseRig == null) {
                    return false;
                }
                if (!baseRig.isConnected() || !baseRig.supportWaveOverCAT()) {
                    return false;
                }
                return true;
            }

            @Override
            public void onTransmitOverCAT(Ft8Message msg) {//send audio message via CAT
                if (!supportTransmitOverCAT()) {
                    return;
                }
                SafeExecutor.tryExecute(sendWaveDataThreadPool,
                        new SendWaveDataRunnable(baseRig, msg));
            }

            @Override
            public boolean supportQmxCatTones() {
                return GeneralVariables.qmxCatTones
                        && GeneralVariables.controlMode == ControlMode.CAT
                        && baseRig instanceof HamlibRig
                        && ((HamlibRig) baseRig).isQmx()
                        && baseRig.isConnected()
                        && baseRig.getConnector() != null;
            }

            @Override
            public void sendQmxCatCommand(String command) {
                BaseRig rig = baseRig;
                if (rig == null || rig.getConnector() == null) return;
                rig.getConnector().sendData(
                        command.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }

        }, new OnTransmitSuccess() {//when QSO is successful
            @Override
            public void doAfterTransmit(QSLRecord qslRecord) {
                // Upload to third-party services only once the QSLTable row exists:
                // markQsoSynced UPDATEs that row, so an upload finishing before the async
                // insert lands would mark nothing, and the next catch-up sync would send the
                // contact again.
                databaseOpr.addQSL_Callsign(qslRecord, () -> {
                    // record to third-party service; may take some time
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            boolean cloudlogOk = false;
                            boolean qrzOk = false;
                            boolean wrlOk = false;
                            if (GeneralVariables.enableCloudlog){
                                StringBuilder why = new StringBuilder();
                                cloudlogOk = ThirdPartyService.UploadToCloudLog(qslRecord, why);
                                if (!cloudlogOk) {
                                    // Say why on screen, not just in debug.log: a Station ID
                                    // from the wrong Wavelog user passes Test Connection and
                                    // then rejects every QSO with no visible symptom. Only
                                    // server rejections toast; no-signal stays queued.
                                    CloudlogFailureHint.showCloudlogRejectionToast(why.toString());
                                }
                            }
                            if (GeneralVariables.enableQRZ){
                                qrzOk = ThirdPartyService.UploadToQRZ(qslRecord);
                            }
                            if (GeneralVariables.enableWRL){
                                wrlOk = ThirdPartyService.UploadToWrl(qslRecord);
                            }
                            if (databaseOpr != null && (cloudlogOk || qrzOk || wrlOk)) {
                                ThirdPartyService.markQsoSynced(
                                        databaseOpr.getDb(), qslRecord, cloudlogOk, qrzOk, wrlOk);
                            }
                        }
                    }).start();
                });

                // QSO-complete alert (opt-in). Fires once per logged contact.
                dxAlertNotifier.notifyQsoComplete(qslRecord);

                // broadcast the logged QSO over the WSJT-X UDP interface
                broadcastWsjtxQso(qslRecord);


                if (qslRecord.getToCallsign() != null) {//add successfully contacted zone to zone list
                    GeneralVariables.callsignDatabase.getCallsignInformation(qslRecord.getToCallsign()
                            , new OnAfterQueryCallsignLocation() {
                                @Override
                                public void doOnAfterQueryCallsignLocation(CallsignInfo callsignInfo) {
                                    GeneralVariables.addDxcc(callsignInfo.DXCC);
                                    GeneralVariables.addItuZone(callsignInfo.ITUZone);
                                    GeneralVariables.addCqZone(callsignInfo.CQZone);
                                }
                            });
                }
            }
        });


        // Let the transmitter hold key-up while this slot's fast decode is still running,
        // so a busy band answers callers in the right cycle instead of one late.
        // See FastDecodeGate.
        ft8TransmitSignal.setFastDecodeGate(ft8SignalListener.getFastDecodeGate());

        //create meter protection controller (ALC auto-volume + SWR halt)
        meterProtectionController = new MeterProtectionController();
        meterProtectionController.setTransmitSignal(ft8TransmitSignal);
        ft8TransmitSignal.setMeterProtectionController(meterProtectionController);

        // Voice assistant: TTS must never leak into a transmission (it would be
        // mixed into the rig audio and go out over the air — see the TX audio
        // hazards in AGENTS.md). Two layers: the announcer refuses to start an
        // utterance while isTransmitting(), and this observer hard-stops any
        // in-flight speech the instant TX begins. observeForever is safe here:
        // the ViewModel constructor runs on the main thread (setValue above),
        // and both objects live for the whole process.
        {
            final com.k1af.ft8af.voice.VoiceAnnouncer announcer =
                    dxAlertNotifier.getVoiceAnnouncer();
            announcer.setTransmitGate(
                    () -> ft8TransmitSignal != null && ft8TransmitSignal.isTransmitting());
            ft8TransmitSignal.mutableIsTransmitting.observeForever(transmitting -> {
                if (Boolean.TRUE.equals(transmitting)) {
                    announcer.stopNow();
                }
            });
        }

        //bring up the WSJT-X UDP interface (status provider + inbound request handlers)
        setupWsjtxUdp();

        //open HTTP SERVER
        httpServer = new LogHttpServer(this, LogHttpServer.DEFAULT_PORT);
        try {
            httpServer.start();
        } catch (IOException e) {
            Log.e(TAG, "http server error:" + e.getMessage());
        }
    }

    public void setTransmitIsFreeText(boolean isFreeText) {
        if (ft8TransmitSignal != null) {
            ft8TransmitSignal.setTransmitFreeText(isFreeText);
        }
    }

    public boolean getTransitIsFreeText() {
        if (ft8TransmitSignal != null) {
            return ft8TransmitSignal.isTransmitFreeText();
        }
        return false;
    }


    /**
     * Find matching messages and add to the call list.
     *
     * @param messages Messages
     */
    private synchronized void findIncludedCallsigns(ArrayList<Ft8Message> messages) {
        Log.d(TAG, "findIncludedCallsigns: searching for followed callsigns");
        if (ft8TransmitSignal.isActivated() && ft8TransmitSignal.sequential != UtcTimer.getNowSequential()) {
            return;
        }
        int count = 0;
        for (Ft8Message msg : messages) {
            //related to my callsign, related to followed callsigns
            //if (msg.getCallsignFrom().equals(GeneralVariables.myCallsign)
            if (GeneralVariables.checkIsMyCallsign(msg.getCallsignFrom())
                    //|| msg.getCallsignTo().equals(GeneralVariables.myCallsign)
                    || GeneralVariables.checkIsMyCallsign(msg.getCallsignTo())
                    || GeneralVariables.callsignInFollow(msg.getCallsignFrom())
                    || (msg.getCallsignTo() != null && GeneralVariables.callsignInFollow(msg.getCallsignTo()))
                    || (GeneralVariables.autoFollowCQ
                    && FT8TransmitSignal.invitesAutoCall(msg, GeneralVariables.treat73AsCQ))) {//is CQ (or 73, if opted in) and auto-follow CQ is enabled
                //check if the callsign has not been previously contacted
                msg.isQSL_Callsign = GeneralVariables.checkQSLCallsign(msg.getCallsignFrom());
                if (!GeneralVariables.checkIsExcludeCallsign(msg.callsignFrom)) {//only add to list if not in excluded callsign prefix list
                    count++;
                    GeneralVariables.transmitMessages.add(msg);
                }
            }
        }
        GeneralVariables.trimToMessageCount(GeneralVariables.transmitMessages);//remove excess messages
        //mutableTransmitMessages.postValue(GeneralVariables.transmitMessages);
        mutableTransmitMessagesCount.postValue(count);
    }

    /**
     * Clear the transmit message list.
     */
    public void clearTransmittingMessage() {
        GeneralVariables.transmitMessages.clear();
        mutableTransmitMessagesCount.postValue(0);
    }


    /**
     * Find the callsign-to-grid mapping from the message list.
     *
     * @param messages Message list
     */
    private void getCallsignAndGrid(ArrayList<Ft8Message> messages) {
        for (Ft8Message msg : messages) {
            if (GeneralVariables.checkFun1(msg.extraInfo)) {//check if it's a grid
                //if not in the memory table, or inconsistent, write to database
                if (!GeneralVariables.getCallsignHasGrid(msg.getCallsignFrom(), msg.maidenGrid)) {
                    databaseOpr.addCallsignQTH(msg.getCallsignFrom(), msg.maidenGrid);//write to database
                }
                GeneralVariables.addCallsignAndGrid(msg.getCallsignFrom(), msg.maidenGrid);
            }
        }
    }

    /**
     * Clear the message list.
     */
    public void clearFt8MessageList() {
        synchronized (ft8Messages) {
            ft8Messages.clear();
        }
        decodeCycleState.resetCount();
        mutable_Decoded_Counter.postValue(0);
        publishFt8MessageList();
    }

    /**
     * Whether a band change should wipe the decode list and reset the TX target.
     * True only when the auto-clear option is on AND the meter (wavelength) band
     * actually changed, so a no-op band re-select or a small in-band dial report from
     * the rig doesn't clear. Compares wavelength rather than the band-list index
     * because {@link OperationBand#getIndexByFreq} reuses one ad-hoc slot for every
     * off-plan frequency, so the index doesn't track the band. Pure decision logic,
     * unit-tested without the Android runtime.
     */
    public static boolean shouldClearOnBandChange(boolean enabled, String oldWaveLength, String newWaveLength) {
        return enabled && !java.util.Objects.equals(oldWaveLength, newWaveLength);
    }

    /**
     * Copy used to seed {@code mutableFt8MessageList} — the UI must never be
     * handed the live {@code ft8Messages} instance. Because observeAsState
     * compares structurally and every snapshot published later is content-equal
     * to the live list it was copied from, a UI seeded with the live list keeps
     * that reference forever (equal writes are skipped) and Compose iterates the
     * very list the decode thread mutates — ConcurrentModificationException
     * during recomposition. Package-visible for testing.
     */
    static ArrayList<Ft8Message> uiSeedSnapshot(ArrayList<Ft8Message> live) {
        return new ArrayList<>(live);
    }

    /**
     * Bounds-checked, lock-guarded read of the live {@link #ft8Messages} decode
     * list; returns {@code null} when {@code position} is out of range.
     *
     * <p>UI item-click handlers (e.g. the Grid Tracker calling list) turn a
     * RecyclerView row into a position and then index the live list on the main
     * thread. The decode thread mutates {@code ft8Messages} — {@code addAll} plus
     * {@link GeneralVariables#trimToMessageCount} ({@code remove(0)}) and
     * {@code clear()} — under {@code synchronized (ft8Messages)}. A main-thread
     * {@code size()}-check-then-{@code get(pos)} is therefore not atomic: a
     * concurrent {@code remove(0)}/{@code clear()} landing between the two steps
     * throws {@link IndexOutOfBoundsException} on the UI thread (an uncaught,
     * whole-app crash), and a {@code remove(0)} that merely shifts indices makes
     * an in-bounds {@code get} return the wrong station. Reading under the
     * writers' monitor makes the check-and-get atomic. Package-visible for
     * testing.
     */
    @Nullable
    static Ft8Message messageAt(ArrayList<Ft8Message> list, int position) {
        synchronized (list) {
            if (position < 0 || position >= list.size()) {
                return null;
            }
            return list.get(position);
        }
    }

    /**
     * Safe accessor for a decoded message by list position for main-thread UI
     * callers; {@code null} if the position is no longer valid. See
     * {@link #messageAt(ArrayList, int)} for why the lock is required.
     */
    @Nullable
    public Ft8Message getFt8MessageAtOrNull(int position) {
        return messageAt(ft8Messages, position);
    }

    /**
     * Wipe the now-stale decode list and reset the TX target to CQ after a band or
     * mode change, so the decode screen and TX target reflect the new band/mode
     * instead of leftover spots from the old one (tester request). Callers gate this
     * on {@link GeneralVariables#clearOnBandModeChange} and on an actual change.
     */
    public void clearDecodesAndTarget() {
        clearFt8MessageList();
        if (ft8TransmitSignal != null && !ft8TransmitSignal.isTransmitting()) {
            ft8TransmitSignal.resetToCQ();
        }
    }

    /**
     * Append one decode pass's messages to the displayed list, trimming it back
     * to the display cap under the same lock.
     *
     * <p>"Clear every cycle" mode arms a clear for the new cycle's slot utc in
     * {@code beforeListen} (start of the cycle); the first pass OF THAT SLOT applies
     * it, wiping the old slot and adding the new one under the same lock, so the UI
     * never sees an empty list in between. A straggling late/deep pass from the
     * previous slot carries the older slot utc and is rejected by
     * {@link #shouldApplyPendingClear}, so it augments the slot already shown rather
     * than consuming the next slot's clear (#976). The excess-trim must hold the same
     * monitor: it removes from the list, and an unguarded removal can race the
     * snapshot copy in {@link #publishFt8MessageList()}.
     *
     * @param messages the pass's display list — with full duplex on this includes
     *                 our own transmission's echoes, which is why nothing else in
     *                 the decode pipeline is fed from it (see
     *                 {@link FullDuplexMonitor})
     * @param slotUtc  the utc of the slot this pass decoded (matches the
     *                 {@code beforeListen} utc for the same slot)
     */
    private void appendToMessageList(ArrayList<Ft8Message> messages, long slotUtc) {
        synchronized (ft8Messages) {
            // Apply the deferred "clear every cycle" wipe only for the slot it was armed
            // for (or a newer one). A straggling late/deep pass from an earlier slot
            // (slotUtc < pendingClearSlotUtc) must NOT consume it, or the next real pass
            // of this slot would append onto the previous slot's decodes (#976).
            if (shouldApplyPendingClear(pendingClearSlotUtc, slotUtc)) {
                pendingClearSlotUtc = 0;
                if (GeneralVariables.clearDecodesEveryCycle) ft8Messages.clear();
            }
            ft8Messages.addAll(messages);
            //remove excess messages; FT8CN limits the total displayable messages
            GeneralVariables.trimToMessageCount(ft8Messages);
        }
    }

    /**
     * Whether a decode pass delivering slot {@code passSlotUtc} should apply (and
     * consume) a "clear every cycle" wipe armed for slot {@code pendingClearSlotUtc}.
     * True only when a clear is pending ({@code != 0}) and the pass belongs to the
     * armed cycle or a newer one. A straggler from an earlier slot
     * ({@code passSlotUtc < pendingClearSlotUtc}) returns false, so it can't consume
     * the next slot's clear. Pure decision logic, unit-tested without the Android
     * runtime.
     */
    static boolean shouldApplyPendingClear(long pendingClearSlotUtc, long passSlotUtc) {
        return pendingClearSlotUtc != 0 && passSlotUtc >= pendingClearSlotUtc;
    }

    /**
     * The per-pass display bookkeeping that follows what is on screen: the
     * waterfall labels, the running decode count, the spectrum decoding marker
     * and the UI's total-count notification. Shared by the normal path and the
     * full-duplex echo-only path so the two cannot drift.
     *
     * @param display        what this pass put on screen
     * @param rawDecodeCount how many decodes the pass produced before filtering
     */
    private void finishDisplayPass(ArrayList<Ft8Message> display, int rawDecodeCount,
                                   boolean isDeep) {
        decodeCycleState.labelsAfterPass(display, isDeep);
        // Take the count from the same atomic update we made, not a re-read of
        // shared state a concurrently-delivering pass may have advanced since.
        int countAfterPass = decodeCycleState.countAfterPass(display.size(), isDeep);
        //decode state, triggers marker action in spectrum display
        mutableIsDecoding.postValue(decodingMarkerAfterPass(rawDecodeCount, display.size()));
        //this variable also notifies message list changes
        mutable_Decoded_Counter.postValue(countAfterPass);
    }

    /**
     * Resolve country/continent for the own-TX echoes in a full-duplex display
     * list, so their rows render like every other decode. Deliberately separate
     * from {@link GetQTHRunnable}: that task also fires Needed-DX alerts, and our
     * own callsign must never raise one. No-op when the list carries no echoes.
     */
    private void resolveEchoLocations(ArrayList<Ft8Message> display) {
        final ArrayList<Ft8Message> echoes = FullDuplexMonitor.onlyOwnEchoes(display);
        if (echoes.isEmpty()) return;
        SafeExecutor.tryExecute(getQTHThreadPool, () -> {
            CallsignDatabase.getMessagesLocation(
                    GeneralVariables.callsignDatabase.getDb(), echoes);
            publishFt8MessageList();
        });
    }

    /**
     * Whether a tapped decode row is our own transmission. Checks the echo tag
     * first — set by {@link OwnTxEchoFilter} on the one path that decides "this
     * is us" — and falls back to the same callsign test that filter uses, so a
     * compound or hashed call (K1AF/P echoing as {@code K1AF}) is caught the
     * way a raw {@code equalsIgnoreCase(myCallsign)} would not.
     */
    static boolean isOurOwnRow(Ft8Message message) {
        return message.isOwnEcho
                || GeneralVariables.checkIsMyCallsign(message.getCallsignFrom());
    }

    /**
     * Publish the current decode list to the UI as a fresh snapshot.
     *
     * <p>The Compose decode screen observes {@link #mutableFt8MessageList} with
     * structural equality. Re-posting the live {@link #ft8Messages} instance after
     * mutating it in place is a no-op for recomposition — Compose is handed the same
     * object it already holds, sees no change, and the UI only refreshes when some
     * unrelated state (the 1 Hz clock) happens to trigger a recompose, up to a second
     * later. That lag is what made the Clear button feel dead: you tapped it and
     * nothing happened until the next clock tick. Posting a defensive copy gives
     * Compose a structurally distinct value, so the list updates immediately.
     */
    public void publishFt8MessageList() {
        final ArrayList<Ft8Message> snapshot;
        synchronized (ft8Messages) {
            snapshot = new ArrayList<>(ft8Messages);
        }
        mutableFt8MessageList.postValue(snapshot);
    }


    /**
     * Delete a single file
     *
     * @param fileName the filename of the file to delete
     */
    public static void deleteFile(String fileName) {
        File file = new File(fileName);
        // If the file at the given path exists and is a file, delete it directly
        if (file.exists() && file.isFile()) {
            file.delete();
        }
    }

    /**
     * Add a callsign to the followed callsign list
     *
     * @param callsign the callsign
     */
    public void addFollowCallsign(String callsign) {
        if (!GeneralVariables.followCallsign.contains(callsign)) {
            GeneralVariables.followCallsign.add(callsign);
            databaseOpr.addFollowCallsign(callsign);
        }
    }


    /**
     * Start calling the station that sent {@code message} (e.g. a station calling CQ).
     * This is the single entry point shared by the decode-list row tap and the
     * QsoSheet "Call" button: it follows the callsign, activates TX if idle, sets up
     * the QSO sequence, and requests an immediate transmit (which fires this slot if
     * we are still inside the late-start window, otherwise at the next matching slot).
     *
     * @param message the decoded message whose sender we want to call
     */
    public void callStation(Ft8Message message) {
        if (message == null || ft8TransmitSignal == null) {
            return;
        }
        // Don't hijack an in-progress transmission, and ignore rows with no usable
        // sender or our own decoded callsign (avoids accidentally "calling" ourselves).
        if (ft8TransmitSignal.isTransmitting()) {
            return;
        }
        String from = message.callsignFrom;
        if (from == null || from.trim().isEmpty() || isOurOwnRow(message)) {
            return;
        }

        addFollowCallsign(from);
        if (!ft8TransmitSignal.isActivated()) {
            ft8TransmitSignal.setActivated(true);
            GeneralVariables.transmitMessages.add(message);
            GeneralVariables.resetLaunchSupervision();
        }
        // Tapping a decode works one specific station: mark this run as a single
        // QSO so it stops after completion instead of idling on CQ — unless Hunt
        // or Auto-CQ after QSO is enabled. (Must come after setActivated(true),
        // which clears the flag on its deactivation path.)
        ft8TransmitSignal.beginSingleQso();
        // When the tapped message is directed at us (someone answering our CQ),
        // auto-derive the function order so we reply with RPT (order 2) instead
        // of grid (order 1). For messages not directed at us (we're initiating),
        // start at order 1 as before.
        int order = callStationOrder(message.getCallsignTo());
        ft8TransmitSignal.setTransmit(
                message.getFromCallTransmitCallsign(),
                order,
                message.extraInfo);
        ft8TransmitSignal.transmitNow();
    }

    // --- Voice assistant --------------------------------------------------------

    /**
     * Whether FT8 RX currently holds an Android audio-capture session (system
     * mic or Android-routed USB input). The voice-command push-to-talk button
     * is disabled while true: a SpeechRecognizer would fight our capture under
     * Android's concurrent-capture rules. False for direct-libusb USB audio
     * and LAN audio sources, where the capture stack is free.
     */
    public boolean isPhoneMicInUse() {
        return hamRecorder != null && hamRecorder.isPhoneMicInUse();
    }

    /** The voice announcer (TTS), for the command button's spoken echo. */
    public com.k1af.ft8af.voice.VoiceAnnouncer getVoiceAnnouncer() {
        return dxAlertNotifier.getVoiceAnnouncer();
    }

    /**
     * "Answer" voice command: call the best current candidate — the newest
     * decode addressed to me, else the caller-queue head's newest decode
     * (selection logic in {@link com.k1af.ft8af.voice.VoiceAnswerSelector}).
     *
     * @return the callsign being answered, or null when there was no candidate
     *         (the spoken/toast feedback branches on this)
     */
    public String voiceAnswerBestCaller() {
        if (ft8TransmitSignal == null) return null;
        ArrayList<Ft8Message> snapshot;
        synchronized (ft8Messages) {
            snapshot = new ArrayList<>(ft8Messages);
        }
        ArrayList<com.k1af.ft8af.ft8transmit.QueuedCaller> queue =
                ft8TransmitSignal.mutableCallerQueue.getValue();
        String queueHead = (queue != null && !queue.isEmpty()) ? queue.get(0).callsign : null;

        Ft8Message target = com.k1af.ft8af.voice.VoiceAnswerSelector.pick(
                snapshot,
                m -> GeneralVariables.checkIsMyCallsign(m.getCallsignTo()),
                Ft8Message::getCallsignFrom,
                queueHead);
        if (target == null) return null;
        // callStation guards against TX-in-progress, empty sender, and own call.
        callStation(target);
        return target.getCallsignFrom();
    }

    // --- WSJT-X UDP interface -------------------------------------------------

    /**
     * Wire the WSJT-X UDP service to this ViewModel's state + transmit path, then
     * (re)bind from the persisted settings. Called once after the transmit signal
     * is created; the Settings screen calls {@link WsjtxUdpService#reload()}
     * directly when the operator changes the options.
     */
    private void setupWsjtxUdp() {
        WsjtxUdpService svc = WsjtxUdpService.INSTANCE;
        svc.statusProvider = this::buildWsjtxStatus;
        svc.onReply = this::handleWsjtxReply;
        svc.onHaltTx = (autoOnly) -> {
            if (ft8TransmitSignal != null) {
                ft8TransmitSignal.setTransmitting(false);
                ft8TransmitSignal.setActivated(false);
            }
        };
        svc.onFreeText = this::handleWsjtxFreeText;
        svc.onReplay = () -> { /* decodes are re-sent inside the service */ };
        svc.reload();
    }

    /** Build a WSJT-X Status snapshot from current state (called ~1 Hz). */
    private WsjtxCodec.Status buildWsjtxStatus() {
        boolean transmitting = ft8TransmitSignal != null && ft8TransmitSignal.isTransmitting();
        boolean txEnabled = ft8TransmitSignal != null && ft8TransmitSignal.isActivated();
        boolean decoding = Boolean.TRUE.equals(mutableIsDecoding.getValue());
        String myGrid = GeneralVariables.getMyMaidenheadGrid();
        if (myGrid == null) myGrid = "";
        String mode = ModeProfile.fromId(GeneralVariables.operatingMode).displayName;
        int baseFreq = Math.max(0, (int) GeneralVariables.getBaseFrequency());
        return new WsjtxCodec.Status(
                GeneralVariables.band,       // dial frequency (Hz)
                mode,
                "",                           // dx call
                "",                           // report
                mode,                         // tx mode
                txEnabled,
                transmitting,
                decoding,
                baseFreq,                     // rx df
                baseFreq,                     // tx df
                GeneralVariables.myCallsign,  // de call
                myGrid,                       // de grid
                "",                           // dx grid
                false,                        // tx watchdog
                "",                           // sub mode
                false,                        // fast mode
                0,                            // special op mode
                0xFFFFFFFF,                   // freq tolerance (u32 max)
                15,                           // T/R period (s)
                "Default",                    // config name
                "");                          // tx message
    }

    /** Broadcast a slot's decodes as WSJT-X Decode messages. */
    private void broadcastWsjtxDecodes(ArrayList<Ft8Message> messages) {
        WsjtxUdpService svc = WsjtxUdpService.INSTANCE;
        if (!svc.getEnabled()) {
            return;
        }
        for (Ft8Message m : messages) {
            String text = m.getMessageText();
            if (text == null) {
                text = "";
            }
            int timeMs = (int) (m.utcTime % 86_400_000L);
            int snr = m.hasSnr() ? m.snr : 0;
            int df = Math.max(0, (int) m.freq_hz);
            String mode = ModeProfile.fromId(m.signalFormat).displayName;
            svc.sendDecode(new WsjtxCodec.Decode(
                    true, timeMs, snr, (double) m.time_sec, df, mode, text, false, false));
        }
    }

    /** Broadcast a logged QSO as WSJT-X QSO-Logged + Logged-ADIF messages. */
    private void broadcastWsjtxQso(QSLRecord r) {
        WsjtxUdpService svc = WsjtxUdpService.INSTANCE;
        if (!svc.getEnabled()) {
            return;
        }
        long txFreq = r.getBandFreq() + Math.max(0, r.getWavFrequency());
        WsjtxCodec.QsoLogged q = new WsjtxCodec.QsoLogged(
                WsjtxCodec.DateTime.fromAdif(r.getQso_date_off(), r.getTime_off()),
                nz(r.getToCallsign()),
                nz(r.getToMaidenGrid()),
                txFreq,
                r.getMode() == null ? "FT8" : r.getMode(),
                AdifFormat.formatReport(r.getMode(), r.getSendReport()),
                AdifFormat.formatReport(r.getMode(), r.getReceivedReport()),
                "",                            // tx power
                nz(r.getComment()),
                "",                            // name
                WsjtxCodec.DateTime.fromAdif(r.getQso_date(), r.getTime_on()),
                nz(r.getMyCallsign()),         // operator call
                nz(r.getMyCallsign()),         // my call
                nz(r.getMyMaidenGrid()),
                "", "", "");                   // exch sent/recv, prop mode
        String adif = AdifLogFile.fromQslRecord(r).build();
        svc.sendQsoLogged(q, adif);
    }

    /**
     * The audio TX offset (Hz) to adopt for an inbound WSJT-X Reply's requested {@code df},
     * or -1 to keep the current frequency. Bounds the untrusted UDP value to the same
     * audio passband the tuning UI permits: {@code [100, spectrumWidthHz - 100]}, matching
     * {@code WaterfallView}'s click-to-tune clamp of {@code freq_hz} to
     * {@code [100, spectrumWidth - 100]}. A df below 100, above {@code spectrumWidthHz - 100},
     * non-positive, or absent is ignored — a malformed/garbled datagram, or one asking for a
     * tone the user could never dial in by hand, must not push the TX marker outside the
     * visible/tunable range.
     */
    static int replyTxFrequencyHz(int deltaFreq, int spectrumWidthHz) {
        int max = spectrumWidthHz - 100;
        return (deltaFreq >= 100 && deltaFreq <= max) ? deltaFreq : -1;
    }

    /** Inbound Reply: call the referenced station, preferring the real decode. */
    private void handleWsjtxReply(String call, String grid, int snr, int deltaFreq) {
        if (ft8TransmitSignal == null || call == null || call.isEmpty()) {
            return;
        }
        // Honor the audio frequency the companion asked us to answer on (WSJT-X's `df`),
        // so we key up on the requested tone rather than the current TX offset — matching
        // the iOS port. getBaseFrequency() is the shared RX/TX audio offset
        // FT8TransmitSignal reads when it generates the waveform.
        int txHz = replyTxFrequencyHz(deltaFreq, GeneralVariables.getSpectrumWidth());
        if (txHz > 0) {
            GeneralVariables.setBaseFrequency(txHz);
        }
        Ft8Message target = findRecentDecode(call);
        if (target == null) {
            target = new Ft8Message("", call, grid == null ? "" : grid);
        }
        callStation(target);
    }

    /** Inbound Free Text: send the given text (only when the request asks to send). */
    private void handleWsjtxFreeText(String text, boolean send) {
        if (ft8TransmitSignal == null || !send || text == null) {
            return;
        }
        // Route through the purpose-built one-shot entry point instead of open-coding the
        // arming sequence. An inbound Free-Text request can be the very first TX action of a
        // session (a companion app sends it before any CQ or decode tap), and transmitNow()
        // dereferences toCallsign — which stays null until the first setTransmit/resetToCQ —
        // for its status toast. sendFreeTextOnce() seeds a CQ baseline in that case (issue
        // #401), validates the callsign, and arms freeTextOneShot so the text goes out once
        // (WSJT-X Tx5 semantics) rather than repeating every cycle.
        ft8TransmitSignal.sendFreeTextOnce(text);
    }

    /** Most recent decode from {@code call} in the master list, or null. */
    private Ft8Message findRecentDecode(String call) {
        synchronized (ft8Messages) {
            for (int i = ft8Messages.size() - 1; i >= 0; i--) {
                Ft8Message m = ft8Messages.get(i);
                if (m.callsignFrom != null && m.callsignFrom.equalsIgnoreCase(call)) {
                    return m;
                }
            }
        }
        return null;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /**
     * Determine the starting function order when the user taps a decoded message
     * to call a station. If the message is directed at us (someone answering our
     * CQ), auto-derive so we reply with the correct next step (RPT). Otherwise
     * start at order 1 (grid, initiating a new QSO).
     *
     * <p>Package-visible for testing.
     *
     * @param callsignTo message's "to" callsign (empty/CQ for broadcast messages)
     * @return function order: -1 for auto-derive, 1 for initiate
     */
    static int callStationOrder(String callsignTo) {
        if (callsignTo != null && GeneralVariables.checkIsMyCallsign(callsignTo)) {
            return -1; // auto-derive: setTransmit will compute the correct next step
        }
        return 1; // initiating: start with grid
    }

    // ===== FT8 DXpedition Hound mode =====

    /**
     * Enter DXpedition Hound mode and start calling the Fox. Mutually exclusive
     * with Hunt (auto-answer-CQ), which is disabled here. The rig should already
     * be tuned to the Fox's published dial frequency.
     *
     * @param foxCall    the Fox's base callsign (the DXpedition)
     * @param callFreqHz initial Hound TX audio frequency, 1000-4000 Hz
     */
    public void startHoundMode(String foxCall, float callFreqHz) {
        if (foxCall == null || foxCall.trim().length() < 3) return;
        if (GeneralVariables.myCallsign == null
                || GeneralVariables.myCallsign.length() < 3) return;
        GeneralVariables.houndMode = true;
        GeneralVariables.houndFoxCall = foxCall.trim().toUpperCase();
        GeneralVariables.autoFollowCQ = false;// Hound and Hunt are mutually exclusive
        GeneralVariables.resetLaunchSupervision();
        ft8TransmitSignal.startHound(GeneralVariables.houndFoxCall, callFreqHz);
    }

    /** Leave Hound mode and return to the normal idle/CQ state. */
    public void stopHoundMode() {
        GeneralVariables.houndMode = false;
        GeneralVariables.houndFoxCall = "";
        ft8TransmitSignal.setActivated(false);
        ft8TransmitSignal.resetToCQ();
    }


    /**
     * Get the followed callsign list from the database
     */
    public void getFollowCallsignsFromDataBase() {
        databaseOpr.getFollowCallsigns(new OnAfterQueryFollowCallsigns() {
            @Override
            public void doOnAfterQueryFollowCallsigns(ArrayList<String> callsigns) {
                for (String s : callsigns) {
                    if (!GeneralVariables.followCallsign.contains(s)) {
                        GeneralVariables.followCallsign.add(s);
                    }
                }
            }
        });
    }


    /**
     * Handle a TUNE tap according to the tune-method setting (issue #425).
     * Returns true when the tap was handled here — either the rig's internal
     * ATU was started (it keys its own carrier and stops by itself) or the
     * operator chose Internal but no capable rig is connected (toast, no
     * surprise carrier). Returns false when the caller should run the normal
     * low-power carrier tune.
     */
    public boolean tryStartTuneViaAtu() {
        boolean atuAvailable = baseRig != null && baseRig.isConnected()
                && baseRig.supportsAtuTune() && !baseRig.isPttOn();
        int action = TuneMethod.decide(GeneralVariables.tuneMethod, atuAvailable);
        if (action == TuneMethod.ACTION_RIG_ATU) {
            fileLog("tune: starting rig ATU (method=" + GeneralVariables.tuneMethod
                    + ", rig=" + baseRig.getName() + ")");
            baseRig.startAtuTune();
            // A real toast (ToastMessage never shows in the Compose launcher):
            // this is the only sign that the rig, not the Tune timeout, decides
            // how long this tune runs (#982).
            radio.ks3ckc.ft8af.TuneFeedbackKt.showTuneToast(
                    getStringFromResource(R.string.tune_atu_started));
            return true;
        }
        if (action == TuneMethod.ACTION_UNAVAILABLE) {
            fileLog("tune: method=INTERNAL but no ATU-capable rig connected");
            radio.ks3ckc.ft8af.TuneFeedbackKt.showTuneToast(
                    getStringFromResource(R.string.tune_atu_unavailable));
            return true;
        }
        return false;
    }

    // Rate-limit state for setOperationBand(). See RetunePolicy for why this exists and
    // what is still unexplained about the caller.
    private long lastPushedBandFreq = RetunePolicy.NO_PUSH;
    private long lastBandPushAtMs = 0L;
    private long lastRetuneSuppressionLogAtMs = RetunePolicy.NEVER_LOGGED;
    private int suppressedRetunes = 0;
    /** When the previous onConnected() callback arrived; see RetunePolicy.shouldResetOnConnect. */
    private volatile long lastConnectCallbackAtMs = RetunePolicy.NO_CONNECT;

    /**
     * Forget what we last pushed, so the next {@code setOperationBand()} is treated as a
     * first push and goes out unthrottled. Called on every successful connect.
     */
    private void resetRetuneRateLimit() {
        lastPushedBandFreq = RetunePolicy.NO_PUSH;
        lastBandPushAtMs = 0L;
        lastRetuneSuppressionLogAtMs = RetunePolicy.NEVER_LOGGED;
        suppressedRetunes = 0;
    }

    /**
     * Set the operating carrier frequency. Only operates if the rig is connected.
     *
     * <p>Redundant requests — same dial as the last push, rig already reporting it — are
     * suppressed down to a slow reassert heartbeat by {@link RetunePolicy}. A genuine
     * retune (new dial, or a rig that has moved) is never delayed. This is containment for
     * a ~1 Hz caller that has not been identified; the suppression log below names it.
     */
    public void setOperationBand() {
        if (!isRigConnected()) {
            fileLog("setOperationBand: rig not connected, skipping");
            return;
        }

        long nowMs = System.currentTimeMillis();
        // Assert the dial we CHOSE, never one echoed back by the rig. See RigDialTarget.
        final long dialHz = RigDialTarget.dialToCommand(
                GeneralVariables.commandedBandHz, GeneralVariables.band);
        if (!RetunePolicy.shouldRetune(dialHz, baseRig.getFreq(),
                lastPushedBandFreq, nowMs, lastBandPushAtMs)) {
            suppressedRetunes++;
            if (RetunePolicy.shouldLogSuppression(nowMs, lastRetuneSuppressionLogAtMs)) {
                // Name the caller: the ~1 Hz driver of this loop is not identifiable from
                // the source, so record who is actually asking. Only on the rate-limited
                // path — building a stack trace per suppressed call would be its own leak.
                fileLog("setOperationBand: suppressed " + suppressedRetunes
                        + " redundant retunes (freq=" + dialHz
                        + " already set) caller=" + RetunePolicy.callerOf(
                                Thread.currentThread().getStackTrace(),
                                MainViewModel.class.getName()));
                lastRetuneSuppressionLogAtMs = nowMs;
                suppressedRetunes = 0;
            }
            return;
        }
        lastPushedBandFreq = dialHz;
        lastBandPushAtMs = nowMs;

        fileLog("setOperationBand: sending USB mode, then freq=" + dialHz
                + " in 800ms (controlMode=" + GeneralVariables.controlMode + ")");
        //set USB mode first, then set frequency
        baseRig.setUsbModeToRig();//set USB mode

        //delay 1 second before sending the second command to prevent XieGu X6100 disconnection issues
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                // Re-read the commanded dial HERE rather than using the value captured
                // 800ms ago: the operator can change band inside that window, and a
                // stale capture would briefly retune the rig back to the old one.
                long sendHz = RigDialTarget.dialToCommand(
                        GeneralVariables.commandedBandHz, GeneralVariables.band);
                fileLog("setOperationBand: setting freq=" + sendHz
                        + " (rig.getFreq=" + baseRig.getFreq() + ")");
                // Commanded, not reported: must NOT arm the CAT liveness watchdog (#781).
                baseRig.setCommandedFreq(sendHz);//set frequency
                baseRig.setFreqToRig();
                // A pending operator selection has now actually been dispatched (the
                // connected-gate above passed): start the confirm grace, after which a
                // still-differing rig report is trusted again. Only if the write really
                // reached the rig, though — a port that died between the gate and the
                // send returns false from sendData without throwing, and stamping that
                // as delivered would re-open the overwrite. See RigDialTarget.
                boolean catOk = baseRig.getConnector() != null
                        && baseRig.getConnector().isLastCatWriteOk();
                GeneralVariables.operatorDialDeliveredAtMs = RigDialTarget.deliveredStamp(
                        catOk, System.currentTimeMillis(),
                        GeneralVariables.operatorDialDeliveredAtMs);
            }
        }, 800);
    }

    /**
     * Switch the operating mode (FT8 &lt;-&gt; FT4). Rejected while transmitting so we never
     * end up with a half-FT8/half-FT4 QSO. Persists the mode, rebuilds the RX and TX cycle
     * timers for the new period, retunes the dial to the new mode's frequency within the
     * SAME band, and notifies UI observers.
     *
     * <p>Radio-safety: the band/waveLength NEVER changes here, only the in-band dial. Jumping
     * to a band the user hasn't tuned (ATU/antenna) could present high SWR and damage the PA.
     * If the current band has no dial in the new mode (e.g. 160m/60m have no FT4 allocation),
     * the frequency is left exactly as-is.
     *
     * @param modeId FT8Common.FT8_MODE / FT4_MODE
     * @return true if switched (or already in that mode); false if rejected mid-transmit
     */
    public boolean setOperatingMode(int modeId) {
        if (ft8TransmitSignal != null && ft8TransmitSignal.isTransmitting()) {
            return false;//don't switch mid-transmit
        }
        // Normalize once: an unknown id (e.g. a forward-compat value) degrades to FT8, and
        // we then compare/store/retune/publish the normalized id everywhere so nothing
        // operates on an unsupported mode.
        ModeProfile mode = ModeProfile.fromId(modeId);
        int normId = mode.id;
        if (normId == GeneralVariables.operatingMode) {
            return true;//no-op
        }

        // Leave any armed TX/QSO state before changing the cycle.
        if (ft8TransmitSignal != null) {
            ft8TransmitSignal.setActivated(false);
        }

        GeneralVariables.operatingMode = normId;
        databaseOpr.writeConfig("operatingMode", String.valueOf(normId), null);

        // Rebuild both cycle timers for the new period (FT8 15s -> FT4 7.5s).
        if (ft8SignalListener != null) {
            ft8SignalListener.rebuildTimer(mode);
        }
        if (ft8TransmitSignal != null) {
            ft8TransmitSignal.rebuildTimer(mode);
            // Mode switch changes the slot length and usually the dial: the
            // clear-CQ-slot occupancy history no longer applies (issue #418).
            ft8TransmitSignal.clearBandActivity();
        }

        // Retune within the SAME band to the new mode's dial (see safety note above).
        String waveLength = BaseRigOperation.getMeterFromFreq(GeneralVariables.band);
        long newFreq = OperationBand.getModeBandFreq(waveLength, normId);
        boolean retuned = false;
        if (newFreq > 0 && newFreq != GeneralVariables.band) {
            GeneralVariables.band = newFreq;
            // Mode retune within the same band is an explicit choice too. See RigDialTarget.
            GeneralVariables.operatorChoseDial(newFreq);
            GeneralVariables.bandListIndex = OperationBand.getIndexByFreq(newFreq);
            databaseOpr.writeConfig("bandFreq", String.valueOf(newFreq), null);
            retuned = true;
            GeneralVariables.mutableBandChange.postValue(GeneralVariables.bandListIndex);
            setOperationBand();//push the new dial to the rig over CAT (no-op if not connected)
        }

        // Reload the worked lists when this switch invalidated them. A retune always
        // does (they are built per band), but with "same mode only" on they are also
        // built per operating mode — so a mode switch that does NOT move the dial
        // (no band entry for the new mode, or the dial is already on target) would
        // otherwise leave the previous mode's worked stations highlighted/hidden
        // until some unrelated reload happened to run. See WorkedModeFilter.
        if (WorkedModeFilter.reloadNeededOnModeChange(retuned, GeneralVariables.workedSameMode)) {
            databaseOpr.getAllQSLCallsigns();
        }

        // Mode changed (and possibly retuned within the band) — optionally wipe the
        // now-stale decodes + reset the TX target so the screen reflects the new mode.
        if (GeneralVariables.clearOnBandModeChange) {
            clearDecodesAndTarget();
        }

        mutableOperatingMode.postValue(normId);
        return true;
    }

    /**
     * Apply the operating mode loaded from config at startup. The RX/TX cycle timers are
     * built in the constructor (defaulting to FT8) before the persisted mode is read from
     * the DB asynchronously, so a persisted FT4 would otherwise run on FT8's 15s cycle and
     * leave the UI pill stuck on FT8. Call this once config loading completes to rebuild the
     * timers for the persisted mode and sync the LiveData. Unlike {@link #setOperatingMode},
     * it does NOT retune the dial — the band is restored separately from config.
     */
    public void applyLoadedOperatingMode() {
        ModeProfile mode = GeneralVariables.currentMode();
        if (ft8SignalListener != null) {
            ft8SignalListener.rebuildTimer(mode);
        }
        if (ft8TransmitSignal != null) {
            ft8TransmitSignal.rebuildTimer(mode);
        }
        mutableOperatingMode.postValue(mode.id);
    }

    public void setCivAddress() {
        if (baseRig != null) {
            baseRig.setCivAddress(GeneralVariables.civAddress);
        }
    }

    public void setControlMode() {
        if (baseRig != null) {
            baseRig.setControlMode(GeneralVariables.controlMode);
        }
        //Notify observers (CAT status chip visibility) of the mode change.
        GeneralVariables.mutableControlMode.postValue(GeneralVariables.controlMode);
    }


    /**
     * Connect to rig via USB
     *
     * @param context context
     * @param port    serial port
     */
    public void connectCableRig(Context context, CableSerialPort.SerialPort port) {
        if (GeneralVariables.controlMode == ControlMode.VOX) {//if currently VOX, switch to CAT mode
            GeneralVariables.controlMode = ControlMode.CAT;
            databaseOpr.writeConfig("ctrMode", String.valueOf(ControlMode.CAT), null);
            GeneralVariables.mutableControlMode.postValue(GeneralVariables.controlMode);
        }
        // Tear down any previous connector FIRST. It owns an open port and an
        // auto-reconnect loop; just overwriting the reference leaked both, so every
        // re-enumeration of a flapping link stacked another live connector — measured
        // 2026-08-04 as an orphaned port's poll timers spamming "port not open!"
        // interleaved with the live port's sends, and concurrent reconnect loops each
        // hammering port opens. disconnect() sets that connector's userDisconnected,
        // which is what actually ends its loop.
        if (baseRig != null && baseRig.getConnector() != null) {
            baseRig.getConnector().disconnect();
        }
        connectRig();

        if (baseRig == null) {
            return;
        }
        baseRig.setControlMode(GeneralVariables.controlMode);
        CableConnector connector = new CableConnector(context, port, GeneralVariables.baudRate
                //, GeneralVariables.controlMode);
                , GeneralVariables.controlMode,baseRig);

        //2023-08-16 Modified by DS1UFX (based on v0.9), for (tr)uSDX audio over CAT support.
        connector.setOnCableDataReceived(new CableConnector.OnCableDataReceived() {
            @Override
            public void OnWaveReceived(int bufferLen, float[] buffer) {
                Log.i(TAG, "call hamRecorder.doOnWaveDataReceived");
                hamRecorder.doOnWaveDataReceived(bufferLen, buffer);
            }
        });

        baseRig.setOnRigStateChanged(onRigStateChanged);
        baseRig.setConnector(connector);
        connector.connect();

        //delay 1 second before setting mode, to prevent some rigs from not responding in time
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                // Settle any unkey owed from before the link dropped BEFORE
                // retuning. If a brown-out killed the port mid-transmission the
                // rig is still keyed, and sending frequency/mode to a keyed rig
                // is exactly what makes it click and mis-set.
                retryPendingUnkey();
                setOperationBand();//set carrier frequency
            }
        }, 1000);

    }

    public void connectBluetoothRig(Context context, BluetoothDevice device) {
        // Remember this device so the SPP/CAT link can auto-reconnect on the next app launch
        // (issue #223). Centralized here so every entry point -- the Compose picker, the legacy
        // SelectBluetoothDialog, and the startup auto-connect path -- persists consistently.
        if (!device.getAddress().equals(GeneralVariables.bluetoothDeviceAddress)) {
            GeneralVariables.bluetoothDeviceAddress = device.getAddress();
            databaseOpr.writeConfig("bluetoothDeviceAddress", device.getAddress(), null);
        }

        GeneralVariables.controlMode = ControlMode.CAT;//Bluetooth control mode, only CAT control is supported
        GeneralVariables.mutableControlMode.postValue(GeneralVariables.controlMode);
        connectRig();
        if (baseRig == null) {
            return;
        }
        baseRig.setControlMode(GeneralVariables.controlMode);
        BluetoothRigConnector connector = BluetoothRigConnector.getInstance(context, device.getAddress()
                , GeneralVariables.controlMode);
        baseRig.setOnRigStateChanged(onRigStateChanged);
        baseRig.setConnector(connector);

        // Route HFP audio over SCO as soon as the CAT rig is wired -- but only when a Bluetooth
        // audio profile (headset/A2DP) is actually connected. SPP-only CAT adapters have no audio
        // path, so forcing SCO + headset mode on them would be wrong and disruptive (PR #227
        // review). Without this, SCO is only (re)started as a side effect of the TX/RX cycle
        // (needControlSco()/startSco()), which never fires until a rig is connected -- so on
        // relaunch audio was dead in both directions until the user manually reconfigured
        // Bluetooth (issue #223). The BluetoothStateBroadcastReceive path remains the fallback
        // for devices whose audio profile connects after this point.
        new Handler(Looper.getMainLooper()).post(() -> {
            if (isBTConnected()) {
                setBlueToothOn();
            }
        });

        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {//connection takes time, wait before setting frequency
            @Override
            public void run() {
                setOperationBand();//set carrier frequency
            }
        }, 5000);
    }

    /**
     * Connect to ICOM or XieGu X6100 series rig via network
     * @param wifiRig ICom or XieGu WiFi mode rig
     */
    public void connectWifiRig(WifiRig wifiRig) {
        if (GeneralVariables.connectMode == ConnectMode.NETWORK) {
            if (baseRig != null) {
                if (baseRig.getConnector() != null) {
                    baseRig.getConnector().disconnect();
                }
            }
        }

        GeneralVariables.controlMode = ControlMode.CAT;//network control mode
        //currently Icom and XieGu X6100 share the same connector
        IComWifiConnector iComWifiConnector = new IComWifiConnector(GeneralVariables.controlMode
                ,wifiRig);
        iComWifiConnector.setOnWifiDataReceived(new IComWifiConnector.OnWifiDataReceived() {
            @Override
            public void OnWaveReceived(int bufferLen, float[] buffer) {
                hamRecorder.doOnWaveDataReceived(bufferLen, buffer);
            }

            @Override
            public void OnCivReceived(byte[] data) {

            }
        });

        connectRig();//assign baseRig

        baseRig.setControlMode(GeneralVariables.controlMode);
        baseRig.setOnRigStateChanged(onRigStateChanged);
        baseRig.setConnector(iComWifiConnector);
        // Connect AFTER the rig-state listener is wired (setConnector above), otherwise the
        // onConnecting/onConnected edges the connector now emits (#754) would fire into a
        // null listener and the CAT chip would never leave grey.
        iComWifiConnector.connect();

        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {//connection takes time, wait before setting frequency
            @Override
            public void run() {
                setOperationBand();//set carrier frequency
            }
        }, 1000);
    }

    /**
     * Connect to FlexRadio
     *
     * @param context   context
     * @param flexRadio FlexRadio object
     */
    public void connectFlexRadioRig(Context context, FlexRadio flexRadio) {
        if (GeneralVariables.connectMode == ConnectMode.NETWORK) {
            if (baseRig != null) {
                if (baseRig.getConnector() != null) {
                    baseRig.getConnector().disconnect();
                }
            }
        }
        GeneralVariables.controlMode = ControlMode.CAT;//network control mode
        FlexConnector flexConnector = new FlexConnector(context, flexRadio, GeneralVariables.controlMode);
        flexConnector.setOnWaveDataReceived(new FlexConnector.OnWaveDataReceived() {
            @Override
            public void OnDataReceived(int bufferLen, float[] buffer) {
                hamRecorder.doOnWaveDataReceived(bufferLen, buffer);
            }
        });
        flexConnector.connect();
        connectRig();

        baseRig.setOnRigStateChanged(onRigStateChanged);
        baseRig.setConnector(flexConnector);
//
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {//connection takes time, wait before setting frequency
            @Override
            public void run() {
                setOperationBand();//set carrier frequency
            }
        }, 3000);
    }

    /**
     * Connect to XieGu Radio
     *
     * @param context   context
     * @param xieguRadio X6100Radio object
     */
    public void connectXieguRadioRig(Context context, X6100Radio xieguRadio) {
        if (GeneralVariables.connectMode == ConnectMode.NETWORK) {
            if (baseRig != null) {
                if (baseRig.getConnector() != null) {
                    baseRig.getConnector().disconnect();
                }
            }
        }
        GeneralVariables.controlMode = ControlMode.CAT;//network control mode
        X6100Connector xieguConnector = new X6100Connector(context, xieguRadio, GeneralVariables.controlMode);
        xieguConnector.setOnWaveDataReceived(new X6100Connector.OnWaveDataReceived() {
            @Override
            public void OnDataReceived(int bufferLen, float[] buffer) {
                //Log.e(TAG,String.format("data len:%d",bufferLen));
                hamRecorder.doOnWaveDataReceived(bufferLen, buffer);
            }
        });


        xieguConnector.connect();
        connectRig();
        xieguConnector.setBaseRig(baseRig);
        //receive data sent back from the rig
        xieguRadio.setOnReceiveDataListener(new X6100Radio.OnReceiveDataListener() {
            @Override
            public void onDataReceive(byte[] data) {
                baseRig.onReceiveData(data);
            }
        });


        baseRig.setOnRigStateChanged(onRigStateChanged);
        baseRig.setConnector(xieguConnector);

        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {//connection takes time, wait before setting frequency
            @Override
            public void run() {
                setOperationBand();//set carrier frequency
            }
        }, 3000);
    }


    /**
     * One-time repair for a CI-V address the 2026-05..08 Compose rig picker persisted in
     * decimal (#753). {@link com.k1af.ft8af.database.DatabaseOpr} already un-mangles the
     * unambiguous (three-digit) cases at load. The two-digit ones ("88" for an IC-706's
     * 0x58) are ambiguous: the same text is what a deliberate 0x88 override written by the
     * legacy hex field looks like, and there is no longer any UI to restore such an override
     * — so they are never rewritten (Copilot review on #778). Instead, when the value's
     * provenance is unknown ({@link CivAddressConfig#FORMAT_KEY} absent) and it is the
     * model's decimal twin, the user is told once to re-select the rig if it uses the
     * default; the picker then stores hex with the marker. Whenever the marker is missing or
     * the stored text isn't canonical hex, the value is written back canonically together
     * with the marker, so the repair (and the hint) really is one-time.
     */
    private void repairCivAddressAgainstModel() {
        if (GeneralVariables.instructionSet != InstructionSet.ICOM
                && GeneralVariables.instructionSet != InstructionSet.ICOM_756) {
            return;
        }
        try {
            android.content.Context ctx = GeneralVariables.getMainContext();
            if (ctx == null) return;
            RigNameList.RigName model = RigNameList.getInstance(ctx)
                    .getRigNameByIndex(GeneralVariables.modelNo);
            int before = GeneralVariables.civAddress;
            CivAddressConfig.Repair plan = CivAddressConfig.planRepair(
                    GeneralVariables.civAddressStored, GeneralVariables.civAddressFormatKnown,
                    before, model.address);
            if (plan.address != before) {
                GeneralVariables.civAddress = plan.address;
                GeneralVariables.fileLog(String.format(java.util.Locale.US,
                        "CIV: repaired stored address 0x%02X -> 0x%02X (model %s)",
                        before, plan.address, model.modelName));
            }
            if (plan.ambiguous) {
                String hint = String.format(java.util.Locale.US,
                        getStringFromResource(R.string.civ_address_ambiguous_hint),
                        plan.address, model.modelName, model.address);
                GeneralVariables.fileLog(String.format(java.util.Locale.US,
                        "CIV: stored address 0x%02X is the decimal twin of model %s (0x%02X); "
                                + "kept as-is, user hinted to re-select the rig",
                        plan.address, model.modelName, model.address));
                ToastMessage.show(hint);
            }
            if (plan.writeBack && databaseOpr != null) {
                String encoded = CivAddressConfig.encode(plan.address);
                databaseOpr.writeConfig("civ", encoded, null);
                databaseOpr.writeConfig(CivAddressConfig.FORMAT_KEY,
                        CivAddressConfig.FORMAT_HEX, null);
                GeneralVariables.civAddressStored = encoded;
                GeneralVariables.civAddressFormatKnown = true;
                GeneralVariables.fileLog(String.format(java.util.Locale.US,
                        "CIV: stored address canonicalized to \"%s\" (+%s=%s)",
                        encoded, CivAddressConfig.FORMAT_KEY, CivAddressConfig.FORMAT_HEX));
            }
        } catch (Exception e) {
            GeneralVariables.fileLog("CIV: repair skipped: " + e.getMessage());
        }
    }

    /**
     * The QRP Labs QMX needs mono/left-channel TX audio to fully drive its
     * modulator -- confirmed on real hardware across three independent apps
     * (WSJT-X, QFT8, and this one): FT8AF's historical {@code BOTH} default
     * opens a mono {@code AudioTrack} and leaves the mono-to-stereo upmix to
     * Android/the USB Audio Class device, with no control over how much gain
     * that upmix applies per channel, while an explicit {@code LEFT}
     * selection opens a genuine stereo track with the left channel at full
     * scale and the right silenced (see {@link AudioChannelSelect}) --
     * underdriven either way until the operator finds the manual Settings
     * toggle. While a QMX is the connected rig, uses {@code LEFT} for TX, but
     * only when the operator has never touched that setting at all (no
     * "txAudioChannel" config row) -- an explicit choice, even {@code BOTH}
     * itself, is never overridden. Applied in memory on every rig connect and
     * never saved, so switching to another rig goes back to {@code BOTH}
     * instead of leaving that rig on a left-only TX it never asked for.
     */
    private void applyTxChannelDefaultForRig(boolean rigIsQmx) {
        if (databaseOpr == null) return;
        boolean keyExists = databaseOpr.hasConfigKey(AudioChannelSelect.TX_CONFIG_KEY);
        int channel = defaultTxChannelForRig(rigIsQmx, keyExists, GeneralVariables.txAudioChannel);
        if (channel != GeneralVariables.txAudioChannel) {
            GeneralVariables.txAudioChannel = channel;
            GeneralVariables.fileLog("TX audio channel defaulted to "
                    + (channel == AudioChannelSelect.LEFT ? "LEFT (QMX)" : "BOTH")
                    + " (no saved user choice)");
        }
    }

    /**
     * The decision behind {@link #applyTxChannelDefaultForRig}, pure and
     * testable without a real {@code DatabaseOpr}/{@code Context}: the TX
     * channel to use for the rig being connected. A saved choice
     * ({@code txChannelConfigKeyExists}) keeps {@code current}; otherwise the
     * QMX gets {@code LEFT} and every other rig the {@code BOTH} default.
     */
    static int defaultTxChannelForRig(boolean rigIsQmx, boolean txChannelConfigKeyExists,
                                      int current) {
        if (txChannelConfigKeyExists) return current;
        return rigIsQmx ? AudioChannelSelect.LEFT : AudioChannelSelect.BOTH;
    }

    /**
     * Whether {@code rig} is a QRP Labs QMX, through either rig-list entry: the
     * hamlib backend or the native {@link QrpLabsQmxRig}. The RX pause and the
     * LEFT TX channel default work around the radio's USB audio, so they apply
     * whichever CAT driver talks to it.
     */
    static boolean isQmxRig(BaseRig rig) {
        return rig instanceof QrpLabsQmxRig
                || (rig instanceof HamlibRig && ((HamlibRig) rig).isQmx());
    }

    /**
     * Whether RX capture must be paused for the duration of this TX (see
     * {@link HamRecorder#pauseForTx()} for the real-hardware failure this
     * works around). True only for the QRP Labs QMX, and only when RX is
     * actually holding an Android capture session on the exact same USB
     * device TX is about to play on. The QMX gate matters: matching VID:PID
     * alone is true for every single-cable USB rig (IC-7300, IC-705,
     * IC-9700, FT-991A, Digirig, SignaLink...) whose operator picked the
     * rig's codec for both directions, and pausing those would blank the
     * waterfall during TX, break full-duplex satellite monitoring, and risk
     * delaying the last RX slot's decode -- for a HAL conflict only ever
     * confirmed with a QMX:
     *
     * <ul>
     *   <li>the rig must be a QMX ({@link #isQmxRig});
     *   <li>RX must be the phone-audio path ({@code HamRecorder.isMicSource()}),
     *       not a LAN-connected rig -- those never touch this HAL at all, and
     *       toggling capture off would spuriously gate their audio too (see
     *       {@code HamRecorder.doOnWaveDataReceived}'s {@code isRunning} check);
     *   <li>RX must not already be USB-direct (raw libusb capture, a
     *       different HAL path with no ALSA proxy to conflict over);
     *   <li>the input and output VID:PID must both be set and match -- two
     *       different USB devices, or a non-USB default mic/speaker, have no
     *       reason to share this HAL's single ALSA card.
     * </ul>
     *
     * <p>USB-direct TX output pauses too: it takes the rig's streaming
     * interface away from the kernel driver, and with the HAL's capture still
     * open on the same device every iso submit failed with
     * {@code LIBUSB_ERROR_IO} (motorola edge 2022 + QMX). The reference app
     * that drives the QMX to full level over raw USB stops capture first.
     */
    static boolean shouldPauseRxCaptureForTx(boolean rigIsQmx, boolean rxIsMicSource,
            boolean rxIsUsbDirect, int usbInputVendorId, int usbInputProductId,
            int usbOutputVendorId, int usbOutputProductId) {
        if (!rigIsQmx || !rxIsMicSource || rxIsUsbDirect) {
            return false;
        }
        return usbInputVendorId != 0
                && usbInputVendorId == usbOutputVendorId
                && usbInputProductId == usbOutputProductId;
    }

    /**
     * Whether we are meant to be holding the rig keyed right now: an FT8 over or
     * a tune carrier. The slot-boundary PTT-off backstop and the CAT liveness
     * watchdog both leave the rig alone while this is true.
     *
     * <p>{@link PttSafetyLatch} is armed for as long as the rig is keyed, not
     * only after an unkey was lost, so the backstop has to ask this too. A tune
     * runs across slot boundaries: checking only for an FT8 over unkeyed the rig
     * at the next boundary, 0-15 s into the tune, while the tone kept playing
     * (issue #982).
     *
     * @param tuneWithinDeadline not just "tuning": a tune whose worker hangs
     *                           never unkeys itself, so past its deadline the
     *                           backstop must be free to
     */
    static boolean carrierLive(boolean transmitting, boolean tuneWithinDeadline) {
        return transmitting || tuneWithinDeadline;
    }

    /**
     * Create different rig models based on the instruction set
     */
    private void connectRig() {

        if (baseRig != null) {
            baseRig.onDisconnecting();
        }
        baseRig = null;
        repairCivAddressAgainstModel();
        //determine the rig type: ICOM, YAESU 2, YAESU 3
        switch (GeneralVariables.instructionSet) {
            case InstructionSet.ICOM:
                baseRig = new IcomRig(GeneralVariables.civAddress,true);
                break;
            case InstructionSet.ICOM_756:
                baseRig = new IcomRig(GeneralVariables.civAddress,false);
                break;
            case InstructionSet.YAESU_2:
                baseRig = new Yaesu2Rig();
                break;
            case InstructionSet.YAESU_847:
                baseRig = new Yaesu2_847Rig();
                break;
            case InstructionSet.YAESU_3_9:
                baseRig = new Yaesu39Rig(false);//Yaesu 3rd-gen commands, 9-digit frequency, USB mode
                break;
            case InstructionSet.YAESU_3_9_U_DIG:
                baseRig = new Yaesu39Rig(true);//Yaesu 3rd-gen commands, 9-digit frequency, DATA-USB mode
                break;
            case InstructionSet.YAESU_3_8:
                baseRig = new Yaesu38Rig();//Yaesu 3rd-gen commands, 8-digit frequency
                break;
            case InstructionSet.YAESU_3_450:
                baseRig = new Yaesu38_450Rig();//Yaesu 3rd-gen commands, 8-digit frequency
                break;
            case InstructionSet.KENWOOD_TK90:
                baseRig = new KenwoodKT90Rig();//Kenwood TK90
                break;
            case InstructionSet.YAESU_DX10:
                baseRig = new YaesuDX10Rig();//YAESU DX10 DX101
                break;
            case InstructionSet.YAESU_FT710:
                baseRig = new YaesuDX10Rig();//FT-710 reuses DX10 CAT; FT-710-specific fix is in CableSerialPort
                break;
            case InstructionSet.KENWOOD_TS590:
                baseRig = new KenwoodTS590Rig();//KENWOOD TS590
                break;
            case InstructionSet.QRPLABS_QMX:
                baseRig = new QrpLabsQmxRig();//QRP Labs QMX (TS-590 CAT, DATA mode MD6;)
                break;
            case InstructionSet.GUOHE_Q900:
                baseRig = new GuoHeQ900Rig();//GuoHe Q900
                break;
            case InstructionSet.XIEGUG90S://XieGu, USB mode
                baseRig = new XieGuRig(GeneralVariables.civAddress);//XieGu G90S
                break;
            case InstructionSet.XIEGU_G106:
                baseRig = new XieGuG106Rig(GeneralVariables.civAddress);
                break;
            case InstructionSet.ELECRAFT:
                baseRig = new ElecraftRig();//ELECRAFT
                break;
            case InstructionSet.FLEX_CABLE:
                baseRig = new Flex6000Rig();//FLEX6000
                break;
            case InstructionSet.FLEX_NETWORK:
                baseRig = new FlexNetworkRig();
                break;
            case InstructionSet.XIEGU_6100_FT8CNS:
                if (GeneralVariables.connectMode == ConnectMode.NETWORK) {//only works in network mode
                    baseRig = new XieGu6100NetRig(GeneralVariables.civAddress);//XieGu 6100 FT8CNS mode
                }else{//otherwise use legacy mode
                    baseRig = new XieGu6100Rig(GeneralVariables.civAddress);//XieGu 6100
                }
                break;
            case InstructionSet.XIEGU_6100:
                baseRig = new XieGu6100Rig(GeneralVariables.civAddress);//XieGu 6100
                break;
            case InstructionSet.KENWOOD_TS2000:
                baseRig = new KenwoodTS2000Rig();//Kenwood TS2000
                break;
            case InstructionSet.DISCOVERY_TX500:
                baseRig = new DiscoveryTX500Rig();//Lab599 Discovery TX-500 (TS-2000 + DATA mode)
                break;
            case InstructionSet.WOLF_SDR_DIGU:
                baseRig = new Wolf_sdr_450Rig(false);
                break;
            case InstructionSet.WOLF_SDR_USB:
                baseRig = new Wolf_sdr_450Rig(true);
                break;
            case InstructionSet.TRUSDX:
                baseRig = new TrUSDXRig();//(tr)uSDX
                break;
            case InstructionSet.KENWOOD_TS570:
                baseRig = new KenwoodTS570Rig();//KENWOOD TS-570D
                break;
            case InstructionSet.KENWOOD_TS440:
                baseRig = new KenwoodTS440Rig();//KENWOOD TS-440S (TS-570 CAT, USB mode)
                break;
            case InstructionSet.HAMLIB: {
                // hamlib model number is carried in the rig table's address column
                // (parsed base-16), e.g. FT-891 = 1036 = 0x40C. Derived fresh from the
                // selected rig entry (HamlibRig.modelIdFor), not persisted separately --
                // a separate "hamlibModel" config key existed briefly but could go stale
                // or hold a non-hamlib address (civAddress's own persistence is byte-
                // masked, a real ICOM CI-V address being a byte where a hamlib model ID
                // routinely isn't, so it can't carry this value either).
                android.content.Context ctx = GeneralVariables.getMainContext();
                RigNameList.RigName selected = ctx == null ? null
                        : RigNameList.getInstance(ctx).getRigNameByIndex(GeneralVariables.modelNo);
                int hamlibModelId = HamlibRig.modelIdFor(selected);
                baseRig = new HamlibRig(hamlibModelId);
                break;
            }
        }
        applyTxChannelDefaultForRig(isQmxRig(baseRig));

        // Store the rig name for PSKReporter software string.
        // Use the user-selected model name from RigNameList (same source as the
        // Settings rig picker) rather than the Java class name, which can
        // differ (e.g. YaesuDX10Rig for FT-710).
        try {
            android.content.Context ctx = GeneralVariables.getMainContext();
            if (ctx != null) {
                RigNameList rigList = RigNameList.getInstance(ctx);
                GeneralVariables.myRigName =
                        rigList.getRigNameByIndex(GeneralVariables.modelNo).modelName;
            }
        } catch (Exception e) {
            GeneralVariables.myRigName = "";
        }

        if ((GeneralVariables.instructionSet == InstructionSet.FLEX_NETWORK)
                || ((GeneralVariables.instructionSet == InstructionSet.ICOM
                || GeneralVariables.instructionSet==InstructionSet.XIEGU_6100
                || GeneralVariables.instructionSet==InstructionSet.XIEGU_6100_FT8CNS)
                && GeneralVariables.connectMode == ConnectMode.NETWORK)) {
            hamRecorder.setDataFromLan();
        } else {
            if (GeneralVariables.controlMode != ControlMode.CAT || baseRig == null
                    || !baseRig.supportWaveOverCAT()) {
                hamRecorder.setDataFromMic();
            } else {
                hamRecorder.setDataFromLan();
            }
        }

        // Wire meter data callback for ALC auto-volume + SWR halt
        if (baseRig != null && meterProtectionController != null) {
            baseRig.setOnMeterData(new BaseRig.OnMeterData() {
                @Override
                public void onMeterUpdate(int normalizedAlc, int normalizedSwr) {
                    meterProtectionController.onMeterUpdate(normalizedAlc, normalizedSwr);
                }
            });
        }

        mutableIsFlexRadio.postValue(GeneralVariables.instructionSet == InstructionSet.FLEX_NETWORK);
        mutableIsXieguRadio.postValue(GeneralVariables.instructionSet == InstructionSet.XIEGU_6100_FT8CNS);

    }


    /**
     * Reinitialize the audio input to pick up newly connected USB audio devices.
     * Call this after a USB device attach event to switch to USB audio if available.
     */
    public void reinitializeAudioInput() {
        if (hamRecorder != null) {
            hamRecorder.reinitializeMicRecorder();
        }
    }

    /**
     * RECORD_AUDIO was just granted: bring up the mic capture that could not
     * open at startup without it (see {@link HamRecorder#restartMicAfterPermissionGrant}).
     * On a plain daemon thread, not the caller's: the grant arrives on the main
     * thread, and the reinit joins the old capture thread (up to a second) and
     * can wait on another reinit holding the MicRecorder lock.
     */
    public void restartAudioAfterMicGrant() {
        final HamRecorder recorder = hamRecorder;
        if (recorder == null) return;
        GeneralVariables.fileLog("RECORD_AUDIO granted: restarting mic capture");
        Thread restart = new Thread(recorder::restartMicAfterPermissionGrant, "MicGrantRestart");
        restart.setDaemon(true);
        restart.start();
    }

    /**
     * Settling time before an RX channel change actually reopens the capture.
     * The selector is an A/B control — the operator flips it while watching the
     * waterfall — and each reopen costs up to a second of RX plus, on USB-direct,
     * an interface re-claim and a libusb session restart. Rapid taps therefore
     * collapse to one reopen at the final value.
     */
    static final long RX_CHANNEL_REOPEN_DEBOUNCE_MS = 400;

    // Generation stamp for the debounce above: each reopen request bumps it, and
    // a request only fires if nothing newer superseded it while it waited.
    private final java.util.concurrent.atomic.AtomicInteger rxChannelReopenGeneration =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * The operator changed the RX channel selection from {@code from} to
     * {@code to}. Reopens the audio input if — and only if — the running capture
     * cannot pick the new value up live (see
     * {@link com.k1af.ft8af.wave.MicRecorder#reopenRequiredForChannelChange}),
     * debounced and on a plain daemon thread rather than a composition-scoped
     * coroutine: the settings screen may be popped in the same gesture as the
     * tap, and a reopen that dies with the screen leaves the stored setting and
     * the open capture silently disagreeing until the next USB attach.
     */
    public void onRxAudioChannelChanged(int from, int to) {
        if (hamRecorder == null || !hamRecorder.rxChannelChangeNeedsReopen(from, to)) {
            return;
        }
        final int generation = rxChannelReopenGeneration.incrementAndGet();
        Thread reopen = new Thread(() -> {
            try {
                Thread.sleep(RX_CHANNEL_REOPEN_DEBOUNCE_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (rxChannelReopenGeneration.get() != generation) {
                return; // a later tap took over; it will do the reopen
            }
            reinitializeAudioInput();
        }, "RxChannelReopen");
        reopen.setDaemon(true);
        reopen.start();
    }

    // Tracks whether we've put the phone into Bluetooth headset (SCO) mode for audio, so
    // refreshBluetoothHeadsetMode() only toggles on an actual change. setBlueToothOn() does a
    // stop+start of SCO, which is disruptive to re-issue on every settings tap. (#723)
    private boolean btHeadsetModeActive = false;

    /**
     * Bring the phone's Bluetooth headset (SCO) link up or down to match the current rig +
     * audio-device selection (issue #723).
     *
     * <p>Before this, SCO was entered only when the <em>rig</em> connection was Bluetooth. A
     * user on a USB/VOX rig who selected a Bluetooth headset as the FT8 mic got no SCO, so the
     * app captured the built-in mic instead and the headset never appeared to work — the
     * documented workaround was to launch FT8CN first purely to turn SCO on. This now also
     * enters headset mode when the selected input or output device is a Bluetooth-SCO endpoint,
     * and rebuilds the AudioRecord so capture actually routes over the link.
     *
     * <p>Idempotent and safe to call from launch and from each device-picker change.
     */
    public void refreshBluetoothHeadsetMode() {
        AudioManager audioManager = (AudioManager) GeneralVariables.getMainContext()
                .getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) return;

        int inputType = audioDeviceType(audioManager,
                GeneralVariables.audioInputDeviceId, AudioManager.GET_DEVICES_INPUTS);
        int outputType = audioDeviceType(audioManager,
                GeneralVariables.audioOutputDeviceId, AudioManager.GET_DEVICES_OUTPUTS);

        boolean want = ScoPolicy.shouldEnterHeadsetMode(GeneralVariables.connectMode,
                isBTConnected(), inputType, outputType);

        // Cross-check the cached flag against the coordinator's tracked link state: SCO
        // drops by itself when the headset disconnects (and setBlueToothOn() can fail), so
        // the flag alone would skip re-entering and leave the selected BT mic/speaker dead
        // until restart. Not AudioManager.isBluetoothScoOn(): that only mirrors the legacy
        // force-use flag, which the setSpeakerphoneOn(false) in the SCO sink clears on newer
        // builds, so it can read false with the link up — and then a "deselect BT headset"
        // would FORGET instead of LEAVE and the coordinator would keep SCO on (Copilot #778).
        boolean linkUp = scoLink.isLinkUpOrPending();
        boolean linkHeld = scoLink.isWanted();
        boolean bluetoothRig = GeneralVariables.connectMode == ConnectMode.BLUE_TOOTH;
        switch (ScoPolicy.headsetModeAction(want, btHeadsetModeActive, linkUp, linkHeld,
                bluetoothRig)) {
            case ScoPolicy.HEADSET_MODE_ENTER:
                setBlueToothOn();
                btHeadsetModeActive = true;
                // Rebuild capture so the AudioRecord binds to the freshly-opened SCO route
                // rather than the built-in mic it was created on.
                reinitializeAudioInput();
                break;
            case ScoPolicy.HEADSET_MODE_LEAVE:
                // Leave headset mode when the user picks a non-BT device — never from under
                // a Bluetooth rig, whose TX/RX path owns SCO (headsetModeAction guards that).
                setBlueToothOff();
                btHeadsetModeActive = false;
                reinitializeAudioInput();
                break;
            case ScoPolicy.HEADSET_MODE_FORGET:
                // The coordinator no longer holds a request (TX stopSco / shutdown already
                // took the link down); nothing to tear down.
                btHeadsetModeActive = false;
                break;
            default:
                break;
        }
    }

    /**
     * {@link android.media.AudioDeviceInfo#getType()} of the routed device matching
     * {@code deviceId} among {@code flags} (inputs or outputs), or -1 if none match (Default
     * row, USB-direct entry, or nothing connected).
     */
    private int audioDeviceType(AudioManager audioManager, int deviceId, int flags) {
        if (deviceId <= 0) return -1;
        for (android.media.AudioDeviceInfo d : audioManager.getDevices(flags)) {
            if (d.getId() == deviceId) return d.getType();
        }
        return -1;
    }

    /**
     * Check whether the rig is connected. Two cases: rigBaseClass not created, or serial port connection failed.
     *
     * @return whether connected
     */
    public boolean isRigConnected() {
        if (baseRig == null) {
            return false;
        } else {
            return baseRig.isConnected();
        }
    }

    /** Whether the rig's connector believes the last PTT write was delivered. */
    private boolean lastPttWriteReachedRig() {
        if (baseRig == null) return false;
        BaseRigConnector connector = baseRig.getConnector();
        // No connector at all means nothing was written; treat as undelivered so
        // the latch stays armed rather than silently forgiving a lost unkey.
        return connector != null && connector.isLastPttWriteOk();
    }

    /**
     * Send PTT-off if we still owe the rig one, and clear the debt when it lands.
     *
     * <p>Called wherever a CAT link may have just come back: after a cable
     * reconnect, and at every slot boundary as a backstop. Safe to call at any
     * time — it is a no-op unless an unkey is actually outstanding, and CAT
     * PTT-off is idempotent on a rig that is already receiving.
     *
     * <p>This is the recovery for the field failure where a USB brown-out killed
     * the port mid-transmission and the rig stayed keyed for 97 seconds while the
     * port itself was back within two.
     *
     * @return true if an unkey was owed and has now been sent successfully
     */
    public boolean retryPendingUnkey() {
        if (!pttSafetyLatch.needsUnkey()) return false;
        if (baseRig == null || !baseRig.isConnected()) return false;
        fileLog("PTT: unkey still owed after link loss — re-sending PTT-off");
        baseRig.setPTT(false);
        boolean ok = lastPttWriteReachedRig();
        pttSafetyLatch.onUnkeyAttempted(ok);
        fileLog("PTT: unkey retry " + (ok ? "delivered" : "FAILED, still owed"));
        return ok;
    }

    /**
     * Whether the connected rig has answered at least one CAT probe since the
     * current connection came up. Backs the USB Diagnostics "CAT Response" check:
     * the serial port can open ({@link #isRigConnected()}) while the rig never
     * replies — wrong baud rate, wrong CAT protocol, or a powered-but-silent
     * adapter — and this flag distinguishes "link up" from "rig actually talking".
     * Reset to false on every (re)connect and set true in {@link #markRigResponded()}.
     *
     * @return true once a valid CAT reply has been seen on the live connection
     */
    public boolean hasRigRespondedToCat() {
        return catLiveness.hasSeenResponse();
    }

    /**
     * The USB serial port the current rig connector drives, or null when the rig
     * is not on a USB cable (Bluetooth, network, nothing). Backs the USB
     * Diagnostics "CAT Port" row — on a dual-UART chip that row is what tells
     * the operator they are on the Standard port when their rig wants Enhanced
     * (issue #817).
     */
    public CableSerialPort.SerialPort connectedCableSerialPort() {
        if (baseRig == null) return null;
        BaseRigConnector connector = baseRig.getConnector();
        if (connector instanceof CableConnector) {
            return ((CableConnector) connector).getSerialPort();
        }
        return null;
    }

    /**
     * Whether a CAT reply can be expected on the current link at all. False in the
     * FT-710 cable mode, where the read loop is deliberately never started (see
     * {@link CableSerialPort#isFt710WriteOnlyCatMode}) — so "CAT Response: fail"
     * is the designed state there, not a fault.
     */
    public boolean isCatReadExpected() {
        return !CableSerialPort.isFt710WriteOnlyCatMode(GeneralVariables.instructionSet,
                GeneralVariables.connectMode, GeneralVariables.controlMode);
    }

    /**
     * Re-trigger the current rig's CAT connection. Backs the tap-to-reconnect
     * status chip: Bluetooth often only connects on the second attempt, so this
     * reuses the connector's existing connect() path (which, for Bluetooth, runs
     * socketConnect() again). No-op when no rig/connector is configured.
     */
    public void reconnectRig() {
        if (baseRig == null || baseRig.getConnector() == null) {
            return;
        }
        setCatConnectionState(CatConnectionState.CONNECTING);
        baseRig.getConnector().connect();
    }

    /** A transmission or tune carrier is on the air (rig-handoff view). */
    public boolean isTransmittingForHandoff() {
        return ft8TransmitSignal != null
                && (ft8TransmitSignal.isTransmitting() || ft8TransmitSignal.isTuning());
    }

    /**
     * Stop whatever is on the air because a sibling app is taking the rig over, and
     * disarm auto-TX so the next cycle does not key a rig we no longer hold.
     */
    public void stopTransmitForHandoff() {
        if (ft8TransmitSignal == null) return;
        ft8TransmitSignal.stopTune();
        ft8TransmitSignal.setTransmitting(false);
        ft8TransmitSignal.setActivated(false);
    }

    /**
     * Let go of the rig for a sibling app: close the CAT link (which also ends its
     * auto-reconnect loop) and rebuild the audio input, which — with
     * {@code RigHandoffGate} already set — comes back up on the phone's own input
     * instead of the rig's USB audio. The rebuild runs off the main thread because it
     * joins the old capture thread.
     */
    public void releaseRigForHandoff() {
        fileLog("RigHandoff: releasing rig (connected=" + isRigConnected() + ")");
        // Armed auto-TX would otherwise fire next cycle with no rig: PTT to a closed
        // port and the tones out of the phone speaker.
        if (ft8TransmitSignal != null) {
            ft8TransmitSignal.setActivated(false);
        }
        // A PTT-off that never reached the rig must be settled while the port is still
        // open; after disconnect() there is nothing left to send it through.
        retryPendingUnkey();
        if (baseRig != null && baseRig.getConnector() != null) {
            baseRig.getConnector().disconnect();
        }
        Thread t = new Thread(this::reinitializeAudioInput, "RigHandoffRelease");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Take the rig back after a handoff (or after a sibling confirmed it let go).
     * Deliberately gentle: a healthy link and a live USB audio stream are left alone, so
     * a redundant call never punches a capture gap into a decode in progress.
     */
    public void reclaimRigAfterHandoff() {
        boolean connected = isRigConnected();
        boolean usbAudioWanted = com.k1af.ft8af.handoff.RigHandoffGate.mayOpenUsbAudioInput(
                GeneralVariables.audioInputDeviceId, GeneralVariables.usbAudioInputVendorId);
        boolean usbAudioLive = hamRecorder != null
                && hamRecorder.getMicRecorder().isUsingUsbDirect();
        fileLog("RigHandoff: reclaiming rig (connected=" + connected
                + " usbAudioWanted=" + usbAudioWanted + " usbAudioLive=" + usbAudioLive + ")");
        if (!connected) {
            if (baseRig != null && baseRig.getConnector() != null) {
                reconnectRig();
            } else {
                // Never connected this process: let the port scan drive auto-connect.
                getUsbDevice();
            }
        }
        if (usbAudioWanted && !usbAudioLive) {
            Thread t = new Thread(this::reinitializeAudioInput, "RigHandoffReclaim");
            t.setDaemon(true);
            t.start();
        }
    }

    /**
     * The operator's "Take control of radio" button: a hard reset of this app's hold on
     * the rig. Claims the rig from sibling apps, stops anything on the air, drops the
     * CAT link, asks again for every USB permission this app needs and does not hold
     * (ignoring the dialog cooldown), then reconnects the rig and rebuilds the audio
     * input. See {@link com.k1af.ft8af.handoff.RigHardReset}.
     *
     * @return what was found and what is missing, so the button can tell the operator
     *         whether a permission prompt is coming or everything was already allowed
     */
    public com.k1af.ft8af.handoff.RigHardReset.Result hardResetRigConnection() {
        fileLog("RigReset: hard reset requested (connected=" + isRigConnected()
                + " yieldedTo=" + com.k1af.ft8af.handoff.RigHandoffGate.yieldedTo() + ")");
        // 1. Claim the rig: opens the gate and tells the siblings to let go.
        com.k1af.ft8af.handoff.RigHandoffController handoff =
                com.k1af.ft8af.handoff.RigHandoff.get();
        if (handoff != null) {
            handoff.onForegrounded(System.currentTimeMillis());
        }
        // 2. Tear down. An owed PTT-off goes out while the port is still open.
        stopTransmitForHandoff();
        retryPendingUnkey();
        final boolean hadConnector = baseRig != null && baseRig.getConnector() != null;
        if (hadConnector) {
            baseRig.getConnector().disconnect();
        }
        // 3. Permissions. The serial device is asked for by the reconnect below.
        UsbPermissionThrottle.forgetAll();
        final boolean usbCable = GeneralVariables.connectMode == ConnectMode.USB_CABLE;
        final java.util.List<com.k1af.ft8af.handoff.RigHardReset.UsbId> attached = attachedUsbIds(usbCable);
        final int found = com.k1af.ft8af.handoff.RigHardReset.rigDevices(attached).size();
        final int missing = com.k1af.ft8af.handoff.RigHardReset.missingPermission(attached).size();
        fileLog("RigReset: rig USB devices found=" + found + " missingPermission=" + missing);
        final int asked = requestMissingUsbAudioPermissions(attached);
        // 4. Reconnect once the siblings have had time to release.
        final com.k1af.ft8af.handoff.RigHardReset.Reconnect plan =
                com.k1af.ft8af.handoff.RigHardReset.planReconnect(
                        usbCable, hadConnector);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            fileLog("RigReset: reconnecting (" + plan + ", permissionDialogs=" + asked + ")");
            switch (plan) {
                case SCAN_USB:
                    getUsbDevice();
                    break;
                case RECONNECT_EXISTING:
                    reconnectRig();
                    break;
                default:
                    break;
            }
            // Unconditional, unlike the gentle reclaim: this is the hard reset.
            Thread t = new Thread(this::reinitializeAudioInput, "RigHardReset");
            t.setDaemon(true);
            t.start();
        }, com.k1af.ft8af.handoff.RigHardReset.RECONNECT_DELAY_MS);
        return new com.k1af.ft8af.handoff.RigHardReset.Result(found, missing, usbCable);
    }

    /**
     * Every attached USB device, tagged with how this app would use it: the operator's
     * configured audio device, and (in USB-cable mode) a serial port for the CAT link.
     */
    private java.util.List<com.k1af.ft8af.handoff.RigHardReset.UsbId> attachedUsbIds(boolean usbCable) {
        java.util.List<com.k1af.ft8af.handoff.RigHardReset.UsbId> ids = new ArrayList<>();
        Context context = GeneralVariables.getMainContext();
        if (context == null) return ids;
        UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usbManager == null) return ids;
        java.util.List<CableSerialPort.SerialPort> ports = usbCable
                ? CableSerialPort.listSerialPorts(context)
                : new ArrayList<CableSerialPort.SerialPort>();
        for (UsbDevice d : usbManager.getDeviceList().values()) {
            boolean audio = GeneralVariables.isConfiguredUsbAudioInput(
                    d.getVendorId(), d.getProductId())
                    || GeneralVariables.isConfiguredUsbAudioOutput(
                    d.getVendorId(), d.getProductId());
            boolean serial = false;
            for (CableSerialPort.SerialPort p : ports) {
                if (p.deviceId == d.getDeviceId()) {
                    serial = true;
                    break;
                }
            }
            ids.add(new com.k1af.ft8af.handoff.RigHardReset.UsbId(d.getVendorId(), d.getProductId(),
                    audio, serial, usbManager.hasPermission(d)));
        }
        return ids;
    }

    /**
     * Raise a permission dialog for each configured USB audio device this app may not
     * open. A grant rebinds the audio input (see {@link #requestUsbPermissionIfNeeded}).
     */
    private int requestMissingUsbAudioPermissions(
            java.util.List<com.k1af.ft8af.handoff.RigHardReset.UsbId> attached) {
        Context context = GeneralVariables.getMainContext();
        if (context == null) return 0;
        UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usbManager == null) return 0;
        int asked = 0;
        for (com.k1af.ft8af.handoff.RigHardReset.UsbId id : com.k1af.ft8af.handoff.RigHardReset.audioDevicesToAsk(attached)) {
            for (UsbDevice d : usbManager.getDeviceList().values()) {
                if (d.getVendorId() == id.vendorId && d.getProductId() == id.productId) {
                    fileLog(String.format("RigReset: asking USB permission for audio %04X:%04X",
                            id.vendorId, id.productId));
                    requestUsbPermissionIfNeeded(d);
                    asked++;
                    break;
                }
            }
        }
        return asked;
    }

    /**
     * Get the serial port device list
     */
    public void getUsbDevice() {
        serialPorts =
                CableSerialPort.listSerialPorts(GeneralVariables.getMainContext());
        mutableSerialPorts.postValue(serialPorts);
    }


    // ---- Bluetooth SCO (hands-free audio link) -------------------------------
    //
    // All entry points below go through ScoLinkCoordinator (one ScoLinkTracker
    // driven on the main thread) so that (a) a link that is already being built
    // is never stopped and restarted underneath itself, (b) a start that fails
    // or a link that drops is retried, bounded, (c) once the link is up the
    // AudioRecord is verified to be capturing from it, and (d) requests from
    // the TX executor and the main-thread broadcasts/timers are applied in
    // order, never interleaved. Issue #759 (Android 8.x: Bluetooth RX dead).

    /**
     * Whether this app currently holds a SCO session (CONNECTING or CONNECTED),
     * per the tracker rather than {@code AudioManager.isBluetoothScoOn()} — see
     * {@link ScoLinkCoordinator#isLinkUpOrPending()}. Snapshotted by the keying
     * path into {@link #isScoHeldForTx()}; the TX path must read that snapshot,
     * not this live value, because keying stops SCO before the audio starts.
     */
    public boolean isScoLinkUpOrPending() {
        return scoLink.isLinkUpOrPending();
    }

    /**
     * Whether our own SCO link was up (or coming up) when the current over or
     * tune carrier was keyed. Read by the TX path, which must not steer Default
     * output onto a Bluetooth sink unless our own SCO link is the thing
     * displacing the media route (see {@code AudioOutputRoutingPolicy}). Stable
     * for the whole over even though {@code beginKeying()} has already asked
     * the tracker to drop the link (Copilot review on #790, {@link TxScoLatch}).
     */
    public boolean isScoHeldForTx() {
        return txScoLatch.heldForTx();
    }

    /**
     * Address of the device our SCO link was on when the current over was
     * keyed, or null when unknown (see {@link TxScoLatch#scoAddress()}).
     */
    public String scoAddressForTx() {
        return txScoLatch.scoAddress();
    }

    /**
     * Address of the SCO device the mic is being captured from right now, or
     * null when the capture is not on SCO / the platform withholds it. Read at
     * keying time, before SCO is stopped, so the TX path knows which of several
     * hands-free devices actually carries our link.
     */
    private String routedScoInputAddress() {
        if (hamRecorder == null) return null;
        MicRecorder mic = hamRecorder.getMicRecorder();
        return mic == null ? null : mic.routedScoInputAddress();
    }

    private final Handler scoHandler = new Handler(Looper.getMainLooper());
    private final ScoLinkCoordinator scoLink = ScoLinkCoordinator.onMainThread(
            new ScoLinkCoordinator.Sink() {
                @Override
                public void startSco() {
                    AudioManager audioManager = scoAudioManager();
                    if (audioManager == null) return;
                    audioManager.setBluetoothScoOn(true);
                    audioManager.startBluetoothSco();//71ms
                    audioManager.setSpeakerphoneOn(false);//enter headset mode
                }

                @Override
                public void stopScoForRestart() {
                    AudioManager audioManager = scoAudioManager();
                    if (audioManager != null) audioManager.stopBluetoothSco();
                }

                @Override
                public void stopSco() {
                    AudioManager audioManager = scoAudioManager();
                    if (audioManager == null) return;
                    audioManager.setBluetoothScoOn(false);
                    audioManager.stopBluetoothSco();
                    audioManager.setSpeakerphoneOn(true);//exit headset mode
                }

                @Override
                public void verifyMicRouting() {
                    verifyMicOnScoLink();
                }

                @Override
                public void log(String message) {
                    GeneralVariables.fileLog(message);
                }
            });

    private AudioManager scoAudioManager() {
        Context ctx = GeneralVariables.getMainContext();
        if (ctx == null) return null;
        return (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
    }

    /** Bring SCO up (after TX). Idempotent while a link is pending/up. */
    public void startSco() {
        AudioManager audioManager = scoAudioManager();
        if (audioManager == null) return;
        if (!audioManager.isBluetoothScoAvailableOffCall()) {
            //Bluetooth device does not support recording
            ToastMessage.show(getStringFromResource(R.string.does_not_support_recording));
            return;
        }
        scoLink.requestOn("startSco", null);
    }

    /** Take SCO down (before TX). No-op unless we asked for it. */
    public void stopSco() {
        scoLink.requestOff("stopSco", null);
    }

    /** Enter Bluetooth headset mode: SCO up for RX audio from the rig. */
    public void setBlueToothOn() {
        AudioManager audioManager = scoAudioManager();
        if (audioManager == null) return;
        if (!audioManager.isBluetoothScoAvailableOffCall()) {
            //Bluetooth device does not support recording
            ToastMessage.show(getStringFromResource(R.string.does_not_support_recording));
        }
        scoLink.requestOn("setBlueToothOn", () -> {
            /*
            MODE_NORMAL corresponds to music playback. For speaker output, call audioManager.setSpeakerphoneOn(true).
            For headset or earpiece, set mode to MODE_IN_CALL (pre-3.0) or MODE_IN_COMMUNICATION (3.0+).
            Stays NORMAL on purpose: TX audio goes out over A2DP (SCO is dropped
            around PTT), and an in-call mode would pull media to the earpiece.
             */
            audioManager.setMode(AudioManager.MODE_NORMAL);//178ms
            //entering Bluetooth headset mode
            ToastMessage.show(getStringFromResource(R.string.bluetooth_headset_mode));
        });
    }

    /** Leave Bluetooth headset mode. */
    public void setBlueToothOff() {
        AudioManager audioManager = scoAudioManager();
        if (audioManager == null) return;
        scoLink.requestOff("setBlueToothOff", () -> {
            audioManager.setMode(AudioManager.MODE_NORMAL);
            //leaving Bluetooth headset mode
            ToastMessage.show(getStringFromResource(R.string.bluetooth_Headset_mode_cancelled));
        });
    }

    /**
     * {@code AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED} landed (main thread).
     * Logs every transition, retries a failed/dropped link while we want it,
     * and once CONNECTED makes sure the mic is really on the headset.
     */
    public void onScoAudioStateUpdated(int state, int previousState) {
        scoLink.onStateUpdated(state, previousState);
    }

    /**
     * SCO is up: is the AudioRecord capturing from it? Android's own recipe is
     * to create the record only after SCO_AUDIO_STATE_CONNECTED; ours already
     * exists (opened at app start on the built-in mic), and on some builds -
     * Oreo in the field - the force-use change never re-routes it. Rebuild it
     * so the fresh open picks the headset.
     */
    private void verifyMicOnScoLink() {
        if (!scoLink.isWanted()
                || scoLink.linkState() != AudioManager.SCO_AUDIO_STATE_CONNECTED
                || hamRecorder == null) {
            return;
        }
        MicRecorder mic = hamRecorder.getMicRecorder();
        int routed = mic.routedInputDeviceType();
        int chosen = mic.chosenInputDeviceType();
        boolean reinit = ScoLinkTracker.needsMicReinit(routed, chosen);
        GeneralVariables.fileLog("SCO: mic routedType=" + routed + " chosenType=" + chosen
                + (reinit ? " -> rebuilding AudioRecord on the SCO link" : " ok"));
        if (!reinit) return;
        reinitializeAudioInput();
        scoHandler.postDelayed(() -> {
            if (hamRecorder == null) return;
            GeneralVariables.fileLog("SCO: mic after rebuild routedType="
                    + hamRecorder.getMicRecorder().routedInputDeviceType());
        }, ScoLinkCoordinator.MIC_ROUTE_CHECK_DELAY_MS);
    }

    /**
     * Check whether Bluetooth is connected
     *
     * @return whether connected
     */
    @SuppressLint("MissingPermission")
    public boolean isBTConnected() {
        // On Android 12+, getProfileConnectionState requires BLUETOOTH_CONNECT.
        // ComposeMainActivity.onCreate asks for it asynchronously, so on the first launch this
        // method may run before the user has answered the prompt — return false rather than crash.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Context ctx = GeneralVariables.getMainContext();
            if (ctx == null
                    || ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT)
                            != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        BluetoothAdapter blueAdapter = BluetoothAdapter.getDefaultAdapter();
        if (blueAdapter == null) return false;

        try {
            //Bluetooth headset, supports voice input and output
            int headset = blueAdapter.getProfileConnectionState(BluetoothProfile.HEADSET);
            int a2dp = blueAdapter.getProfileConnectionState(BluetoothProfile.A2DP);
            return headset == BluetoothAdapter.STATE_CONNECTED || a2dp == BluetoothAdapter.STATE_CONNECTED;
        } catch (SecurityException se) {
            return false;
        }
    }

    // Per-dispatch, immutable payload. One instance per afterDecode() call — never shared
    // and mutated between submissions — so overlapping decode passes (#398) each get their
    // own message list processed instead of racing/clobbering a single shared field.
    static final class GetQTHRunnable implements Runnable {
        private final MainViewModel mainViewModel;
        private final ArrayList<Ft8Message> messages;

        GetQTHRunnable(MainViewModel mainViewModel, ArrayList<Ft8Message> messages) {
            this.mainViewModel = mainViewModel;
            this.messages = messages;
        }

        /** The decode pass this task resolves locations for (bound at construction). */
        ArrayList<Ft8Message> messages() {
            return messages;
        }

        @Override
        public void run() {
            CallsignDatabase.getMessagesLocation(
                    GeneralVariables.callsignDatabase.getDb(), messages);
            // Entity/state flags are now populated — fire Needed-DX alerts before the UI refresh.
            mainViewModel.dxAlertNotifier.processDecodes(messages);
            mainViewModel.publishFt8MessageList();
        }
    }

    // Per-dispatch, immutable payload (see GetQTHRunnable): a fresh instance per transmit so
    // a re-entrant TX/tune can't clobber baseRig/message on a worker still playing the prior
    // waveform (the same shared-Runnable hazard fixed in IcomAudioUdp).
    static final class SendWaveDataRunnable implements Runnable {
        private final BaseRig baseRig;
        private final Ft8Message message;

        SendWaveDataRunnable(BaseRig baseRig, Ft8Message message) {
            this.baseRig = baseRig;
            this.message = message;
        }

        /** The message whose waveform this task sends (bound at construction). */
        Ft8Message message() {
            return message;
        }

        @Override
        public void run() {
            if (baseRig != null && message != null) {
                baseRig.sendWaveData(message);//actual generated data is 12.64+0.04 seconds; 0.04 is zero-padded data
            }
        }
    }

    @Override
    protected void onCleared() {
        super.onCleared();
        // The liveness watchdog otherwise only stops on disconnect/error/stale; if the
        // ViewModel is cleared while still "connected" the Timer thread would keep probing
        // the rig indefinitely. Tear it down here too.
        stopCatLivenessWatchdog();
        // The rig's own poll Timers (IcomRig's dial follow and meter polls) are
        // cancelled only by onDisconnecting(), which connectRig() and the
        // disconnect path run — a cleared ViewModel did not. Without this a
        // non-daemon Timer and the rig it holds stay alive, polling a connector
        // nobody owns any more (Copilot review on #789).
        releaseRigOnClear(baseRig);
        // Drop the SCO retry/timeout timers and balance an outstanding start,
        // else a retained ViewModel keeps restarting SCO after the activity is
        // gone and AudioService is left holding our request.
        scoLink.shutdown();
        PskReporterSender.INSTANCE.stop();
        WsjtxUdpService.INSTANCE.stop();
        getQTHThreadPool.shutdown();
        sendWaveDataThreadPool.shutdown();
    }

    /**
     * The rig half of {@link #onCleared()}: run the rig's teardown hook so its
     * poll timers stop with the ViewModel. A static seam because this class
     * cannot be constructed in a unit test (the constructor starts the audio
     * recorder, the FT8 listener and its thread pools), so
     * {@code MainViewModelRigCleanupTest} exercises the hook wiring through
     * this method with a recording rig. Null-safe: nothing to release before a
     * rig was ever connected.
     */
    static void releaseRigOnClear(BaseRig rig) {
        if (rig != null) {
            rig.onDisconnecting();
        }
    }

    private static final String ACTION_USB_AUDIO_PERMISSION =
            "com.k1af.ft8af.USB_AUDIO_PERMISSION";

    /**
     * Request USB audio device permission if not already granted.
     * Mirrors ConfigFragment.requestUsbPermissionIfNeeded().
     */
    public void requestUsbPermissionIfNeeded(UsbDevice device) {
        if (device == null) return;
        Context context = GeneralVariables.getMainContext();
        if (context == null) return;
        UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usbManager == null) return;

        if (usbManager.hasPermission(device)) {
            Log.d(TAG, "USB audio device already has permission");
            return;
        }

        // Same nag-storm containment as the serial path (CableSerialPort.connect):
        // a flapping link re-fires the ATTACH handler per bounce, and each call here
        // raised a fresh system dialog for the audio device.
        if (!UsbPermissionThrottle.shouldRequestNow(
                device.getVendorId(), System.currentTimeMillis())) {
            fileLog(String.format("usbPermission: audio request for vendor 0x%04x throttled"
                    + " (asked <%ds ago)", device.getVendorId(),
                    UsbPermissionThrottle.REQUEST_COOLDOWN_MS / 1000));
            return;
        }
        UsbPermissionThrottle.markRequested(device.getVendorId(), System.currentTimeMillis());

        Log.d(TAG, "Requesting USB permission for audio device: " + device.getProductName());
        PendingIntent permissionIntent = UsbPermissionIntentsKt.createUsbPermissionIntent(
                context, ACTION_USB_AUDIO_PERMISSION);

        BroadcastReceiver permReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (ACTION_USB_AUDIO_PERMISSION.equals(intent.getAction())) {
                    boolean granted = intent.getBooleanExtra(
                            UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    Log.d(TAG, "USB audio permission " + (granted ? "granted" : "denied"));
                    GeneralVariables.fileLog("USB audio permission "
                            + (granted ? "granted" : "denied"));
                    try { ctx.unregisterReceiver(this); } catch (Exception ignored) {}
                    if (granted) {
                        // The recorder was constructed before this permission
                        // existed and fell back to the built-in mic (see
                        // MicRecorder.openUsbAudioInput's hasPermission check).
                        // Now that we're allowed to open the device, rebind the
                        // input so RX actually uses the USB sound card. TX is
                        // immune to this bug because it opens the device lazily
                        // at transmit time, always after this grant.
                        reinitializeAudioInput();
                    }
                }
            }
        };

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(permReceiver,
                    new IntentFilter(ACTION_USB_AUDIO_PERMISSION),
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(permReceiver,
                    new IntentFilter(ACTION_USB_AUDIO_PERMISSION));
        }
        usbManager.requestPermission(device, permissionIntent);
    }

}
