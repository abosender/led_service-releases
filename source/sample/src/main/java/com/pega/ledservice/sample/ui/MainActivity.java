package com.pega.ledservice.sample.ui;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.AdapterView;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.pega.ledservice.aidl.LedContract;
import com.pega.ledservice.aidl.LedState;
import com.pega.ledservice.sample.ControlLink;
import com.pega.ledservice.sample.R;
import com.pega.ledservice.sample.aidl.AidlLink;
import com.pega.ledservice.sample.ble.BleLink;
import com.pega.ledservice.sample.wifi.WifiLink;
import com.pega.ledservice.transport.BlePermissions;
import com.pega.ledservice.transport.LedJson;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One-page demo client for the LED service, laid out and wired like the reference
 * XlightboxApp control panel. The screen itself knows nothing about binders, HTTP
 * or GATT: it holds one {@link ControlLink}, picked by the {@code modeSpinner}, and
 * every board operation goes through it. {@code AIDL} uses the LED Service app,
 * {@code Wi-Fi direct} and {@code BLE direct} talk to the board themselves, and all
 * three answer with the same callbacks.
 *
 * <p>The activity owns the widgets only. The link binds or connects, polls the
 * state and returns results; its {@link ControlLink.Listener} is mirrored here into
 * the status line, the pills, the preview and the log pane. Every write is
 * asynchronous, so the UI thread never blocks: the outcome arrives in
 * {@link ControlLink.Listener#onResult} and is printed in the log pane.
 *
 * <p>Widgets have exactly one writer each: either the user gesture (which sends to
 * the board through the link) or {@link #renderState(LedState)} (guarded by
 * {@link #updatingUi}), never both for the same value.
 */
public class MainActivity extends Activity {

    /** logcat tag of the sample: the log pane and logcat carry the same lines. */
    private static final String TAG = "LedSample";
    private static final int MAX_LOG_LINES = 200;

    /** The three control paths offered by {@code modeSpinner}, in its order. */
    private static final String MODE_AIDL = "aidl";
    private static final String MODE_WIFI = "wifi";
    private static final String MODE_BLE = "ble";
    private static final String[] MODES = {MODE_AIDL, MODE_WIFI, MODE_BLE};
    /** Request code for the BLE runtime permissions (BLE direct mode only). */
    private static final int REQUEST_BLE_PERMISSIONS = 1;
    /** Launch-time request: the nearby-devices prompt belongs to app start, not to a pill tap. */
    private static final int REQUEST_BLE_PERMISSIONS_STARTUP = 2;
    /**
     * Upper bound for waiting on the previous link to close. The service's own
     * disconnect waits behind a BLE scan (15 s) plus the settle window (2.5 s), so
     * anything shorter would give up on an attempt that is about to succeed.
     */
    private static final long RELEASE_TIMEOUT_MS = 20000L;

    private static final int MAX_LEDS = LedRingView.MAX_LEDS;
    /**
     * Seek bar ranges, fixed by the designed layout: both period bars keep the
     * 500 ms step of XlightboxApp, the trail bar counts LEDs from 1.
     */
    private static final int PERIOD_MAX = 9;          // 0..9  -> 500..5000 ms
    private static final int FLOW_SPEED_MAX = 5;      // 0..5  -> 500..3000 ms
    private static final int TAIL_MAX = 7;            // 0..7  -> 1..8 LEDs
    private static final int TAIL_CEILING = TAIL_MAX + 1;
    private static final int PERIOD_STEP_MS = 500;
    private static final int LED_COUNT_MAX = 71;

    /** Gamma seek bar: 0.5 .. 3.0 in 0.1 steps (progress 5 -> 1.0). */
    private static final float GAMMA_MIN = 0.5f;
    private static final float GAMMA_MAX = 3.0f;
    private static final float GAMMA_STEP = 0.1f;
    private static final int GAMMA_MAX_PROGRESS = Math.round((GAMMA_MAX - GAMMA_MIN) / GAMMA_STEP);

    /** Same defaults as the reference app before any board state arrives. */
    private static final int DEFAULT_BRIGHTNESS = 100;
    /** Firmware 2.2.7+ ships 30 LEDs by default; the board's count replaces this on connect. */
    private static final int DEFAULT_LED_COUNT = 30;
    private static final int DEFAULT_BREATHE_PERIOD_MS = 1500;
    private static final int DEFAULT_BREATHE_MIN = 0;
    private static final int DEFAULT_FLOW_PERIOD_MS = 1000;
    private static final int DEFAULT_FLOW_TAIL = 4;
    private static final float DEFAULT_FLOW_GAMMA = 0.9f;
    /** Firmware output ceiling assumed until {@code getInfoJson()} says otherwise. */
    private static final int DEFAULT_MAX_OUTPUT = 128;

    /** Shown in the header when a value is not known yet. */
    private static final String UNKNOWN = "\u2014";
    /** Pulls the MTU out of the service's link description (BLE only). */
    private static final Pattern MTU_PATTERN = Pattern.compile("MTU (\\d+)");
    /**
     * Pulls the BLE address out of the link description, e.g.
     * {@code "BLE E8:3D:C1:8E:D9:86 · -62 dBm · MTU 517"}. This is the live link's
     * own address, so the header never has to learn it from {@code /api/v1/info}.
     */
    private static final Pattern BLE_ADDRESS_PATTERN =
            Pattern.compile("([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})");

    private static final String WIFI_SSID = "Xlightbox";
    private static final String WIFI_PASSWORD = "12345678";

    /** Preset row: white, warm, red, orange, yellow, green, cyan, blue. */
    private static final int[] PRESET_COLORS = {
            0xFFFFFFFF,
            0xFFFFAA46,
            0xFFFF2A2A,
            0xFFFF7F00,
            0xFFFFD400,
            0xFF00D26A,
            0xFF00E5FF,
            0xFF2A6BFF,
    };

    /** Marks the colour circles this class adds to {@code presetColorRow}. */
    private static final String SWATCH_TAG = "preset_swatch";

    /** A queued request body, so a gesture never builds or sends anything twice. */
    private interface Body {
        JSONObject build() throws JSONException;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private final GradientDrawable[] swatchBackgrounds = new GradientDrawable[PRESET_COLORS.length];
    /** Base palette shared by reference with {@link #preview}. */
    private final int[] pixelColors = new int[MAX_LEDS];
    /** Painted over {@link #pixelColors} while the board reports {@code on == false}. */
    private final int[] offColors = new int[MAX_LEDS];

    /** The selected control path, and the mode name the pills and headers report. */
    private ControlLink link;
    private String mode = MODE_AIDL;
    /** Position currently shown by {@code modeSpinner}; startup echoes must not relink. */
    private int modePosition;
    /** True while views are written from a board state, so listeners skip the write back. */
    private boolean updatingUi;
    /** True until the first layout pass finished; spinners fire a synthetic selection at start. */
    private boolean ignoreSpinnerEvents = true;
    /** Number of sliders the user is dragging right now; replies must not move them. */
    private int activeDrags;

    /** LED count from the last board state; the ring preview and Rainbow use it. */
    private int ledCount = DEFAULT_LED_COUNT;
    /** Firmware output ceiling from {@code getInfoJson()}; preview exposure only. */
    private int previewMaxOutput = DEFAULT_MAX_OUTPUT;
    /** Which link the service reported as live; drives the "No link" label only. */
    private int activeTransport = LedContract.TRANSPORT_NONE;
    /**
     * The link the user picked, whether the attempt is still running, failed or
     * succeeded; drives the highlighted pill. Only an explicit disconnect, a
     * pill-off tap or a service unbind clears it, so a failed attempt stays visible.
     */
    private int selectedTransport = LedContract.TRANSPORT_NONE;
    /**
     * The transport the user last asked for, kept until that attempt reports back.
     * The service queues connect taps on one worker, so a superseded attempt can
     * still report CONN_CONNECTING/CONN_CONNECTED after the user moved on; only the
     * requested transport may claim the selection.
     */
    private int requestedTransport = LedContract.TRANSPORT_NONE;
    /**
     * The link of the mode the user just left, kept alive until it reports that it
     * holds nothing. The service queues its {@code disconnect()} behind a blocking
     * scan, so an AIDL link can take seconds to let go of the radio; building the new
     * link before that report puts two GATT clients on the same peer, and the
     * firmware accepts one central.
     */
    private ControlLink releasing;
    /** True between {@link #switchMode} and {@link #finishSwitch}; the new link is not built yet. */
    private boolean switching;
    /** Pill tapped while {@link #switching}; served by {@link #finishSwitch}. */
    private int deferredTransport = LedContract.TRANSPORT_NONE;
    /** Ends a mode switch that waited too long for the previous link to close. */
    private final Runnable releaseTimeout = () -> {
        log("· release timeout · opening " + modeName(mode) + " anyway");
        finishSwitch();
    };
    private int revision;
    private String firmwareVersion = "";
    /**
     * The board's BLE address, taken from the live link rather than from
     * {@code /api/v1/info}: the service reports it inside its link description
     * ({@code "BLE E8:3D:C1:8E:D9:86 · -62 dBm · MTU 517"}), and the direct BLE mode
     * reports its own connected device the same way.
     *
     * <p>{@code info.deviceId} is deliberately <em>not</em> used: it is the board's
     * AP MAC, which differs from the BLE address in the last octet only (…:85 vs
     * …:86) and is the address the user sees for this board in the phone's Wi-Fi
     * settings. Printing the AP MAC beside {@code fw} therefore claims a radio that
     * is not the one carrying the live link.
     */
    /**
     * Set when a connect reports CONNECTED: the service's {@code getInfoJson()} may
     * still be cold at that instant (BLE fills it after the link is up), so the first
     * state push that follows re-reads the identity instead of leaving the header
     * without {@code fw}. Cleared by that read; a cache read, never a request.
     */
    private boolean infoReadPending;
    /** Last link description from {@code connectionInfo()}; source of the MTU label and of the BLE-address fallback. */
    private String linkInfo = "";
    /** Colour the next ring tap starts from, and what the hint line reports. */
    private int pendingColor = 0xFFFFAA46;
    /**
     * Board power flag from the last state. False keeps the ring dark and the
     * preview parked; the base palette is never touched while it is false.
     */
    private boolean lightsOn = true;

    /** Effect maths + frame clock for the on-screen ring; never touches the binder. */
    private PreviewController preview;
    /**
     * Curve positions last applied to each spinner from the board state (or the
     * defaults). AdapterView posts its selection callback, so by the time it runs
     * {@link #updatingUi} is already false; comparing against these values is what
     * keeps a programmatic selection from being sent back as a request.
     */
    private int reportedBreatheCurve = LedContract.CURVE_COSINE;
    private int reportedFlowCurve = LedContract.CURVE_LINEAR;

    private View statusDot;
    private TextView statusText;
    private TextView wifiPill;
    private TextView blePill;
    private TextView metaText;
    private TextView detailText;
    private TextView ringCaption;
    private LedRingView ledRing;
    private RainbowSwatchView randomSwatch;
    private LinearLayout presetColorRow;
    private TextView tapHint;
    private TextView brightnessLabel;
    private SeekBar brightnessSeek;
    private TextView ledCountLabel;
    private SeekBar ledCountSeek;
    private RadioGroup effectGroup;
    private RadioButton effectStaticRadio;
    private RadioButton effectBreatheRadio;
    private RadioButton effectFlowRadio;
    private Switch powerSwitch;
    private LinearLayout breathePanel;
    private TextView periodLabel;
    private SeekBar periodSeek;
    private TextView minLabel;
    private SeekBar minSeek;
    private Spinner curveSpinner;
    private LinearLayout flowPanel;
    private TextView flowSpeedLabel;
    private SeekBar flowSpeedSeek;
    private TextView tailLabel;
    private SeekBar tailSeek;
    private TextView gammaLabel;
    private SeekBar gammaSeek;
    private Spinner flowCurveSpinner;
    private Spinner saveModeSpinner;
    private Spinner modeSpinner;
    private CheckBox showLogCheck;
    private LinearLayout logContainer;
    private TextView logText;
    /** The log's ScrollView (no id in the designed layout); follows the newest line. */
    private ScrollView logScroll;

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        findViews();
        preview = new PreviewController(ledRing, null);
        // The board draws breathe/flow itself; the ring only mirrors the phase.
        preview.setNativeEffects(true);
        buildPresetSwatches();
        wireActions();
        applyDefaults();
        main.post(() -> ignoreSpinnerEvents = false);
        // AIDL is the default path and the spinner's first entry: one link, no network.
        switchMode(0);
        // Ask for the nearby-devices permission as soon as the screen is up, so the
        // first BLE attempt never starts from "no permission yet" whichever mode is
        // chosen. Posted so the window is focused before the system prompt appears.
        findViewById(android.R.id.content).post(this::askBlePermissionsOnLaunch);
    }

    /** One prompt at app start for every Bluetooth permission the direct BLE path needs. */
    private void askBlePermissionsOnLaunch() {
        String[] missing = BlePermissions.missing(this);
        if (missing.length == 0) {
            return;
        }
        log("→ request " + String.join(", ", missing));
        requestPermissions(missing, REQUEST_BLE_PERMISSIONS_STARTUP);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateDetail();
        resumePreview();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (preview != null && preview.isAnimating()) {
            // The board keeps animating; only the local preview stops.
            preview.stopAnim(false);
        }
    }

    @Override
    protected void onDestroy() {
        if (link != null) {
            // AIDL: unregisters the callback and unbinds. Direct: stops the poll and
            // closes the HTTP/BLE session.
            link.shutdown();
            link = null;
        }
        if (releasing != null) {
            // A mode switch was still waiting for this link to let go of the radio.
            releasing.shutdown();
            releasing = null;
        }
        main.removeCallbacksAndMessages(null);
        if (preview != null) {
            preview.stopAnim(false);
        }
        super.onDestroy();
    }

    private void findViews() {
        statusDot = findViewById(R.id.statusDot);
        statusText = findViewById(R.id.statusText);
        wifiPill = findViewById(R.id.wifiPill);
        blePill = findViewById(R.id.blePill);
        metaText = findViewById(R.id.metaText);
        detailText = findViewById(R.id.detailText);
        ringCaption = findViewById(R.id.ringCaption);
        ledRing = findViewById(R.id.ledRing);
        randomSwatch = findViewById(R.id.randomSwatch);
        presetColorRow = findViewById(R.id.presetColorRow);
        tapHint = findViewById(R.id.tapHint);
        brightnessLabel = findViewById(R.id.brightnessLabel);
        brightnessSeek = findViewById(R.id.brightnessSeek);
        ledCountLabel = findViewById(R.id.ledCountLabel);
        ledCountSeek = findViewById(R.id.ledCountSeek);
        effectGroup = findViewById(R.id.effectGroup);
        effectStaticRadio = findViewById(R.id.effectStaticRadio);
        effectBreatheRadio = findViewById(R.id.effectBreatheRadio);
        effectFlowRadio = findViewById(R.id.effectFlowRadio);
        powerSwitch = findViewById(R.id.powerSwitch);
        breathePanel = findViewById(R.id.breathePanel);
        periodLabel = findViewById(R.id.periodLabel);
        periodSeek = findViewById(R.id.periodSeek);
        minLabel = findViewById(R.id.minLabel);
        minSeek = findViewById(R.id.minSeek);
        curveSpinner = findViewById(R.id.curveSpinner);
        flowPanel = findViewById(R.id.flowPanel);
        flowSpeedLabel = findViewById(R.id.flowSpeedLabel);
        flowSpeedSeek = findViewById(R.id.flowSpeedSeek);
        tailLabel = findViewById(R.id.tailLabel);
        tailSeek = findViewById(R.id.tailSeek);
        gammaLabel = findViewById(R.id.gammaLabel);
        gammaSeek = findViewById(R.id.gammaSeek);
        flowCurveSpinner = findViewById(R.id.flowCurveSpinner);
        saveModeSpinner = findViewById(R.id.saveModeSpinner);
        modeSpinner = findViewById(R.id.modeSpinner);
        showLogCheck = findViewById(R.id.showLogCheck);
        logContainer = findViewById(R.id.logContainer);
        logText = findViewById(R.id.logText);
        // The layout nests the log TextView directly in its ScrollView; the parent
        // is read here because the designed layout gives that ScrollView no id.
        if (logText.getParent() instanceof ScrollView) {
            logScroll = (ScrollView) logText.getParent();
        }
    }

    /** XlightboxApp's start-up values, applied before the first state snapshot. */
    private void applyDefaults() {
        for (int i = 0; i < MAX_LEDS; i++) {
            pixelColors[i] = pendingColor;
            offColors[i] = 0xFF000000;
        }
        updatingUi = true;
        try {
            ledCount = DEFAULT_LED_COUNT;
            preview.setLedCount(ledCount);
            applyPalette();
            preview.setLevels(DEFAULT_BRIGHTNESS, previewMaxOutput);

            brightnessSeek.setMax(100);
            brightnessSeek.setProgress(DEFAULT_BRIGHTNESS);
            brightnessLabel.setText(formatPercent(DEFAULT_BRIGHTNESS));

            ledCountSeek.setMax(LED_COUNT_MAX);
            ledCountSeek.setProgress(ledCount - 1);
            ledCountLabel.setText(Integer.toString(ledCount));

            effectGroup.check(R.id.effectStaticRadio);
            updatePanels();

            periodSeek.setMax(PERIOD_MAX);
            periodSeek.setProgress(periodProgress(DEFAULT_BREATHE_PERIOD_MS));
            periodLabel.setText(formatPeriod(DEFAULT_BREATHE_PERIOD_MS));
            preview.setBreathePeriod(DEFAULT_BREATHE_PERIOD_MS);

            minSeek.setMax(100);
            minSeek.setProgress(DEFAULT_BREATHE_MIN);
            minLabel.setText(formatPercent(DEFAULT_BREATHE_MIN));
            preview.setBreatheMin(DEFAULT_BREATHE_MIN);

            curveSpinner.setSelection(LedContract.CURVE_COSINE);
            reportedBreatheCurve = LedContract.CURVE_COSINE;
            preview.setBreatheCurve(curveAt(reportedBreatheCurve));

            flowSpeedSeek.setMax(FLOW_SPEED_MAX);
            flowSpeedSeek.setProgress(flowProgress(DEFAULT_FLOW_PERIOD_MS));
            flowSpeedLabel.setText(formatRevolution(DEFAULT_FLOW_PERIOD_MS));
            preview.setFlowPeriod(DEFAULT_FLOW_PERIOD_MS);

            tailSeek.setMax(TAIL_MAX);
            tailSeek.setProgress(DEFAULT_FLOW_TAIL - 1);
            tailLabel.setText(formatTail(DEFAULT_FLOW_TAIL));
            preview.setFlowTail(DEFAULT_FLOW_TAIL);

            gammaSeek.setMax(GAMMA_MAX_PROGRESS);
            gammaSeek.setProgress(gammaProgress(DEFAULT_FLOW_GAMMA));
            gammaLabel.setText(formatGamma(DEFAULT_FLOW_GAMMA));
            preview.setFlowGamma(DEFAULT_FLOW_GAMMA);

            flowCurveSpinner.setSelection(LedContract.CURVE_LINEAR);
            reportedFlowCurve = LedContract.CURVE_LINEAR;
            preview.setFlowCurve(curveAt(reportedFlowCurve));

            saveModeSpinner.setSelection(0);

            powerSwitch.setChecked(true);

            updateRingCaption();
            updateTapHint();
            updatePills();
            updateMeta();
        } finally {
            updatingUi = false;
        }
    }

    // ---------------------------------------------------------------- control link

    /**
     * Every callback arrives on the main thread (all three links promise it), so
     * the views are written directly. The binder handle, the HTTP client and the
     * GATT session never leave the link.
     */
    private final ControlLink.Listener controlListener = new ControlLink.Listener() {
        @Override
        public void onState(LedState state) {
            renderState(state);
            if (infoReadPending) {
                // First push after CONNECTED: the service has finished filling its
                // info document by now, so the header can show the firmware version.
                infoReadPending = false;
                readInfo();
            }
        }

        @Override
        public void onResult(int code, String message, LedState state) {
            handleResult(code, message, state);
        }

        @Override
        public void onConnection(int transport, int status, String detail) {
            handleConnection(transport, status, detail);
        }

        @Override
        public void onLog(String line) {
            log(line);
        }
    };

    /** Cached snapshot: revision, colors and effect, without touching the network. */
    private void readCachedState() {
        String json = link == null ? "" : link.getStateJson();
        if (json.isEmpty()) {
            return;
        }
        LedState state = LedJson.parseState(json);
        log("getState rev " + state.revision + (state.saved ? " saved" : " unsaved"));
        renderState(state);
    }

    /** Device identity + output ceiling from the cached {@code GET /api/v1/info} body. */
    private void readInfo() {
        String json = link == null ? "" : link.getInfoJson();
        if (json.isEmpty()) {
            return;
        }
        try {
            JSONObject info = new JSONObject(json);
            firmwareVersion = info.optString("firmwareVersion", "");
            // The board's BLE address is not read from info: the live link reports
            // it (see displayedAddress()), so the header needs no firmware field.
            int maxOutput = info.optInt("maxOutput", previewMaxOutput);
            if (maxOutput > 0) {
                previewMaxOutput = clamp(maxOutput, 0, 255);
            }
            preview.setLevels(brightnessSeek.getProgress(), previewMaxOutput);
            log("info fw " + (firmwareVersion.isEmpty() ? "?" : firmwareVersion)
                    + " maxOutput " + previewMaxOutput);
            updateMeta();
        } catch (JSONException error) {
            log("✕ getInfoJson parse: " + error.getMessage());
        }
    }

    /**
     * Mirrors one result into the log pane and the widgets. A link that retries
     * (AIDL: one TIMEOUT retry) reports the first failure too, but this screen only
     * shows what it cannot fix.
     */
    private void handleResult(int code, String message, LedState state) {
        StringBuilder line = new StringBuilder("← ");
        line.append(code).append(' ').append(codeName(code));
        if (state != null && state.revision > 0) {
            line.append(" rev ").append(state.revision);
        }
        if (message != null && !message.isEmpty()) {
            line.append(" · ").append(message);
        }
        log(line.toString());

        renderState(state);
        if (code == LedContract.ERROR_OK) {
            return;
        }
        if (code == LedContract.ERROR_TIMEOUT) {
            // The AIDL client already retried once; a direct link has no retry, so
            // the next poll or the next tap is the recovery.
            return;
        }
        toast(errorHint(code, message));
        if (code == LedContract.ERROR_PERMISSION) {
            log("hint: grant Bluetooth to the app that owns the link");
        }
    }

    private void handleConnection(int transport, int status, String detail) {
        String detailSuffix = detail == null ? "" : detail;
        StringBuilder line = new StringBuilder("link ")
                .append(transportName(transport)).append(' ').append(statusName(status));
        if (!detailSuffix.isEmpty()) {
            line.append(" · ").append(detailSuffix);
        }
        log(line.toString());
        boolean connecting = status == LedContract.CONN_CONNECTING
                || status == LedContract.CONN_CONNECTED;
        if (connecting && requestedTransport != LedContract.TRANSPORT_NONE
                && transport != requestedTransport) {
            // Stale-event guard: the service runs one connect at a time, so a pill
            // tapped while the other attempt blocked still reports CONNECTING and
            // CONNECTED afterwards. Letting that through would overwrite the newer
            // selection and flip the pills (and the status line) back and forth.
            // Ignore it; the requested transport's own event owns the UI.
            log("· dropped " + transportName(transport) + " " + statusName(status)
                    + " after mode switch · waiting for " + transportName(requestedTransport));
            return;
        }
        switch (status) {
            case LedContract.CONN_CONNECTED:
                // The outstanding request landed: stop guarding on it.
                requestedTransport = LedContract.TRANSPORT_NONE;
                selectedTransport = transport;
                activeTransport = transport;
                linkInfo = detailSuffix;
                setStatus(true);
                updatePills();
                updateDetail();
                readInfo();
                readCachedState();
                // The service fills its info document once the link is up, so the
                // cache read above can still be cold: re-read the identity on the
                // first state push that follows, so "fw" needs no second connect.
                infoReadPending = true;
                break;
            case LedContract.CONN_CONNECTING:
                // The attempt itself is the selection: keep the pill highlighted so
                // the user can see which link is coming up.
                selectedTransport = transport;
                setStatusChecking();
                updatePills();
                updateDetail();
                break;
            default:
                // Failed or dropped: the link is not live. A CONN_ERROR keeps the
                // attempted pill highlighted; an explicit disconnect (reported with
                // TRANSPORT_NONE) clears it.
                if (transport == LedContract.TRANSPORT_NONE || transport == requestedTransport) {
                    // The request is over either way: nothing is still outstanding.
                    requestedTransport = LedContract.TRANSPORT_NONE;
                }
                activeTransport = LedContract.TRANSPORT_NONE;
                if (transport == LedContract.TRANSPORT_NONE) {
                    selectedTransport = LedContract.TRANSPORT_NONE;
                }
                linkInfo = "";
                setStatus(false);
                updatePills();
                updateDetail();
                break;
        }
        if (switching && transport == LedContract.TRANSPORT_NONE) {
            // The link of the mode we just left reported that it holds nothing: only
            // now may the new link open, so the radio is never shared.
            main.post(this::finishSwitch);
        }
    }

    /** Mirrors a board snapshot into the widgets. Called on the main thread only. */
    private void renderState(LedState state) {
        if (state == null) {
            return;
        }
        boolean wasUpdating = updatingUi;
        updatingUi = true;
        try {
            int count = clamp(state.ledCount, 1, MAX_LEDS);
            ledCount = count;
            preview.setLedCount(count);
            updateRingCaption();

            // Power: off parks the animation and paints the ring dark, but keeps the
            // base palette untouched so the colours come back with the next on=true.
            boolean wasOn = lightsOn;
            lightsOn = state.on;
            if (!state.on) {
                if (preview.isAnimating()) {
                    preview.stopAnim(false);
                }
                ledRing.setColors(offColors);
            } else if (!wasOn) {
                // Back on: restore the stored palette before the effect restarts.
                ledRing.setColors(pixelColors);
            }

            if (state.on && state.pixels != null && state.pixels.length > 0
                    && !preview.isAnimating()) {
                System.arraycopy(state.pixels, 0, pixelColors, 0,
                        Math.min(MAX_LEDS, state.pixels.length));
                applyPalette();
                pendingColor = pixelColors[Math.min(count, MAX_LEDS) - 1];
                updateTapHint();
            }

            int brightness = clamp(state.brightness, 0, 100);
            if (activeDrags == 0) {
                brightnessSeek.setProgress(brightness);
                brightnessLabel.setText(formatPercent(brightness));
            }
            preview.setLevels(activeDrags == 0 ? brightness : brightnessSeek.getProgress(),
                    previewMaxOutput);

            // The count slider is only re-synced when no drag owns it.
            if (activeDrags == 0) {
                ledCountSeek.setProgress(clamp(count - 1, 0, LED_COUNT_MAX));
            }
            ledCountLabel.setText(Integer.toString(count));

            effectGroup.check(effectRadioId(state.effectType));
            updatePanels();

            // Programmatic mirror only: the listener returns while updatingUi.
            powerSwitch.setChecked(state.on);

            syncEffectUi(state);
            if (state.on) {
                syncPreviewMode(state.effectType);
            }

            revision = state.revision;
            updateMeta();
        } finally {
            updatingUi = wasUpdating;
        }
        // Launch, reconnect and every set reply end here: keep the preview on the
        // board's live phase (no-op for static, dead while off, and never while a
        // drag owns the UI). A restart after power-on re-bases on this same phase.
        if (state.on && activeDrags == 0) {
            preview.alignToPhase(state.phaseMs, state.periodMs);
        }
    }

    /**
     * Mirrors the reported effect parameters into the widgets and the controller.
     * Only the fields that belong to the reported effect are taken: a static state
     * carries no period/tail, so the other effect's settings keep their values.
     * Nothing here sends a request — {@link #updatingUi} covers the spinner callbacks.
     */
    private void syncEffectUi(LedState state) {
        if (activeDrags > 0) {
            return;
        }
        switch (state.effectType) {
            case LedContract.EFFECT_BREATHE: {
                int boardPeriod = state.periodMs > 0 ? state.periodMs : preview.breathePeriodMs();
                int period = clampPeriod(boardPeriod, preview.breathePeriodMs(), PERIOD_MAX);
                periodSeek.setProgress(periodProgress(period));
                // A board period outside the bar's 500..5000 ms range pins the thumb at
                // its end; the label still reports what the strip is really running.
                periodLabel.setText(formatPeriod(boardPeriod));
                preview.setBreathePeriod(period);

                int minPercent = clamp(state.minPercent, 0, 100);
                minSeek.setProgress(minPercent);
                minLabel.setText(formatPercent(minPercent));
                preview.setBreatheMin(minPercent);

                curveSpinner.setSelection(clampCurve(state.curve));
                reportedBreatheCurve = clampCurve(state.curve);
                preview.setBreatheCurve(curveAt(reportedBreatheCurve));
                break;
            }
            case LedContract.EFFECT_FLOW: {
                int boardPeriod = state.periodMs > 0 ? state.periodMs : preview.flowPeriodMs();
                int period = clampPeriod(boardPeriod, preview.flowPeriodMs(), FLOW_SPEED_MAX);
                flowSpeedSeek.setProgress(flowProgress(period));
                flowSpeedLabel.setText(formatRevolution(boardPeriod));
                preview.setFlowPeriod(period);

                int boardTail = clamp(state.tail, 1, MAX_LEDS);
                int tail = clampTail(boardTail);
                tailSeek.setProgress(tail - 1);
                tailLabel.setText(formatTail(boardTail));
                preview.setFlowTail(tail);

                float gamma = clampGamma(state.gamma);
                gammaSeek.setProgress(gammaProgress(gamma));
                gammaLabel.setText(formatGamma(gamma));
                preview.setFlowGamma(gamma);

                flowCurveSpinner.setSelection(clampCurve(state.curve));
                reportedFlowCurve = clampCurve(state.curve);
                preview.setFlowCurve(curveAt(reportedFlowCurve));
                break;
            }
            default:
                // Static: breathe/flow panels stay hidden and keep their settings.
                break;
        }
    }

    /** Starts or stops the local preview so it matches the board's effect. */
    private void syncPreviewMode(int effectType) {
        switch (effectType) {
            case LedContract.EFFECT_BREATHE:
                if (preview.mode() != PreviewController.Mode.BREATHE) {
                    preview.startPreview(PreviewController.Mode.BREATHE);
                }
                break;
            case LedContract.EFFECT_FLOW:
                if (preview.mode() != PreviewController.Mode.FLOW) {
                    preview.startPreview(PreviewController.Mode.FLOW);
                }
                break;
            default:
                if (preview.isAnimating()) {
                    preview.stopAnim(true);
                }
                break;
        }
    }

    /** Restarts the preview of the selected effect after the activity resumes. */
    private void resumePreview() {
        if (preview == null || preview.isAnimating() || !lightsOn) {
            // Nothing to restart, or the board is off: onResume must not light it up.
            return;
        }
        if (effectFlowRadio.isChecked()) {
            preview.startPreview(PreviewController.Mode.FLOW);
        } else if (effectBreatheRadio.isChecked()) {
            preview.startPreview(PreviewController.Mode.BREATHE);
        }
    }

    // ---------------------------------------------------------------- wiring

    private void wireActions() {
        ledRing.setOnLedTapListener(this::openColorPicker);
        randomSwatch.setOnClickListener(view -> sendRainbow());

        modeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position == modePosition) {
                    // Startup echo, or the user re-picked the current mode.
                    return;
                }
                switchMode(position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        wifiPill.setOnClickListener(view -> {
            // A live or still-running attempt is cancelled by a second tap; a failed
            // one (requestedTransport and activeTransport both clear) is retried, so
            // a lit pill after an error never becomes a dead end.
            if (requestedTransport == LedContract.TRANSPORT_WIFI
                    || activeTransport == LedContract.TRANSPORT_WIFI) {
                disconnectLink();
                return;
            }
            selectedTransport = LedContract.TRANSPORT_WIFI;
            updatePills();
            connectWifi();
        });
        blePill.setOnClickListener(view -> {
            if (requestedTransport == LedContract.TRANSPORT_BLE
                    || activeTransport == LedContract.TRANSPORT_BLE) {
                disconnectLink();
                return;
            }
            selectedTransport = LedContract.TRANSPORT_BLE;
            updatePills();
            connectBle();
        });

        powerSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updatingUi) {
                return;
            }
            dispatch("applyState on=" + checked,
                    () -> LedJson.stateBody(LedState.on(checked), saveMode()));
        });

        brightnessSeek.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                // Live preview: the ring dims while the thumb moves, like the strip.
                brightnessLabel.setText(formatPercent(progress));
                preview.setLevels(progress, previewMaxOutput);
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                beginDrag();
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                endDrag();
                final int percent = bar.getProgress();
                dispatch("setBrightness " + percent,
                        () -> LedJson.brightnessBody(percent, saveMode()));
            }
        });

        ledCountSeek.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                ledCountLabel.setText(Integer.toString(progress + 1));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                beginDrag();
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                endDrag();
                final int count = bar.getProgress() + 1;
                dispatch("setLedCount " + count,
                        () -> LedJson.ledCountBody(count, saveMode()));
            }
        });

        effectGroup.setOnCheckedChangeListener((group, checkedId) -> {
            updatePanels();
            if (updatingUi) {
                return;
            }
            // The local preview follows the pick only while the board is on: a dark
            // board must stay dark on screen until its own state says otherwise.
            if (checkedId == R.id.effectBreatheRadio) {
                if (lightsOn) {
                    preview.startBreathe();
                }
            } else if (checkedId == R.id.effectFlowRadio) {
                if (lightsOn) {
                    preview.startFlow();
                }
            } else {
                preview.stopAnim(lightsOn);
                if (!lightsOn) {
                    ledRing.setColors(offColors);
                }
            }
            applyEffect();
        });

        periodSeek.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                int period = periodMs();
                preview.setBreathePeriod(period);
                periodLabel.setText(formatPeriod(period));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                beginDrag();
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                endDrag();
                applyEffect();
            }
        });

        minSeek.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                preview.setBreatheMin(progress);
                minLabel.setText(formatPercent(progress));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                beginDrag();
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                endDrag();
                applyEffect();
            }
        });

        flowSpeedSeek.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                int period = flowPeriodMs();
                preview.retimeFlow(period);
                flowSpeedLabel.setText(formatRevolution(period));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                beginDrag();
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                endDrag();
                applyEffect();
            }
        });

        tailSeek.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                int tail = tailCount();
                preview.setFlowTail(tail);
                tailLabel.setText(formatTail(tail));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                beginDrag();
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                endDrag();
                applyEffect();
            }
        });

        gammaSeek.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                float gamma = gamma();
                preview.setFlowGamma(gamma);
                preview.redrawFrame();
                gammaLabel.setText(formatGamma(gamma));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                beginDrag();
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                endDrag();
                applyEffect();
            }
        });

        AdapterView.OnItemSelectedListener curveListener = new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (updatingUi || ignoreSpinnerEvents) {
                    return;
                }
                // The spinner's own callback arrives posted, after updating Ui has
                // already dropped: a position that matches what the board (or the
                // defaults) put there is an echo, never a user change.
                if (parent == curveSpinner) {
                    if (position == reportedBreatheCurve) {
                        return;
                    }
                    reportedBreatheCurve = position;
                    preview.setBreatheCurve(curveOf(curveSpinner));
                    if (effectGroup.getCheckedRadioButtonId() != R.id.effectBreatheRadio) {
                        return;
                    }
                } else if (parent == flowCurveSpinner) {
                    if (position == reportedFlowCurve) {
                        return;
                    }
                    reportedFlowCurve = position;
                    preview.setFlowCurve(curveOf(flowCurveSpinner));
                    if (effectGroup.getCheckedRadioButtonId() != R.id.effectFlowRadio) {
                        return;
                    }
                } else {
                    return;
                }
                applyEffect();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        };
        curveSpinner.setOnItemSelectedListener(curveListener);
        flowCurveSpinner.setOnItemSelectedListener(curveListener);

        showLogCheck.setOnCheckedChangeListener((button, checked) ->
                logContainer.setVisibility(checked ? View.VISIBLE : View.GONE));
    }

    // ---------------------------------------------------------------- palette

    private void buildPresetSwatches() {
        int size = dp(40);
        int margin = dp(4);
        int stroke = dp(2);
        // Only the circles added here are dropped on a rebuild: randomSwatch is the
        // row's first child (designed layout) and stays where it is.
        for (int i = presetColorRow.getChildCount() - 1; i >= 0; i--) {
            if (SWATCH_TAG.equals(presetColorRow.getChildAt(i).getTag())) {
                presetColorRow.removeViewAt(i);
            }
        }
        for (int i = 0; i < PRESET_COLORS.length; i++) {
            final int argb = PRESET_COLORS[i];
            final int index = i;
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(size, size);
            params.setMargins(margin, margin, margin, margin);

            GradientDrawable background = new GradientDrawable();
            background.setShape(GradientDrawable.OVAL);
            background.setColor(argb);
            background.setStroke(stroke, getColor(R.color.swatch_ring));
            swatchBackgrounds[i] = background;

            View swatch = new View(this);
            swatch.setLayoutParams(params);
            swatch.setBackground(background);
            swatch.setTag(SWATCH_TAG);
            swatch.setContentDescription(hex(argb));
            swatch.setOnClickListener(view -> applySolidColor(argb, index));
            presetColorRow.addView(swatch);
        }
    }

    /**
     * Hands the base palette to the preview and paints it — unless the board is off,
     * where the ring stays dark so a local colour edit never lights the preview.
     */
    private void applyPalette() {
        preview.setColors(pixelColors);
        if (!lightsOn) {
            ledRing.setColors(offColors);
        }
    }

    /** One flat colour for the whole run: {@code setColor(argb, saveMode())}. */
    private void applySolidColor(int argb, int swatchIndex) {
        for (int i = 0; i < ledCount; i++) {
            pixelColors[i] = argb;
        }
        pendingColor = argb;
        applyPalette();
        highlightSwatch(swatchIndex);
        updateTapHint();
        dispatch("setColor " + hex(argb), () -> LedJson.colorBody(argb, saveMode()));
    }

    /** XlightboxApp "Random Rainbow": one distinct hue per LED from a random offset. */
    private void sendRainbow() {
        int count = clamp(ledCount, 1, MAX_LEDS);
        final int[] colors = CometFlow.rainbow(count);
        System.arraycopy(colors, 0, pixelColors, 0, count);
        applyPalette();
        if (preview.isAnimating()) {
            preview.resetClock();
        } else {
            highlightSwatch(-1);
            pendingColor = colors[0];
            updateTapHint();
        }
        dispatch("setPixels " + count + " colors",
                () -> LedJson.pixelsBody(colors, saveMode()));
    }

    private void openColorPicker(int index) {
        if (index < 0 || index >= Math.min(ledCount, MAX_LEDS)) {
            return;
        }
        final int ledIndex = index;
        try {
            ColorPickerDialog.show(this, pixelColors[index], color -> {
                pixelColors[ledIndex] = color;
                applyPalette();
                pendingColor = color;
                updateTapHint();
                // Single-pixel write, never persisted: README §7 case 5.
                dispatch("setPixel " + ledIndex + " " + hex(color),
                        () -> LedJson.pixelBody(ledIndex, color, LedContract.SAVE_NONE));
            });
        } catch (RuntimeException error) {
            log("✕ color picker failed: " + error.getMessage());
            toast("Could not open the color picker");
        }
    }

    private void highlightSwatch(int index) {
        int stroke = dp(2);
        for (int i = 0; i < swatchBackgrounds.length; i++) {
            GradientDrawable background = swatchBackgrounds[i];
            if (background == null) {
                continue;
            }
            background.setStroke(stroke, getColor(i == index ? R.color.accent : R.color.swatch_ring));
        }
    }

    private void updateRingCaption() {
        ringCaption.setText(getString(R.string.ring_caption, ledCount));
    }

    private void updateTapHint() {
        tapHint.setText(getString(R.string.tap_hint) + " · " + hex(pendingColor));
    }

    // ---------------------------------------------------------------- effect

    /** Sends the selected effect with its current parameters, once, on release. */
    private void applyEffect() {
        int checked = effectGroup.getCheckedRadioButtonId();
        final LedState patch;
        if (checked == R.id.effectBreatheRadio) {
            patch = LedState.effectBreathe(periodMs(), minSeek.getProgress(),
                    curveSpinner.getSelectedItemPosition());
        } else if (checked == R.id.effectFlowRadio) {
            patch = LedState.effectFlow(flowPeriodMs(), tailCount(), gamma(),
                    flowCurveSpinner.getSelectedItemPosition());
        } else {
            patch = LedState.effectStatic();
        }
        dispatch("applyState " + effectName(patch.effectType) + " " + patch.periodMs + "ms",
                () -> LedJson.stateBody(patch, saveMode()));
    }

    private void updatePanels() {
        int checked = effectGroup.getCheckedRadioButtonId();
        breathePanel.setVisibility(checked == R.id.effectBreatheRadio ? View.VISIBLE : View.GONE);
        flowPanel.setVisibility(checked == R.id.effectFlowRadio ? View.VISIBLE : View.GONE);
    }

    private int effectRadioId(int effectType) {
        switch (effectType) {
            case LedContract.EFFECT_BREATHE:
                return R.id.effectBreatheRadio;
            case LedContract.EFFECT_FLOW:
                return R.id.effectFlowRadio;
            default:
                return R.id.effectStaticRadio;
        }
    }

    private int periodMs() {
        return (clamp(periodSeek.getProgress(), 0, PERIOD_MAX) + 1) * PERIOD_STEP_MS;
    }

    private int flowPeriodMs() {
        return (clamp(flowSpeedSeek.getProgress(), 0, FLOW_SPEED_MAX) + 1) * PERIOD_STEP_MS;
    }

    /** Trail bar position 0..7 -> 1..8 LEDs, never more than the run holds. */
    private int tailCount() {
        return clampTail(tailSeek.getProgress() + 1);
    }

    /** Gamma bar position 0..25 -> {@code (p + 5) / 10f} = 0.5 .. 3.0 in 0.1 steps. */
    private float gamma() {
        return clampGamma((clamp(gammaSeek.getProgress(), 0, GAMMA_MAX_PROGRESS) + 5) / 10f);
    }

    private int saveMode() {
        switch (saveModeSpinner.getSelectedItemPosition()) {
            case 1:
                return LedContract.SAVE_NOW;
            case 2:
                return LedContract.SAVE_NONE;
            default:
                return LedContract.SAVE_AUTO;
        }
    }

    /**
     * Drops the link. An explicit disconnect clears the selection, whatever the
     * link reports next.
     */
    private void disconnectLink() {
        // Tapping the lit pill again cancels the outstanding request too, including a
        // connect that was queued behind the mode switch.
        requestedTransport = LedContract.TRANSPORT_NONE;
        selectedTransport = LedContract.TRANSPORT_NONE;
        activeTransport = LedContract.TRANSPORT_NONE;
        deferredTransport = LedContract.TRANSPORT_NONE;
        updatePills();
        if (link != null) {
            link.disconnect();
        }
    }

    // ---------------------------------------------------------------- modes

    /**
     * Swaps the control path. The old link is dropped <em>first</em>: an explicit
     * {@link ControlLink#disconnect()} before {@link ControlLink#shutdown()}, while
     * the object is still alive, and only then is the new link created. For AIDL that
     * disconnect reaches the service ({@code ILedService.disconnect()}), so the
     * service's own BLE/HTTP link and the radio go with it — otherwise the firmware's
     * single central slot stays taken and BLE direct can never connect.
     *
     * <p>The new link is built only after the old one <em>reports</em> that it holds
     * nothing ({@link #finishSwitch}): the service closes its link on its worker,
     * behind a blocking scan, so "disconnect() returned" is not "the radio is free".
     * A pill tapped during that window is queued in {@link #deferredTransport}.
     */
    private void switchMode(int position) {
        modePosition = clamp(position, 0, MODES.length - 1);
        mode = MODES[modePosition];
        requestedTransport = LedContract.TRANSPORT_NONE;
        selectedTransport = LedContract.TRANSPORT_NONE;
        activeTransport = LedContract.TRANSPORT_NONE;
        linkInfo = "";
        setStatus(false);
        applyModePills();
        updatePills();
        updateDetail();
        if (switching) {
            // The previous link is still closing. `mode` already holds the newest pick,
            // so finishSwitch() builds that one and nothing else.
            log("mode " + modeName(mode) + " · previous link still closing");
            return;
        }
        ControlLink previous = link;
        link = null;
        if (previous == null) {
            log("mode " + modeName(mode));
            openModeLink();
            return;
        }
        // Unbind alone would leave the service's GATT link up: disconnect first, and
        // keep the object alive until it reports the link is gone.
        switching = true;
        releasing = previous;
        previous.disconnect();
        log("mode " + modeName(mode) + " · previous link disconnected");
        if (previous.connectionInfo().isEmpty()) {
            // Nothing was ever held (direct link, or a service that was not bound).
            main.post(this::finishSwitch);
            return;
        }
        setStatusChecking();
        log("· waiting for the previous link to close");
        main.postDelayed(releaseTimeout, RELEASE_TIMEOUT_MS);
    }

    /**
     * Completes a mode switch: shuts the old link down, builds the link the spinner
     * now shows and serves a pill tap that arrived while the radio was still busy.
     */
    private void finishSwitch() {
        if (!switching) {
            // Already finished (event and timeout can both fire) or never started.
            return;
        }
        switching = false;
        main.removeCallbacks(releaseTimeout);
        ControlLink previous = releasing;
        releasing = null;
        if (previous != null) {
            previous.shutdown();
        }
        openModeLink();
        int deferred = deferredTransport;
        deferredTransport = LedContract.TRANSPORT_NONE;
        if (deferred == LedContract.TRANSPORT_BLE && MODE_BLE.equals(mode)) {
            connectBle();
        } else if (deferred == LedContract.TRANSPORT_WIFI && MODE_WIFI.equals(mode)) {
            connectWifi();
        }
    }

    /** Builds the link of the current {@link #mode} and lets it bind or wait for a pill. */
    private void openModeLink() {
        switch (mode) {
            case MODE_WIFI:
                link = new WifiLink(this, controlListener);
                break;
            case MODE_BLE:
                link = new BleLink(this, controlListener);
                break;
            default:
                link = new AidlLink(this, controlListener);
                break;
        }
        applyModePills();
        // AIDL binds to the service here; the direct links wait for the pill, so
        // picking a mode never touches the network by itself.
        link.bindOrConnect();
    }

    /** The mode's name as the log pane and the source report it. */
    private static String modeName(String mode) {
        switch (mode) {
            case MODE_WIFI:
                return "Wi-Fi direct";
            case MODE_BLE:
                return "BLE direct";
            default:
                return "AIDL";
        }
    }

    /** AIDL drives the service's pills; a direct mode shows only its own pill. */
    private void applyModePills() {
        boolean aidl = MODE_AIDL.equals(mode);
        wifiPill.setVisibility(aidl || MODE_WIFI.equals(mode) ? View.VISIBLE : View.GONE);
        blePill.setVisibility(aidl || MODE_BLE.equals(mode) ? View.VISIBLE : View.GONE);
    }

    /**
     * BLE direct needs two runtime permissions. Only an Activity may ask for them,
     * so the link is asked what it is missing and the dialog is raised here.
     */
    private void connectBle() {
        requestedTransport = LedContract.TRANSPORT_BLE;
        if (link == null) {
            // The previous mode's link is still closing: connect once it is gone.
            deferConnect(LedContract.TRANSPORT_BLE);
            return;
        }
        if (link instanceof BleLink) {
            String[] missing = ((BleLink) link).missingPermissions();
            if (missing.length > 0) {
                log("→ request " + String.join(", ", missing));
                requestPermissions(missing, REQUEST_BLE_PERMISSIONS);
                return;
            }
        }
        if (link instanceof AidlLink && !((AidlLink) link).isBound()) {
            // Nothing to send the request to: the service process is not alive (a
            // crash, or a stop from the settings screen). Staying silent here is what
            // made the pill look dead, so answer on screen and in the pane.
            failRequest("LED Service not bound — open the LED Service app to start it");
            return;
        }
        link.connectBle("");
    }

    /** Wi-Fi pill: same deferral rule as {@link #connectBle()}. */
    private void connectWifi() {
        requestedTransport = LedContract.TRANSPORT_WIFI;
        if (link == null) {
            deferConnect(LedContract.TRANSPORT_WIFI);
            return;
        }
        if (link instanceof AidlLink && !((AidlLink) link).isBound()) {
            failRequest("LED Service not bound — open the LED Service app to start it");
            return;
        }
        link.connectWifi(WIFI_SSID, WIFI_PASSWORD);
    }

    /**
     * A pill tap that cannot be served at all: one log line, one toast, and the
     * selection cleared so the pill does not keep a link that was never attempted.
     */
    private void failRequest(String message) {
        log("✕ " + modeName(mode) + " · " + message);
        toast(message);
        requestedTransport = LedContract.TRANSPORT_NONE;
        selectedTransport = LedContract.TRANSPORT_NONE;
        updatePills();
        setStatus(false);
        updateDetail();
    }

    /** Queues a pill tap that raced the tail of a mode switch. */
    private void deferConnect(int transport) {
        deferredTransport = transport;
        log("· " + transportName(transport) + " connect queued · previous link still closing");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_BLE_PERMISSIONS_STARTUP) {
            boolean allGranted = true;
            for (int result : results) {
                allGranted &= result == PackageManager.PERMISSION_GRANTED;
            }
            // No connect here: the user has not picked a path yet. The AIDL and Wi-Fi
            // paths do not need these permissions; BLE direct re-checks on the tap.
            log(allGranted ? "✓ BLE permissions granted" : "✕ BLE permission denied");
            if (!allGranted) {
                toast("Bluetooth permission denied — BLE direct needs it");
            }
            return;
        }
        if (requestCode != REQUEST_BLE_PERMISSIONS) {
            return;
        }
        for (int result : results) {
            if (result != PackageManager.PERMISSION_GRANTED) {
                requestedTransport = LedContract.TRANSPORT_NONE;
                selectedTransport = LedContract.TRANSPORT_NONE;
                updatePills();
                // Dismissing the dialog lands here too: say so on screen, because the
                // log pane is collapsed by default and the tap would look ignored.
                log("✕ BLE permission denied");
                toast("Bluetooth permission denied — tap BLE again");
                return;
            }
        }
        // Permissions are granted now: connectBle() re-checks (empty list) and also
        // deals with a link that is still waiting for the mode switch to finish.
        connectBle();
    }

    // ---------------------------------------------------------------- status

    private void setStatus(boolean connected) {
        statusText.setText(connected ? R.string.status_connected : R.string.status_disconnected);
        tintStatusDot(connected ? R.color.good : R.color.bad);
    }

    /** The one place the top-bar status line reports "in progress". */
    private void setStatusChecking() {
        statusText.setText(R.string.status_checking);
        tintStatusDot(R.color.warn);
    }

    private void tintStatusDot(int colorRes) {
        statusDot.setBackgroundTintList(ColorStateList.valueOf(getColor(colorRes)));
    }

    private void updatePills() {
        stylePill(wifiPill, selectedTransport == LedContract.TRANSPORT_WIFI);
        stylePill(blePill, selectedTransport == LedContract.TRANSPORT_BLE);
    }

    private void stylePill(TextView pill, boolean selected) {
        pill.setSelected(selected);
        pill.setTextColor(getColor(selected ? R.color.bg : R.color.text_secondary));
        pill.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
    }

    private void updateMeta() {
        StringBuilder meta = new StringBuilder("rev ").append(revision);
        if (!firmwareVersion.isEmpty()) {
            meta.append(" · fw ").append(firmwareVersion);
        }
        // Third field: the board's BLE address, never the AP MAC (info.deviceId).
        // The two differ in the last octet only (…:85 vs …:86), and the AP MAC is
        // what the user sees in the Wi-Fi settings, so showing it next to "fw"
        // would name a radio that is not the one the app is talking to.
        String address = displayedAddress();
        if (!address.isEmpty()) {
            meta.append(" · ").append(address);
        }
        metaText.setText(meta);
    }

    /**
     * The BLE address to print, taken from the link description the service (or the
     * direct BLE link) reports, e.g. {@code "BLE E8:3D:C1:8E:D9:86 · -62 dBm · MTU 517"}.
     * Empty while nothing is connected, so the header keeps just {@code rev} and
     * {@code fw}; the board's AP MAC is never shown.
     */
    private String displayedAddress() {
        Matcher matcher = BLE_ADDRESS_PATTERN.matcher(linkInfo);
        return matcher.find() ? matcher.group(1) : "";
    }

    /**
     * Second header line: local IPv4 address and the link label — the board's AP
     * SSID on Wi-Fi, the negotiated BLE MTU otherwise. Local state only; no binder
     * call and no request body ever carries these values.
     */
    private void updateDetail() {
        detailText.setText("IP " + localIpAddress() + " · " + linkLabel());
    }

    /**
     * The local IPv4 address of the active network, or {@code —}. Uses the normal
     * ACCESS_NETWORK_STATE permission (no location, no Wi-Fi scan, no runtime prompt)
     * through {@link ConnectivityManager}/{@link LinkProperties}.
     */
    private String localIpAddress() {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        if (manager == null) {
            return UNKNOWN;
        }
        Network network = manager.getActiveNetwork();
        if (network == null) {
            return UNKNOWN;
        }
        LinkProperties properties = manager.getLinkProperties(network);
        if (properties == null) {
            return UNKNOWN;
        }
        for (LinkAddress address : properties.getLinkAddresses()) {
            InetAddress inet = address.getAddress();
            if (inet instanceof Inet4Address && !inet.isLoopbackAddress()) {
                return inet.getHostAddress();
            }
        }
        return UNKNOWN;
    }

    /** SSID on Wi-Fi (the board's own AP), MTU on BLE, "No link" when disconnected. */
    private String linkLabel() {
        switch (activeTransport) {
            case LedContract.TRANSPORT_WIFI:
                return WIFI_SSID;
            case LedContract.TRANSPORT_BLE: {
                String mtu = bleMtu();
                return mtu.isEmpty() ? "BLE" : mtu;
            }
            default:
                return "No link";
        }
    }

    /** {@code "MTU nnn"} from the service's link description; empty when it has none. */
    private String bleMtu() {
        Matcher matcher = MTU_PATTERN.matcher(linkInfo);
        return matcher.find() ? "MTU " + matcher.group(1) : "";
    }

    // ---------------------------------------------------------------- requests

    /**
     * Sends one request body through the active link. The link logs its own request
     * line and reports the outcome in {@code onResult}; only a call that never left
     * at all is noted here.
     */
    private void dispatch(String label, Body body) {
        if (link == null) {
            log("✕ " + label + " — no link");
            return;
        }
        JSONObject json;
        try {
            json = body.build();
        } catch (JSONException error) {
            log("✕ " + label + " — " + error.getMessage());
            return;
        }
        if (link.applyJson(json.toString()) < 0) {
            log("✕ " + label + " — link not bound");
        }
    }

    // ---------------------------------------------------------------- labels + log

    private void beginDrag() {
        activeDrags++;
        preview.setDragging(true);
    }

    private void endDrag() {
        activeDrags = Math.max(0, activeDrags - 1);
        preview.setDragging(activeDrags > 0);
    }

    private void log(String line) {
        // Same line in logcat and in the pane: a hardware report can be read from
        // `adb logcat -s LedSample:*` instead of a screenshot of the log pane.
        Log.d(TAG, line);
        logLines.addLast(line);
        while (logLines.size() > MAX_LOG_LINES) {
            logLines.removeFirst();
        }
        StringBuilder text = new StringBuilder();
        for (String entry : logLines) {
            text.append(entry).append('\n');
        }
        logText.setText(text);
        if (logScroll != null && showLogCheck.isChecked()) {
            // Keep the newest line visible, like the reference app's log pane.
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private String errorHint(int code, String message) {
        switch (code) {
            case LedContract.ERROR_STORAGE:
                return "Applied, not saved";
            case LedContract.ERROR_NOT_CONNECTED:
                return "Connect first";
            case LedContract.ERROR_PERMISSION:
                return "Bluetooth permission missing";
            case LedContract.ERROR_TIMEOUT:
                return "Timed out";
            case LedContract.ERROR_INVALID_ARGUMENT:
                return "Rejected: " + (message == null || message.isEmpty() ? "invalid argument" : message);
            default:
                return codeName(code) + (message == null || message.isEmpty() ? "" : ": " + message);
        }
    }

    private static String codeName(int code) {
        switch (code) {
            case LedContract.ERROR_OK:
                return "OK";
            case LedContract.ERROR_INVALID_ARGUMENT:
                return "INVALID_ARGUMENT";
            case LedContract.ERROR_NOT_CONNECTED:
                return "NOT_CONNECTED";
            case LedContract.ERROR_TIMEOUT:
                return "TIMEOUT";
            case LedContract.ERROR_STORAGE:
                return "STORAGE";
            case LedContract.ERROR_PROTOCOL:
                return "PROTOCOL";
            case LedContract.ERROR_PERMISSION:
                return "PERMISSION";
            default:
                return "INTERNAL";
        }
    }

    private static String transportName(int transport) {
        switch (transport) {
            case LedContract.TRANSPORT_WIFI:
                return "Wi-Fi";
            case LedContract.TRANSPORT_BLE:
                return "BLE";
            default:
                return "No link";
        }
    }

    private static String statusName(int status) {
        switch (status) {
            case LedContract.CONN_CONNECTING:
                return "CONNECTING";
            case LedContract.CONN_CONNECTED:
                return "CONNECTED";
            case LedContract.CONN_ERROR:
                return "ERROR";
            default:
                return "DISCONNECTED";
        }
    }

    private static String effectName(int effectType) {
        switch (effectType) {
            case LedContract.EFFECT_BREATHE:
                return "breathe";
            case LedContract.EFFECT_FLOW:
                return "flow";
            default:
                return "static";
        }
    }

    // ---------------------------------------------------------------- maths + text

    private static int periodProgress(int periodMs) {
        return clamp(Math.round(periodMs / (float) PERIOD_STEP_MS) - 1, 0, PERIOD_MAX);
    }

    /** Same 500 ms step for the flow bar, whose bar is shorter (0..5). */
    private static int flowProgress(int periodMs) {
        return clamp(Math.round(periodMs / (float) PERIOD_STEP_MS) - 1, 0, FLOW_SPEED_MAX);
    }

    /** Clamps a trail length into the bar's 1..8 range and the current LED count. */
    private int clampTail(int tail) {
        return clamp(tail, 1, Math.max(1, Math.min(TAIL_CEILING, ledCount)));
    }

    private static int gammaProgress(float gamma) {
        return clamp(Math.round((clampGamma(gamma) - GAMMA_MIN) / GAMMA_STEP), 0, GAMMA_MAX_PROGRESS);
    }

    private static float clampGamma(float gamma) {
        if (Float.isNaN(gamma) || gamma <= 0f) {
            return DEFAULT_FLOW_GAMMA;
        }
        return Math.max(GAMMA_MIN, Math.min(GAMMA_MAX, gamma));
    }

    /**
     * Clamps a board period into one bar's range (a missing period takes the
     * fallback), so an out-of-range value pins the thumb instead of the slider.
     */
    private static int clampPeriod(int periodMs, int fallbackMs, int maxProgress) {
        int value = periodMs > 0 ? periodMs : fallbackMs;
        return clamp(value, PERIOD_STEP_MS, (maxProgress + 1) * PERIOD_STEP_MS);
    }

    private static int clampCurve(int curve) {
        return clamp(curve, LedContract.CURVE_LINEAR, LedContract.CURVE_COSINE);
    }

    private static PreviewController.Curve curveOf(Spinner spinner) {
        return curveAt(spinner.getSelectedItemPosition());
    }

    private static PreviewController.Curve curveAt(int position) {
        PreviewController.Curve[] values = PreviewController.Curve.values();
        return position >= 0 && position < values.length
                ? values[position]
                : PreviewController.Curve.LINEAR;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String formatPercent(int percent) {
        return percent + "%";
    }

    private static String formatPeriod(int periodMs) {
        return String.format(Locale.US, "%.1f s", periodMs / 1000.0);
    }

    private static String formatRevolution(int periodMs) {
        return String.format(Locale.US, "%.1f s/loop", periodMs / 1000.0);
    }

    private static String formatTail(int tail) {
        return tail + (tail == 1 ? " LED" : " LEDs");
    }

    private static String formatGamma(float gamma) {
        return String.format(Locale.US, "%.1f", gamma);
    }

    private static String hex(int argb) {
        return String.format(Locale.US, "#%06X", 0xFFFFFF & argb);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // ---------------------------------------------------------------- listener base

    private abstract static class SimpleSeekListener implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        }

        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {
        }

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {
        }
    }
}
