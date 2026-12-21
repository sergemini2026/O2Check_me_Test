package com.local.o2test;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import androidx.core.app.NotificationCompat;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class HrvForegroundService extends Service {

    private static final boolean DEBUG = true;
    private static final String TAG = "HrvForegroundService";

    public static final String CHANNEL_ID = "HrvServiceChannel";
    public static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_START_FOREGROUND = "ACTION_START_FOREGROUND";
    public static final String ACTION_STOP_FOREGROUND = "ACTION_STOP_FOREGROUND";

    private static final long DEFAULT_MODULATION_PERIOD_MS = 12000L;
    private static final long MIN_MODULATION_PERIOD_MS = 6000L;
    private static final long MAX_MODULATION_PERIOD_MS = 18000L;

    private static final int UDP_BROADCAST_PORT = 45678;
    private static final long UDP_BROADCAST_INTERVAL_MS = 100L;
    private static final int UDP_DISCOVERY_PORT = 45679;
    private static final int UDP_DISCOVERY_SOCKET_TIMEOUT_MS = 500;
    private static final int UDP_DISCOVERY_BUFFER_SIZE = 1024;
    private static final long UDP_DISCOVERY_JOIN_MS = 300L;

    private final IBinder binder = new LocalBinder();
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    // Единый менеджер сессии для непрерывного сбора сырых RR-интервалов
    private final HrvSessionManager sessionManager = new HrvSessionManager();

    // Оперативный непрерывный буфер сырых секундных точек DataPoint
    private final List<DataPoint> rawSessionDataPoints = Collections.synchronizedList(new ArrayList<>());

    // Раздельные целевые коллекции для построения графиков и отчетов
    private final List<DataPoint> trainingDataPoints = Collections.synchronizedList(new ArrayList<>());
    private final List<DataPoint> testDataPoints = Collections.synchronizedList(new ArrayList<>());

    // Список значений LF/HF, рассчитанных по микросрезам текущей тренировочной фазы (очищается только после завершения PSTI или при сбросе сессии)
    private final List<Double> trainingMicroSliceLfHfList = Collections.synchronizedList(new ArrayList<>());

    // Независимые (неперекрывающиеся) окна по 150 RR для честного расчёта PSTI по средним значениям
    private static final int CLEAN_PSTI_WINDOW_SIZE = 150;
    private final List<Integer> cleanTrainingRrBuffer = Collections.synchronizedList(new ArrayList<>());
    private final List<Integer> cleanTestRrBuffer = Collections.synchronizedList(new ArrayList<>());
    private final List<Double> cleanTrainingLfHfList = Collections.synchronizedList(new ArrayList<>());
    private final List<Double> cleanTestLfHfList = Collections.synchronizedList(new ArrayList<>());

    // Время начала текущего макро-дампа (инициализируется моментом старта сессии)
    private long currentDumpStartTime = 0L;

    private final List<Integer> slidingWindowList = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean isPostiTraceActive = false;
    private volatile boolean postiCompletionTriggered = false;

    // Флаг завершения начальной автоподстройки на первых 100 интервалах (синхронизируется из MainActivity)
    private volatile boolean calibrationCompleted = false;

    // Флаг активного режима без видео- и аудио-модуляции (управляется из активности через btnTest)
    private volatile boolean withoutModulationMode = false;

    // Флаг «заморозки» фазовой автокоррекции сразу после возобновления контура до прихода свежего расчёта по RR
    private volatile boolean suppressStalePhaseCorrection = false;

    // Источник правды для текущего соотношения фаз дыхательного цикла ("1/1" или "1/2")
    private volatile String currentBreathRatio = "1/1";

    private final List<Integer> rsaCycleBuffer = Collections.synchronizedList(new ArrayList<>());
    private int rsaCycleAccumulatedMs = 0;
    private static final int TARGET_CYCLE_MS = 10000;
    private static final int TARGET_CYCLE_CHUNKS = 5;
    private final List<Integer> rsaFiveCycleBuffer = Collections.synchronizedList(new ArrayList<>());
    private int rsaFiveCycleAccumulatedMs = 0;
    private int rsaCycleChunkCount = 0;
    private volatile float latestCyclePhase = 0.0f;

    // Единый lock для синхронизации фазы и монотонного счётчика оборотов контура между потоками
    private final Object contourLock = new Object();

    // Состояние фазового контура сервиса (N_fact, N_exp, IA, CTp/CTd, EMA, локальный сброс на макродампе и сквозной ряд сессии)
    private long lastMicroSliceTimestampMs = 0L;
    private float lastMicroContourPhase = 0.0f;
    private boolean hasMicroContourBaseline = false;
    private int contourCompletedFullCycles = 0;
    // Монотонный счётчик всех полных оборотов фазового контура за текущую сессию
    private int contourTotalFullCycles = 0;
    // Значение монотонного счётчика оборотов на границе предыдущего микросреза
    private int lastMicroSliceTotalCycles = 0;
    // Признак активного/запущенного фазового контура
    private volatile boolean contourActive = false;
    // Флаг защиты обработчика тика MasterClock от повторного входа
    private volatile boolean isHandlingClockTick = false;
    // Внешний слушатель тиков для обновления визуального пейсера и фазы активности
    private volatile MasterClock.MasterClockListener activeTickListener = null;

    // Монотонная опорная фаза и метка времени для хода фазы при отключённом дисплее
    private volatile long lastPhaseAnchorElapsedMs = 0L;
    private volatile float lastPhaseAnchorValue = 0.0f;

    private volatile double currentTrendDelta = 0.0;
    private volatile double currentCycleEma = 0.0;
    private volatile double previousCycleDeviation = 0.0;
    private boolean hasPreviousCycleDeviation = false;
    private final List<Double> currentMacroDumpEmaList = Collections.synchronizedList(new ArrayList<>());
    private final List<Double> sessionEmaSeries = Collections.synchronizedList(new ArrayList<>());

    // Состояние расчёта RtQl (полярные переходы CTp/CTd: +/+ <-> -/-)
    private int rtQlPrevSign = 0;                // -1: (-/-), +1: (+/+), 0: нет опорной полярности / разрыв
    private int rtQlCurrentRunLen = 0;           // длина текущей непрерывной серии микросрезов с переходами (>= 2 -> runLen - 1)
    private int rtQlSegmentTransitions = 0;      // сумма переходов в текущем тренировочном сегменте (между PSTI)
    private int rtQlSessionTotalTransitions = 0; // сумма переходов за все завершённые сегменты + текущий
    private volatile int trainingMacroDumpCount = 0; // фактическое число завершённых тренировочных макро-дампов
    private volatile int currentTrainingMicroSliceCount = 0; // 0..5 в текущем незавершённом тренировочном дампе
    private volatile double finalizedTrainingDumps = 0.0;     // фиксируется в stopSessionRecording()
    private volatile boolean sessionRtQlFinalized = false;

    // --- МАКРО-СЛОЙ И СЧЕТЧИКИ ИНДЕКСОВ ---
    private static final int TARGET_MACRO_RR_COUNT = 300;
    private final List<Integer> macroRrBuffer = Collections.synchronizedList(new ArrayList<>());
    private final List<Integer> macroHrWindow = Collections.synchronizedList(new ArrayList<>());

    private int trainingTargetX = 1;
    private volatile int sliceCounter = 0;
    private volatile int dumpCounter = 1;
    private volatile int currentBlockNumber = 1;

    private volatile boolean isRecording = false;
    private ServiceCallback callback;

    private final List<SessionSnapshot> snapshotBuffer = Collections.synchronizedList(new ArrayList<>());

    private static final int WINDOW_SIZE = 150;
    private static final int STEP_SIZE = 50;
    private int counterSinceLastProcess = 0;

    // --- АУДИО И ТАКТОВЫЙ КОНТУР В СЕРВИСЕ ДЛЯ ФОНОВОЙ РАБОТЫ ---
    private AudioPacerEngine serviceAudioEngine;
    private MasterClock serviceMasterClock;
    private int currentAudioResId = R.raw.o2test_01;
    private volatile long currentModulationPeriodMs = DEFAULT_MODULATION_PERIOD_MS;

    // --- ФОНОВАЯ UDP-ТРАНСЛЯЦИЯ НА ПОРТ 45678 И DISCOVERY НА ПОРТ 45679 ---
    private ScheduledExecutorService udpScheduler;
    private final AtomicBoolean udpBroadcastEnabled = new AtomicBoolean(false);
    private final AtomicBoolean isUdpTickRunning = new AtomicBoolean(false);

    private final Set<InetAddress> discoveredClientIps = Collections.synchronizedSet(new LinkedHashSet<>());
    private final AtomicBoolean discoveryRunning = new AtomicBoolean(false);
    private Thread udpDiscoveryThread;
    private DatagramSocket udpDiscoverySocket;

    private volatile double serviceLastPhimNumeric = Double.NaN;
    private volatile double serviceLastLfHfNumeric = Double.NaN;
    private volatile double serviceLastTpNumeric = Double.NaN;
    private volatile double serviceLastIaNumeric = Double.NaN;
    private volatile double serviceLastPstiScore = 0.0;
    private volatile String serviceCachedRmssd = "--";
    private volatile String serviceWorkoutMode = "Базовый мониторинг";
    private volatile int serviceBlockTotal = 1;

    public static class QuantumContext {
        private final int dumpIndex;
        private final int blockNumber;
        private final boolean isPstiPhase;
        private final boolean nextIsPstiPhase;
        private final int targetX;
        private final float macroPhase;

        public QuantumContext(int dumpIndex, int blockNumber, boolean isPstiPhase, boolean nextIsPstiPhase, int targetX, float macroPhase) {
            this.dumpIndex = dumpIndex;
            this.blockNumber = blockNumber;
            this.isPstiPhase = isPstiPhase;
            this.nextIsPstiPhase = nextIsPstiPhase;
            this.targetX = targetX;
            this.macroPhase = macroPhase;
        }

        public int getDumpIndex() { return dumpIndex; }
        public int getBlockNumber() { return blockNumber; }
        public boolean isPstiPhase() { return isPstiPhase; }
        public boolean isNextIsPstiPhase() { return nextIsPstiPhase; }
        public int getTargetX() { return targetX; }
        public float getMacroPhase() { return macroPhase; }
    }

    public interface ServiceCallback {
        void onRrDataReceived(int rrMs, int hr);
        void onO2DataReceived(int spo2, int hr);
        void onConnectionStatusChanged(String deviceType, boolean isConnected);
        default void onPhaseCorrectionCalculated(float correctionDelta) {}
        default void onCyclePhaseDiagnostic(int rrCount, int totalMs, long periodMs, String breathRatio, float startPhase, float shiftedPhase) {}
        default void onMacroDumpCompleted(int avgHr, HrvCalculator.Metrics hrv, int rrCount, QuantumContext context) {}
        default void onFirstDumpBaselineReady(float periodSec, List<Integer> validRrIntervals) {}
        default void onMacroProgressUpdated(int rrCount, int totalCount, int currentHr, HrvCalculator.Metrics partialMetrics) {}
        default void onMacroRrCountChanged(int currentRrCount, int dumpIndex, boolean isPstiPhase) {}
        default void onMicroSliceCalculated(int sliceIndex, int dumpIndex, boolean isPstiPhase, HrvCalculator.Metrics metrics) {}
        default void onMicroSlicePhaseCalculated(int sliceIndex, int dumpIndex, boolean isPstiPhase, float phim) {}
    }

    public class LocalBinder extends Binder {
        public HrvForegroundService getService() {
            return HrvForegroundService.this;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        // Гарантируем нулевое/сброшенное состояние RtQl при старте процесса сервиса
        resetRtQlSession();

        PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (powerManager != null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "O2Test::HrvWakeLock");
        }

        WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifiManager != null) {
            int lockMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    : WifiManager.WIFI_MODE_FULL;
            wifiLock = wifiManager.createWifiLock(lockMode, "O2Test::HrvWifiLock");
            wifiLock.setReferenceCounted(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_START_FOREGROUND.equals(action)) {
                startForegroundServiceInternal();
            } else if (ACTION_STOP_FOREGROUND.equals(action)) {
                stopForegroundServiceInternal();
            }
        }
        return START_STICKY;
    }

    private void startForegroundServiceInternal() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Exception e) {
            if (DEBUG) {
                Log.w(TAG, "[WAKELOCK] Ошибка при захвате WakeLock: " + e.getMessage());
            }
        }

        try {
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Exception e) {
            if (DEBUG) {
                Log.w(TAG, "[WIFILOCK] Ошибка при захвате WifiLock: " + e.getMessage());
            }
        }

        Notification notification = buildNotification("Мониторинг ВСР активен...");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void releaseWakeLockSafe() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception e) {
            if (DEBUG) {
                Log.w(TAG, "[WAKELOCK] Ошибка при освобождении WakeLock: " + e.getMessage());
            }
        }

        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception e) {
            if (DEBUG) {
                Log.w(TAG, "[WIFILOCK] Ошибка при освобождении WifiLock: " + e.getMessage());
            }
        }
    }

    private void stopForegroundServiceInternal() {
        udpBroadcastEnabled.set(false);
        stopUdpBroadcastScheduler();
        stopUdpDiscoveryListener();
        stopAudioAndClock();
        releaseWakeLockSafe();
        stopForeground(true);
        stopSelf();
    }

    public void updateNotificationText(String text) {
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }

    private Notification buildNotification(String contentText) {
        Intent notificationIntent = new Intent(this, MainActivity.class);
        notificationIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        PendingIntent pendingIntent = PendingIntent.getActivity(
                this,
                0,
                notificationIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
        );

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("O2Test — Запись сессии")
                .setContentText(contentText)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel serviceChannel = new NotificationChannel(
                    CHANNEL_ID,
                    "HRV Monitoring Service Channel",
                    NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(serviceChannel);
            }
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public void setCallback(ServiceCallback callback) {
        this.callback = callback;
    }

    public ServiceCallback getCallback() {
        return callback;
    }

    public int getCurrentDumpIndex() {
        return dumpCounter;
    }

    public int getCurrentBlockNumber() {
        return Math.max(1, currentBlockNumber);
    }

    public int getCurrentMacroRrCount() {
        synchronized (macroRrBuffer) {
            return macroRrBuffer.size();
        }
    }

    public double getCurrentTrendDelta() {
        return currentTrendDelta;
    }

    public double getCurrentDeviation() {
        return previousCycleDeviation;
    }

    public double getCurrentCycleEma() {
        return currentCycleEma;
    }

    public List<Double> getSessionEmaSeries() {
        synchronized (sessionEmaSeries) {
            return new ArrayList<>(sessionEmaSeries);
        }
    }

    public double getCurrentSessionRetentionRatePct() {
        return HrvCalculator.calculateRetentionRatePct(getSessionEmaSeries(), HrvCalculator.DEFAULT_RETENTION_THRESHOLD);
    }

    public double getCurrentSessionAvgEma() {
        synchronized (sessionEmaSeries) {
            if (sessionEmaSeries.isEmpty()) return 0.0;
            double sum = 0.0;
            int count = 0;
            for (Double val : sessionEmaSeries) {
                if (val != null && !Double.isNaN(val) && !Double.isInfinite(val)) {
                    sum += val;
                    count++;
                }
            }
            return count > 0 ? sum / count : 0.0;
        }
    }

    private int resolveStrictPolaritySign(double ctp, double ctd) {
        if (Double.isNaN(ctp) || Double.isInfinite(ctp) || Double.isNaN(ctd) || Double.isInfinite(ctd)) {
            return 0;
        }
        if (ctp > 0.0 && ctd > 0.0) return 1;   // +/+
        if (ctp < 0.0 && ctd < 0.0) return -1;  // -/-
        return 0;                               // +/- или -/+ или 0
    }

    private void closeRtQlRunIfNeeded() {
        if (rtQlCurrentRunLen >= 2) {
            rtQlSegmentTransitions += (rtQlCurrentRunLen - 1);
        }
        rtQlCurrentRunLen = 0;
        rtQlPrevSign = 0;
    }

    private void resetRtQlSegment() {
        closeRtQlRunIfNeeded();
        rtQlSegmentTransitions = 0;
    }

    private void resetRtQlSession() {
        rtQlPrevSign = 0;
        rtQlCurrentRunLen = 0;
        rtQlSegmentTransitions = 0;
        rtQlSessionTotalTransitions = 0;
        trainingMacroDumpCount = 0;
        currentTrainingMicroSliceCount = 0;
        finalizedTrainingDumps = 0.0;
        sessionRtQlFinalized = false;
    }

    /**
     * Текущее число переходов за активный сегмент (включая ещё не закрытую серию).
     */
    public int getCurrentSegmentRtQlTransitions() {
        int active = (rtQlCurrentRunLen >= 2) ? (rtQlCurrentRunLen - 1) : 0;
        return rtQlSegmentTransitions + active;
    }

    /**
     * Суммарное число переходов по сессии (завершённые сегменты + текущий сегмент).
     */
    public int getRtQlSessionTotalTransitions() {
        return rtQlSessionTotalTransitions + getCurrentSegmentRtQlTransitions();
    }

    /**
     * Зафиксированное число тренировочных дампов (с учётом порога хвоста >= 2 микросрезов).
     */
    public double getFinalizedTrainingDumps() {
        return finalizedTrainingDumps;
    }

    /**
     * Итоговый RtQl за сессию: сумма переходов / количество тренировочных дампов (хвост учитывается только при >= 2 микросрезах).
     */
    public double getCurrentSessionRtQl() {
        int totalTransitions = rtQlSessionTotalTransitions + getCurrentSegmentRtQlTransitions();
        int tailSlices = (currentTrainingMicroSliceCount >= 2)
                ? Math.min(currentTrainingMicroSliceCount, 5)
                : 0;
        double denom = sessionRtQlFinalized
                ? finalizedTrainingDumps
                : (trainingMacroDumpCount + (tailSlices / 6.0));
        return denom > 0.0 ? ((double) totalTransitions / denom) : 0.0;
    }

    public int getTrainingMacroDumpCount() {
        return trainingMacroDumpCount;
    }

    /**
     * Признак наличия актуальных данных RtQl в текущей сессии (используется UI для исключения некорректного вывода при старте).
     */
    public boolean hasActiveRtQlData() {
        if (!isRecording) {
            return false;
        }
        return (rtQlSessionTotalTransitions + getCurrentSegmentRtQlTransitions()) > 0
                || trainingMacroDumpCount > 0
                || currentTrainingMicroSliceCount >= 2;
    }

    /**
     * Перевод числового индекса RtQl в процентное соотношение от базового максимума 5.0 (0..100%).
     */
    public static int calculateRtQlPercent(double rtQl) {
        if (Double.isNaN(rtQl) || Double.isInfinite(rtQl) || rtQl <= 0.0) {
            return 0;
        }
        double pct = (rtQl / 5.0) * 100.0;
        return (int) Math.round(Math.max(0.0, Math.min(100.0, pct)));
    }

    /**
     * Единый формат вывода RtQl: "[A] [B]%" (числовое значение и процентное соотношение).
     */
    public static String formatRtQlBracketed(double rtQl) {
        double safeVal = (Double.isNaN(rtQl) || Double.isInfinite(rtQl)) ? 0.0 : Math.max(0.0, rtQl);
        return String.format(Locale.US, "[%.2f] [%d]%%", safeVal, calculateRtQlPercent(safeVal));
    }

    public void setPresetPattern(int targetX) {
        this.trainingTargetX = Math.max(1, targetX);
        this.serviceBlockTotal = this.trainingTargetX;
        if (DEBUG) {
            Log.d(TAG, "[PRESET] Установлен целевой параметр тренировочных дампов x = " + trainingTargetX);
        }
    }

    /**
     * Установка соотношения фаз дыхательного цикла ("1/1" или "1/2").
     */
    public synchronized void setBreathRatio(String ratio) {
        String normalized = ("1/2".equals(ratio != null ? ratio.trim() : "")) ? "1/2" : "1/1";
        this.currentBreathRatio = normalized;
        if (serviceAudioEngine != null) {
            serviceAudioEngine.setBreathRatio(this.currentBreathRatio);
        }
        if (DEBUG) {
            Log.d(TAG, "[BREATH_RATIO] Актуальное соотношение в сервисе: " + this.currentBreathRatio);
        }
    }

    public String getBreathRatio() {
        return currentBreathRatio;
    }

    /**
     * Управление фоновой UDP-трансляцией состояния и метрик на порт 45678.
     */
    public void setUdpBroadcastActive(boolean active) {
        udpBroadcastEnabled.set(active);
        if (active) {
            startUdpDiscoveryListener();
            startUdpBroadcastScheduler();
            sendUdpTelemetryPacketNow();
        } else {
            stopUdpBroadcastScheduler();
            sendUdpTelemetryPacketNow();
        }
    }

    public boolean isUdpBroadcastActive() {
        return udpBroadcastEnabled.get();
    }

    public void updateUdpSessionContext(
            String workoutMode,
            int blockTotal,
            double phimVal,
            double lfHfVal,
            double tpVal,
            double iaVal,
            double pstiScore,
            String rmssdStr
    ) {
        if (workoutMode != null && !workoutMode.trim().isEmpty()) {
            this.serviceWorkoutMode = workoutMode.trim();
        }
        this.serviceBlockTotal = Math.max(1, blockTotal);
        this.serviceLastPhimNumeric = phimVal;
        this.serviceLastLfHfNumeric = lfHfVal;
        this.serviceLastTpNumeric = tpVal;
        this.serviceLastIaNumeric = iaVal;
        this.serviceLastPstiScore = pstiScore;
        if (rmssdStr != null && !rmssdStr.trim().isEmpty()) {
            this.serviceCachedRmssd = rmssdStr.trim();
        }
    }

    /**
     * Перегрузка обновления контекста UDP с явным номером текущего собираемого блока (1..blockTotal).
     */
    public void updateUdpSessionContext(
            String workoutMode,
            int currentBlockNum,
            int blockTotal,
            double phimVal,
            double lfHfVal,
            double tpVal,
            double iaVal,
            double pstiScore,
            String rmssdStr
    ) {
        this.currentBlockNumber = Math.max(1, currentBlockNum);
        updateUdpSessionContext(
                workoutMode,
                blockTotal,
                phimVal,
                lfHfVal,
                tpVal,
                iaVal,
                pstiScore,
                rmssdStr
        );
    }

    public void sendUdpTelemetryPacketNow() {
        final boolean broadcastActive = udpBroadcastEnabled.get();
        final boolean soloMode = !broadcastActive;
        final boolean isPstiPhase = isPostiTraceActive;
        final boolean withoutModActive = withoutModulationMode;
        final boolean modulationActive = isRecording && !isPstiPhase && !withoutModActive;

        long periodMs = currentModulationPeriodMs > 0L ? currentModulationPeriodMs : DEFAULT_MODULATION_PERIOD_MS;
        final float periodSec = periodMs / 1000.0f;
        final float phase = modulationActive ? normalizePhase01(getServiceContourPhase()) : 0f;
        final String ratio = "1/2".equals(currentBreathRatio) ? "1/2" : "1/1";
        final long masterElapsedMs = SystemClock.elapsedRealtime();

        final String workoutMode = serviceWorkoutMode;
        final int blockNumber = Math.max(1, currentBlockNumber);
        final int blockTotal = Math.max(1, serviceBlockTotal);
        final String phaseMode = isPstiPhase ? "Тест PSTI" : "Тренировка";

        final double phimVal = serviceLastPhimNumeric;
        final double lfHfVal = serviceLastLfHfNumeric;
        final double tpVal = serviceLastTpNumeric;
        final double iaVal = serviceLastIaNumeric;
        final double pstiVal = serviceLastPstiScore;
        final String rmssdStr = serviceCachedRmssd;

        double ctpVal = isPstiPhase ? Double.NaN : currentTrendDelta;
        double ctdVal = isPstiPhase ? Double.NaN : previousCycleDeviation;
        double rtRtVal = isPstiPhase
                ? Double.NaN
                : HrvCalculator.calculateRetentionRatePct(getSessionEmaSeries(), HrvCalculator.DEFAULT_RETENTION_THRESHOLD);

        ScheduledExecutorService exec = udpScheduler;
        if (exec == null || exec.isShutdown() || exec.isTerminated()) {
            return;
        }
        try {
            exec.execute(() -> writeUdpTelemetryPacket(
                    broadcastActive, soloMode, modulationActive, phase, ratio, periodSec,
                    masterElapsedMs, workoutMode, blockNumber, blockTotal, isPstiPhase, phaseMode,
                    phimVal, lfHfVal, tpVal, iaVal, pstiVal, rmssdStr, ctpVal, ctdVal, rtRtVal
            ));
        } catch (Exception ignored) {
        }
    }

    private void startUdpBroadcastScheduler() {
        stopUdpBroadcastScheduler();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HrvService-UdpBroadcast");
            t.setDaemon(true);
            return t;
        });
        udpScheduler = scheduler;
        scheduler.scheduleAtFixedRate(() -> {
            if (!udpBroadcastEnabled.get()) {
                return;
            }
            if (!isUdpTickRunning.compareAndSet(false, true)) {
                return;
            }
            try {
                sendUdpTelemetryPacketNow();
            } finally {
                isUdpTickRunning.set(false);
            }
        }, 0L, UDP_BROADCAST_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopUdpBroadcastScheduler() {
        ScheduledExecutorService scheduler = udpScheduler;
        udpScheduler = null;
        isUdpTickRunning.set(false);
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    private void startUdpDiscoveryListener() {
        if (discoveryRunning.getAndSet(true)) {
            return;
        }
        closeDiscoverySocketQuietly();
        udpDiscoveryThread = new Thread(() -> {
            byte[] buffer = new byte[UDP_DISCOVERY_BUFFER_SIZE];
            DatagramSocket localSocket = null;
            try {
                localSocket = new DatagramSocket(null);
                localSocket.setReuseAddress(true);
                localSocket.bind(new InetSocketAddress(UDP_DISCOVERY_PORT));
                localSocket.setSoTimeout(UDP_DISCOVERY_SOCKET_TIMEOUT_MS);
                udpDiscoverySocket = localSocket;

                while (discoveryRunning.get()) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try {
                        localSocket.receive(packet);
                        InetAddress senderAddr = packet.getAddress();
                        String msg = new String(
                                packet.getData(),
                                packet.getOffset(),
                                packet.getLength(),
                                StandardCharsets.UTF_8
                        ).trim();
                        if (senderAddr != null && !senderAddr.isLoopbackAddress() && !msg.isEmpty()) {
                            discoveredClientIps.add(senderAddr);
                        }
                    } catch (SocketTimeoutException ignored) {
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception e) {
                if (DEBUG) {
                    Log.w(TAG, "[UDP_DISCOVERY] Ошибка сокета обнаружения: " + e.getMessage());
                }
            } finally {
                if (udpDiscoverySocket == localSocket) {
                    udpDiscoverySocket = null;
                }
                closeSocketQuietly(localSocket);
            }
        }, "HrvService-UdpDiscovery");
        udpDiscoveryThread.setDaemon(true);
        udpDiscoveryThread.start();
    }

    private void stopUdpDiscoveryListener() {
        discoveryRunning.set(false);
        closeDiscoverySocketQuietly();
        Thread threadToJoin = udpDiscoveryThread;
        udpDiscoveryThread = null;
        if (threadToJoin != null) {
            threadToJoin.interrupt();
            if (Thread.currentThread() != threadToJoin) {
                try {
                    threadToJoin.join(UDP_DISCOVERY_JOIN_MS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void closeDiscoverySocketQuietly() {
        DatagramSocket socketRef = udpDiscoverySocket;
        udpDiscoverySocket = null;
        closeSocketQuietly(socketRef);
    }

    private static void closeSocketQuietly(DatagramSocket socket) {
        if (socket != null) {
            try {
                socket.disconnect();
            } catch (Exception ignored) {
            }
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void writeUdpTelemetryPacket(
            boolean broadcastActive,
            boolean soloMode,
            boolean modulationActive,
            float phase,
            String ratio,
            float periodSec,
            long masterElapsedMs,
            String workoutMode,
            int blockNumber,
            int blockTotal,
            boolean isPstiPhase,
            String phaseMode,
            double phimVal,
            double lfHfVal,
            double tpVal,
            double iaVal,
            double pstiVal,
            String rmssdStr,
            double ctpVal,
            double ctdVal,
            double rtRtVal
    ) {
        try {
            JSONObject json = new JSONObject();
            json.put("broadcastActive", broadcastActive);
            json.put("soloMode", soloMode);
            json.put("modulationActive", modulationActive);
            json.put("phase", (double) phase);
            json.put("ratio", ratio);
            json.put("periodSec", (double) periodSec);
            json.put("masterElapsedMs", masterElapsedMs);

            json.put("workoutMode", workoutMode);
            json.put("modeName", workoutMode);
            json.put("blockNumber", blockNumber);
            json.put("blockIndex", blockNumber);
            json.put("blockTotal", blockTotal);
            json.put("isPstiPhase", isPstiPhase);
            json.put("phaseMode", phaseMode);

            if (!Double.isNaN(phimVal) && !Double.isInfinite(phimVal)) {
                json.put("phim", phimVal);
                json.put("Phm", phimVal);
            }
            if (!Double.isNaN(lfHfVal) && !Double.isInfinite(lfHfVal)) {
                json.put("lfHfRatio", lfHfVal);
                json.put("lfHf50", lfHfVal);
            }
            if (!Double.isNaN(tpVal) && !Double.isInfinite(tpVal)) {
                json.put("totalPower", tpVal);
                json.put("tp", tpVal);
            }
            if (!Double.isNaN(iaVal) && !Double.isInfinite(iaVal)) {
                json.put("stressIndex", iaVal);
                json.put("ia", iaVal);
            }
            if (!Double.isNaN(pstiVal) && !Double.isInfinite(pstiVal)) {
                json.put("pstiScore", pstiVal);
                json.put("psti", pstiVal);
            }

            json.put("rmssd", (rmssdStr != null && !rmssdStr.trim().isEmpty()) ? rmssdStr.trim() : "--");

            if (!Double.isNaN(ctpVal) && !Double.isInfinite(ctpVal)) {
                json.put("ctp", ctpVal);
            }
            if (!Double.isNaN(ctdVal) && !Double.isInfinite(ctdVal)) {
                json.put("ctd", ctdVal);
            }
            if (!Double.isNaN(rtRtVal) && !Double.isInfinite(rtRtVal)) {
                json.put("rtRt", rtRtVal);
            }

            byte[] payloadBytes = json.toString().getBytes(StandardCharsets.UTF_8);
            Set<InetAddress> targets = collectUdpTargetAddresses();

            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setBroadcast(true);
                for (InetAddress target : targets) {
                    try {
                        DatagramPacket packet = new DatagramPacket(
                                payloadBytes,
                                payloadBytes.length,
                                target,
                                UDP_BROADCAST_PORT
                        );
                        socket.send(packet);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception e) {
            if (DEBUG) {
                Log.w(TAG, "[UDP] Ошибка отправки пакета: " + e.getMessage());
            }
        }
    }

    private Set<InetAddress> collectUdpTargetAddresses() {
        Set<InetAddress> targets = new LinkedHashSet<>();
        try {
            targets.add(InetAddress.getByName("127.0.0.1"));
        } catch (Exception ignored) {
        }
        synchronized (discoveredClientIps) {
            targets.addAll(discoveredClientIps);
        }
        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface ni = interfaces.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) {
                        continue;
                    }
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress broadcast = ia.getBroadcast();
                        if (broadcast != null) {
                            targets.add(broadcast);
                        }
                        InetAddress computedBroadcast = computeIpv4Broadcast(
                                ia.getAddress(),
                                ia.getNetworkPrefixLength()
                        );
                        if (computedBroadcast != null) {
                            targets.add(computedBroadcast);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return targets;
    }

    private static InetAddress computeIpv4Broadcast(InetAddress addr, short prefixLength) {
        if (addr == null || prefixLength <= 0 || prefixLength > 32) {
            return null;
        }
        byte[] ipBytes = addr.getAddress();
        if (ipBytes == null || ipBytes.length != 4) {
            return null;
        }
        int mask = (prefixLength == 32) ? 0xFFFFFFFF : (-1 << (32 - prefixLength));
        int ipInt = ((ipBytes[0] & 0xFF) << 24)
                | ((ipBytes[1] & 0xFF) << 16)
                | ((ipBytes[2] & 0xFF) << 8)
                | (ipBytes[3] & 0xFF);
        int broadcastInt = ipInt | (~mask);

        byte[] out = new byte[]{
                (byte) ((broadcastInt >>> 24) & 0xFF),
                (byte) ((broadcastInt >>> 16) & 0xFF),
                (byte) ((broadcastInt >>> 8) & 0xFF),
                (byte) (broadcastInt & 0xFF)
        };
        try {
            return InetAddress.getByAddress(out);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Возвращает true, только если запись активна, не идёт фаза PSTI, не включён режим без модуляции,
     * контур отмечен активным и сам serviceMasterClock действительно запущен.
     */
    public boolean isClockContourRunning() {
        if (!isRecording || isPostiTraceActive || withoutModulationMode) {
            return false;
        }
        MasterClock clock = serviceMasterClock;
        synchronized (contourLock) {
            return contourActive && clock != null && clock.isRunning();
        }
    }

    /**
     * Обновляет внешний слушатель тиков без остановки уже работающего тактового и аудиоконтура.
     */
    public void setTickListener(MasterClock.MasterClockListener tickListener) {
        this.activeTickListener = tickListener;
    }

    /**
     * Проверяет, что при активном тактовом контуре аниматор MasterClock продолжает выдавать тики
     * после отключения/включения дисплея, и при необходимости возобновляет его.
     */
    public void ensureClockAnimatorRunning() {
        if (!isRecording || isPostiTraceActive || withoutModulationMode) {
            return;
        }
        MasterClock clock = serviceMasterClock;
        if (clock != null && clock.isRunning()) {
            clock.resumeIfStalled();
        }
    }

    private void restartAudioAndClockFromCurrentState() {
        if (!isRecording || isPostiTraceActive) {
            return;
        }
        float resumePhase;
        synchronized (contourLock) {
            resumePhase = normalizePhase01(getServiceContourPhase());
            suppressStalePhaseCorrection = true;
        }
        startAudioAndClock(this, resumePhase, this.activeTickListener);
    }

    // Устанавливает признак работы без модуляции и синхронизирует состояние аудио- и тактового контура
    public void setWithoutModulationMode(boolean active) {
        this.withoutModulationMode = active;
        if (DEBUG) {
            Log.d(TAG, "[WITHOUT_MODULATION] Состояние режима без модуляции в сервисе: " + active);
        }
        if (active) {
            closeRtQlRunIfNeeded();
            currentTrainingMicroSliceCount = 0;
            stopAudioAndClock();
        } else if (isRecording && !isPostiTraceActive) {
            restartAudioAndClockFromCurrentState();
        }
    }

    // Возвращает актуальный признак режима без модуляции в сервисе
    public boolean isWithoutModulationMode() {
        return withoutModulationMode;
    }

    public void setCalibrationCompleted(boolean completed) {
        this.calibrationCompleted = completed;
    }

    public boolean isCalibrationCompleted() {
        return calibrationCompleted;
    }

    /**
     * Единый флаг наличия модуляции для логики RtRt:
     * false — до завершения первых 100 интервалов, при активном Тесте PSTI или при активной кнопке без модуляции.
     */
    public boolean isModulationEnabled() {
        return isRecording && calibrationCompleted && !isPostiTraceActive && !withoutModulationMode;
    }

    public void setAudioResource(int resId) {
        this.currentAudioResId = resId;
        if (isRecording && !isPostiTraceActive && !withoutModulationMode) {
            if (serviceAudioEngine != null) {
                serviceAudioEngine.stop();
                serviceAudioEngine = null;
            }
            AudioPacerEngine engine = new AudioPacerEngine(this, currentAudioResId);
            engine.setBreathRatio(currentBreathRatio);
            serviceAudioEngine = engine;
            engine.prepareAsync(() -> {
                if (serviceAudioEngine == engine
                        && isRecording
                        && !isPostiTraceActive
                        && !withoutModulationMode) {
                    engine.start();
                }
            });
        }
    }

    public void setModulationPeriod(long durationMs) {
        this.currentModulationPeriodMs = Math.max(MIN_MODULATION_PERIOD_MS, Math.min(MAX_MODULATION_PERIOD_MS, durationMs));
        if (serviceMasterClock != null) {
            serviceMasterClock.setBaseDurationMs(this.currentModulationPeriodMs);
        }
    }

    public long getModulationPeriodMs() {
        return currentModulationPeriodMs;
    }

    public void startAudioAndClock(Context context, float initialPhase, MasterClock.MasterClockListener tickListener) {
        MasterClock.MasterClockListener listenerToKeep = (tickListener != null) ? tickListener : this.activeTickListener;
        stopAudioAndClock();
        this.activeTickListener = listenerToKeep;

        if (!isRecording || isPostiTraceActive || withoutModulationMode) {
            return;
        }

        final float safeInitialPhase = normalizePhase01(initialPhase);
        long nowElapsed = SystemClock.elapsedRealtime();

        synchronized (contourLock) {
            lastMicroContourPhase = safeInitialPhase;
            latestCyclePhase = safeInitialPhase;
            lastPhaseAnchorValue = safeInitialPhase;
            lastPhaseAnchorElapsedMs = nowElapsed;
            hasMicroContourBaseline = true;
            lastMicroSliceTotalCycles = contourTotalFullCycles;
            lastMicroSliceTimestampMs = System.currentTimeMillis();
            contourActive = true;
            suppressStalePhaseCorrection = true;
        }

        AudioPacerEngine engine = new AudioPacerEngine(context, currentAudioResId);
        engine.setBreathRatio(currentBreathRatio);
        serviceAudioEngine = engine;
        engine.prepareAsync(() -> {
            if (serviceAudioEngine == engine
                    && isRecording
                    && !isPostiTraceActive
                    && !withoutModulationMode) {
                engine.start();
            }
        });

        MasterClock clock = new MasterClock(phase -> {
            if (isHandlingClockTick) {
                return;
            }
            isHandlingClockTick = true;
            try {
                float normPhase = normalizePhase01(phase);
                updateContourPhaseTracking(normPhase);
                AudioPacerEngine activeEngine = serviceAudioEngine;
                if (activeEngine != null && isRecording && !isPostiTraceActive && !withoutModulationMode) {
                    activeEngine.updatePhase(normPhase);
                }
                MasterClock.MasterClockListener currentListener = this.activeTickListener;
                if (currentListener != null) {
                    currentListener.onTick(normPhase);
                }
            } finally {
                isHandlingClockTick = false;
            }
        });
        serviceMasterClock = clock;

        clock.setBaseDurationMs(currentModulationPeriodMs);
        clock.start(safeInitialPhase);
    }

    public void adjustServicePhase(float targetPhase) {
        if (withoutModulationMode) {
            if (DEBUG) {
                Log.d(TAG, "[WITHOUT_MODULATION] Коррекция фазы заблокирована в режиме без модуляции");
            }
            return;
        }
        float normalized = targetPhase % 1.0f;
        if (normalized < 0f) {
            normalized += 1.0f;
        }
        float currentPhaseNow;
        synchronized (contourLock) {
            currentPhaseNow = normalizePhase01(getServiceContourPhase());
            latestCyclePhase = normalized;
            lastPhaseAnchorValue = normalized;
            lastPhaseAnchorElapsedMs = SystemClock.elapsedRealtime();
        }
        float diff = Math.abs(normalized - currentPhaseNow);
        if (diff > 0.5f) {
            diff = 1.0f - diff;
        }
        if (diff < 0.01f && serviceMasterClock != null && serviceMasterClock.isRunning()) {
            return;
        }
        if (serviceMasterClock != null) {
            serviceMasterClock.adjustPhase(normalized);
        }
    }

    public void stopAudioAndClock() {
        this.activeTickListener = null;
        isHandlingClockTick = false;
        MasterClock clock = serviceMasterClock;
        serviceMasterClock = null;

        if (clock != null) {
            float lastLivePhase = normalizePhase01(clock.getCurrentPhaseValue());
            synchronized (contourLock) {
                latestCyclePhase = lastLivePhase;
                lastMicroContourPhase = lastLivePhase;
                lastPhaseAnchorValue = lastLivePhase;
                lastPhaseAnchorElapsedMs = SystemClock.elapsedRealtime();
                contourActive = false;
            }
            clock.stop();
        } else {
            synchronized (contourLock) {
                contourActive = false;
            }
        }

        AudioPacerEngine engine = serviceAudioEngine;
        serviceAudioEngine = null;
        if (engine != null) {
            engine.stop();
        }
    }

    private float normalizePhase01(float rawPhase) {
        if (Float.isNaN(rawPhase) || Float.isInfinite(rawPhase)) {
            return 0.0f;
        }
        float p = rawPhase % 1.0f;
        if (p < 0.0f) {
            p += 1.0f;
        }
        return p % 1.0f;
    }

    private float getServiceContourPhase() {
        synchronized (contourLock) {
            if (!contourActive || !isRecording || isPostiTraceActive || withoutModulationMode) {
                return normalizePhase01(latestCyclePhase);
            }
            MasterClock clock = serviceMasterClock;
            float clockPhase = (clock != null && clock.isRunning())
                    ? normalizePhase01(clock.getCurrentPhaseValue())
                    : normalizePhase01(latestCyclePhase);

            long nowElapsed = SystemClock.elapsedRealtime();
            long periodMs = Math.max(MIN_MODULATION_PERIOD_MS,
                    Math.min(MAX_MODULATION_PERIOD_MS, currentModulationPeriodMs));

            // Резервный ход фазы по монотонной шкале времени при паузе/остановке аниматора при выключенном дисплее
            if (lastPhaseAnchorElapsedMs > 0L && nowElapsed > lastPhaseAnchorElapsedMs) {
                long deltaMs = nowElapsed - lastPhaseAnchorElapsedMs;
                float expectedAdvance = (float) (((double) deltaMs % (double) periodMs) / (double) periodMs);
                float expectedPhase = normalizePhase01(lastPhaseAnchorValue + expectedAdvance);

                float diff = Math.abs(clockPhase - lastPhaseAnchorValue);
                if (diff > 0.5f) diff = 1.0f - diff;

                if (deltaMs > 250L && diff < 0.002f) {
                    if (expectedPhase < lastPhaseAnchorValue) {
                        contourTotalFullCycles++;
                        contourCompletedFullCycles = contourTotalFullCycles;
                    }
                    lastPhaseAnchorValue = expectedPhase;
                    lastPhaseAnchorElapsedMs = nowElapsed;
                    lastMicroContourPhase = expectedPhase;
                    latestCyclePhase = expectedPhase;
                    return expectedPhase;
                }
            }

            lastPhaseAnchorValue = clockPhase;
            lastPhaseAnchorElapsedMs = nowElapsed;
            latestCyclePhase = clockPhase;
            return clockPhase;
        }
    }

    private void updateContourPhaseTracking(float phase) {
        float norm = normalizePhase01(phase);
        long nowElapsed = SystemClock.elapsedRealtime();
        synchronized (contourLock) {
            if (hasMicroContourBaseline) {
                float prev = normalizePhase01(lastMicroContourPhase);
                // Фиксируем пересечение нулевой границы контура (монотонный счётчик оборотов)
                if (prev - norm > 0.5f) {
                    contourTotalFullCycles++;
                    contourCompletedFullCycles = contourTotalFullCycles;
                }
            }
            lastMicroContourPhase = norm;
            latestCyclePhase = norm;
            lastPhaseAnchorValue = norm;
            lastPhaseAnchorElapsedMs = nowElapsed;
            hasMicroContourBaseline = true;
        }
    }

    private void resetCycleMetricsState() {
        long now = System.currentTimeMillis();
        long nowElapsed = SystemClock.elapsedRealtime();
        float startPhase = getServiceContourPhase();
        synchronized (contourLock) {
            lastMicroSliceTimestampMs = now;
            lastMicroContourPhase = startPhase;
            lastPhaseAnchorValue = startPhase;
            lastPhaseAnchorElapsedMs = nowElapsed;
            hasMicroContourBaseline = true;
            contourCompletedFullCycles = 0;
            contourTotalFullCycles = 0;
            lastMicroSliceTotalCycles = 0;
            contourActive = false;
        }
        currentTrendDelta = 0.0;
        currentCycleEma = 0.0;
        previousCycleDeviation = 0.0;
        hasPreviousCycleDeviation = false;
        resetRtQlSession();
        synchronized (currentMacroDumpEmaList) {
            currentMacroDumpEmaList.clear();
        }
        synchronized (sessionEmaSeries) {
            sessionEmaSeries.clear();
        }
    }

    /**
     * Переводит фазу, вычисленную от начала буфера (t = 0 внутри rrList), к моменту конца буфера (t = totalMs).
     */
    public static float shiftPhaseToWindowEnd(float startPhase, long totalWindowMs, long periodMs) {
        float normStart = startPhase % 1.0f;
        if (normStart < 0f) {
            normStart += 1.0f;
        }
        if (totalWindowMs <= 0L || periodMs <= 0L) {
            return normStart;
        }
        double deltaCycles = (double) totalWindowMs / (double) periodMs;
        float shifted = (float) (((double) normStart + deltaCycles) % 1.0);
        if (shifted < 0f) {
            shifted += 1.0f;
        }
        return shifted % 1.0f;
    }

    private void resetPhaseCycleBuffers() {
        synchronized (rsaCycleBuffer) {
            rsaCycleBuffer.clear();
            rsaCycleAccumulatedMs = 0;
        }
        synchronized (rsaFiveCycleBuffer) {
            rsaFiveCycleBuffer.clear();
            rsaFiveCycleAccumulatedMs = 0;
            rsaCycleChunkCount = 0;
        }
    }

    public void startSessionRecording() {
        sessionManager.resetSession();
        synchronized (rawSessionDataPoints) { rawSessionDataPoints.clear(); }
        synchronized (trainingDataPoints) { trainingDataPoints.clear(); }
        synchronized (testDataPoints) { testDataPoints.clear(); }
        synchronized (trainingMicroSliceLfHfList) { trainingMicroSliceLfHfList.clear(); }
        synchronized (cleanTrainingRrBuffer) { cleanTrainingRrBuffer.clear(); }
        synchronized (cleanTestRrBuffer) { cleanTestRrBuffer.clear(); }
        synchronized (cleanTrainingLfHfList) { cleanTrainingLfHfList.clear(); }
        synchronized (cleanTestLfHfList) { cleanTestLfHfList.clear(); }
        synchronized (slidingWindowList) { slidingWindowList.clear(); }
        synchronized (snapshotBuffer) { snapshotBuffer.clear(); }
        resetPhaseCycleBuffers();
        synchronized (macroRrBuffer) { macroRrBuffer.clear(); }
        synchronized (macroHrWindow) { macroHrWindow.clear(); }

        sliceCounter = 0;
        dumpCounter = 1;
        currentBlockNumber = 1;
        calibrationCompleted = false;
        withoutModulationMode = false;
        suppressStalePhaseCorrection = false;
        currentBreathRatio = "1/1";
        synchronized (contourLock) {
            latestCyclePhase = 0.0f;
            lastPhaseAnchorValue = 0.0f;
            lastPhaseAnchorElapsedMs = SystemClock.elapsedRealtime();
        }

        long derivedPeriodMs = currentModulationPeriodMs > 0L ? currentModulationPeriodMs : DEFAULT_MODULATION_PERIOD_MS;
        this.currentModulationPeriodMs = Math.max(MIN_MODULATION_PERIOD_MS, Math.min(MAX_MODULATION_PERIOD_MS, derivedPeriodMs));
        if (serviceMasterClock != null) {
            serviceMasterClock.setBaseDurationMs(this.currentModulationPeriodMs);
        }

        long now = System.currentTimeMillis();
        currentDumpStartTime = now;
        resetCycleMetricsState();
        synchronized (contourLock) {
            lastMicroSliceTimestampMs = now;
        }

        isPostiTraceActive = false;
        postiCompletionTriggered = false;
        counterSinceLastProcess = 0;
        isRecording = true;
        updateNotificationText("Идет запись сессии ВСР...");
    }

    public void stopSessionRecording() {
        closeRtQlRunIfNeeded();
        rtQlSessionTotalTransitions += rtQlSegmentTransitions;
        rtQlSegmentTransitions = 0;
        int tailSlices = (currentTrainingMicroSliceCount >= 2)
                ? Math.min(currentTrainingMicroSliceCount, 5)
                : 0;
        finalizedTrainingDumps = trainingMacroDumpCount + (tailSlices / 6.0);
        sessionRtQlFinalized = true;
        currentTrainingMicroSliceCount = 0;

        isRecording = false;
        calibrationCompleted = false;
        isPostiTraceActive = false;
        postiCompletionTriggered = false;
        withoutModulationMode = false;
        suppressStalePhaseCorrection = false;
        currentBreathRatio = "1/1";
        udpBroadcastEnabled.set(false);
        stopUdpBroadcastScheduler();
        stopAudioAndClock();

        // Сбрасываем счётчики активного сегмента RtQl после фиксации итогового значения сессии
        rtQlPrevSign = 0;
        rtQlCurrentRunLen = 0;
        rtQlSegmentTransitions = 0;

        synchronized (contourLock) {
            contourActive = false;
            contourCompletedFullCycles = 0;
            contourTotalFullCycles = 0;
            lastMicroSliceTotalCycles = 0;
            lastPhaseAnchorValue = 0.0f;
            lastPhaseAnchorElapsedMs = 0L;
        }

        synchronized (slidingWindowList) {
            if (slidingWindowList.size() >= 16 && counterSinceLastProcess > 0) {
                processAndSaveWindow(new ArrayList<>(slidingWindowList));
            }
        }
        resetPhaseCycleBuffers();
        synchronized (macroRrBuffer) {
            macroRrBuffer.clear();
        }
        synchronized (macroHrWindow) {
            macroHrWindow.clear();
        }
        synchronized (currentMacroDumpEmaList) {
            currentMacroDumpEmaList.clear();
        }
        synchronized (trainingMicroSliceLfHfList) {
            trainingMicroSliceLfHfList.clear();
        }
        synchronized (cleanTrainingRrBuffer) {
            cleanTrainingRrBuffer.clear();
        }
        synchronized (cleanTestRrBuffer) {
            cleanTestRrBuffer.clear();
        }
        synchronized (cleanTrainingLfHfList) {
            cleanTrainingLfHfList.clear();
        }
        synchronized (cleanTestLfHfList) {
            cleanTestLfHfList.clear();
        }

        updateNotificationText("Мониторинг активен (запись остановлена)");
    }

    public void startPostiRecording() {
        closeRtQlRunIfNeeded();
        rtQlSessionTotalTransitions += rtQlSegmentTransitions;
        rtQlSegmentTransitions = 0;
        currentTrainingMicroSliceCount = 0;

        withoutModulationMode = false;
        suppressStalePhaseCorrection = false;
        isPostiTraceActive = true;
        postiCompletionTriggered = false;
        resetPhaseCycleBuffers();
        synchronized (cleanTestRrBuffer) {
            cleanTestRrBuffer.clear();
        }
        synchronized (cleanTestLfHfList) {
            cleanTestLfHfList.clear();
        }
        stopAudioAndClock();
        updateNotificationText("Замер следовой когерентности (PSTI)...");
    }

    public void stopPostiRecording() {
        isPostiTraceActive = false;
        postiCompletionTriggered = false;
        resetPhaseCycleBuffers();
        synchronized (cleanTestRrBuffer) {
            cleanTestRrBuffer.clear();
        }
        updateNotificationText("Замер PSTI завершен");
    }

    public List<Double> getTrainingMicroSliceLfHfList() {
        synchronized (trainingMicroSliceLfHfList) {
            return new ArrayList<>(trainingMicroSliceLfHfList);
        }
    }

    public List<Double> getCleanTrainingLfHfList() {
        synchronized (cleanTrainingLfHfList) {
            return new ArrayList<>(cleanTrainingLfHfList);
        }
    }

    public List<Double> getCleanTestLfHfList() {
        synchronized (cleanTestLfHfList) {
            return new ArrayList<>(cleanTestLfHfList);
        }
    }

    public boolean isPostiTraceActive() {
        return isPostiTraceActive;
    }

    public boolean isPstiPhaseActive() {
        return isPostiTraceActive;
    }

    public List<DataPoint> getTrainingDataPoints() {
        synchronized (trainingDataPoints) {
            return new ArrayList<>(trainingDataPoints);
        }
    }

    public List<DataPoint> getTestDataPoints() {
        synchronized (testDataPoints) {
            return new ArrayList<>(testDataPoints);
        }
    }

    public List<Integer> getPostiRrData() {
        return sessionManager.getRawSessionData();
    }

    public void addDataPoint(DataPoint dp) {
        if (!isRecording) return;
        synchronized (rawSessionDataPoints) {
            rawSessionDataPoints.add(dp);
        }
    }

    public List<DataPoint> getSessionDataPoints() {
        synchronized (rawSessionDataPoints) {
            return new ArrayList<>(rawSessionDataPoints);
        }
    }

    public void addRrInterval(int rrMs) {
        if (!isRecording) return;

        sessionManager.addRrInterval(rrMs);

        if (rrMs > 300 && rrMs < 2000) {
            // 1. МИКРО-УРОВЕНЬ: Скользящее окно (150/50 RR)
            synchronized (slidingWindowList) {
                slidingWindowList.add(rrMs);
                while (slidingWindowList.size() > WINDOW_SIZE) {
                    slidingWindowList.remove(0);
                }

                counterSinceLastProcess++;
                if (slidingWindowList.size() >= WINDOW_SIZE && counterSinceLastProcess >= STEP_SIZE) {
                    counterSinceLastProcess = 0;
                    processAndSaveWindow(new ArrayList<>(slidingWindowList));
                }
            }

            // 1b. Независимые (неперекрывающиеся) окна по 150 RR для расчёта PSTI по средним
            accumulateCleanPstiWindow(rrMs, isPostiTraceActive);

            // 2. Оценка фазы волны по 5 циклам из 10-секундного буфера (~50 RR) - только во время тренировки
            if (!isPostiTraceActive) {
                List<Integer> fiveCycleCopy = null;
                int fiveCycleMsCopy = 0;

                synchronized (rsaCycleBuffer) {
                    rsaCycleBuffer.add(rrMs);
                    rsaCycleAccumulatedMs += rrMs;

                    if (rsaCycleAccumulatedMs >= TARGET_CYCLE_MS) {
                        List<Integer> chunkCopy = new ArrayList<>(rsaCycleBuffer);
                        int chunkMsCopy = rsaCycleAccumulatedMs;
                        rsaCycleBuffer.clear();
                        rsaCycleAccumulatedMs = 0;

                        synchronized (rsaFiveCycleBuffer) {
                            rsaFiveCycleBuffer.addAll(chunkCopy);
                            rsaFiveCycleAccumulatedMs += chunkMsCopy;
                            rsaCycleChunkCount++;

                            if (rsaCycleChunkCount >= TARGET_CYCLE_CHUNKS) {
                                fiveCycleCopy = new ArrayList<>(rsaFiveCycleBuffer);
                                fiveCycleMsCopy = rsaFiveCycleAccumulatedMs;
                                rsaFiveCycleBuffer.clear();
                                rsaFiveCycleAccumulatedMs = 0;
                                rsaCycleChunkCount = 0;
                            }
                        }
                    }
                }

                if (fiveCycleCopy != null) {
                    evaluateCyclePhaseCorrection(fiveCycleCopy, fiveCycleMsCopy);
                }
            }

            // 3. МАКРО-УРОВЕНЬ: Накопление 300 RR для макро-дампа
            int rrCount;
            int currentHr = 0;
            boolean shouldNotifyProgress = false;
            boolean shouldTriggerMacroDump = false;
            List<Integer> dumpSnapshotData = null;
            List<Integer> partialRrCopy = null;
            int avgHr = 0;
            int dumpIndexSnapshot;
            boolean pstiSnapshot;

            synchronized (macroRrBuffer) {
                macroRrBuffer.add(rrMs);
                int instantHr = Math.round(60000.0f / rrMs);
                macroHrWindow.add(instantHr);

                rrCount = macroRrBuffer.size();
                dumpIndexSnapshot = dumpCounter;
                pstiSnapshot = isPostiTraceActive;

                if (rrCount < TARGET_MACRO_RR_COUNT && (rrCount % 10 == 0)) {
                    currentHr = calculateAverageHr(macroHrWindow);
                    partialRrCopy = new ArrayList<>(macroRrBuffer);
                    shouldNotifyProgress = true;
                } else if (rrCount >= TARGET_MACRO_RR_COUNT) {
                    dumpSnapshotData = new ArrayList<>(macroRrBuffer);
                    avgHr = calculateAverageHr(macroHrWindow);
                    macroRrBuffer.clear();
                    macroHrWindow.clear();
                    shouldTriggerMacroDump = true;
                }
            }

            if (callback != null && !shouldTriggerMacroDump) {
                callback.onMacroRrCountChanged(rrCount, dumpIndexSnapshot, pstiSnapshot);
                if (shouldNotifyProgress && partialRrCopy != null) {
                    HrvCalculator.Metrics partialMetrics = HrvCalculator.calculate(partialRrCopy);
                    callback.onMacroProgressUpdated(rrCount, TARGET_MACRO_RR_COUNT, currentHr, partialMetrics);
                }
            }

            if (shouldTriggerMacroDump && dumpSnapshotData != null) {
                processAndSaveMacroDump(dumpSnapshotData, avgHr);
            }
        }
    }

    private void accumulateCleanPstiWindow(int rrMs, boolean pstiPhase) {
        List<Integer> targetBuffer = pstiPhase ? cleanTestRrBuffer : cleanTrainingRrBuffer;
        List<Double> targetLfHfList = pstiPhase ? cleanTestLfHfList : cleanTrainingLfHfList;

        synchronized (targetBuffer) {
            targetBuffer.add(rrMs);
            if (targetBuffer.size() >= CLEAN_PSTI_WINDOW_SIZE) {
                List<Integer> cleanWindow = new ArrayList<>(targetBuffer);
                targetBuffer.clear();

                try {
                    HrvCalculator.Metrics metrics = HrvCalculator.calculate(cleanWindow);
                    if (metrics != null && metrics.isValid
                            && !Double.isNaN(metrics.lfHfRatio)
                            && !Double.isInfinite(metrics.lfHfRatio)
                            && metrics.lfHfRatio > 0.0) {
                        synchronized (targetLfHfList) {
                            targetLfHfList.add(metrics.lfHfRatio);
                        }
                        if (DEBUG) {
                            Log.d(TAG, String.format(Locale.US,
                                    "[PSTI_CLEAN_150] Завершено чистое окно 150 RR (%s, всего окон: %d) | LF/HF: %.4f",
                                    pstiPhase ? "TEST" : "TRAIN",
                                    targetLfHfList.size(),
                                    metrics.lfHfRatio));
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
    }

    private int calculateAverageHr(List<Integer> hrList) {
        if (hrList == null || hrList.isEmpty()) return 0;
        int sum = 0;
        for (int hr : hrList) {
            sum += hr;
        }
        return Math.round((float) sum / hrList.size());
    }

    private String resolveSnapshotBreathRatio(boolean pstiPhase) {
        if (pstiPhase) {
            return "--";
        }
        return "1/2".equals(currentBreathRatio) ? "1/2" : "1/1";
    }

    private void processAndSaveMacroDump(List<Integer> dumpData, int avgHr) {
        try {
            HrvCalculator.Metrics metrics = HrvCalculator.calculate(dumpData);
            if (metrics != null && metrics.isValid) {
                boolean wasPstiPhase = isPstiPhaseActive();

                // Номер завершённого тренировочного блока в диапазоне 1..trainingTargetX; для фазы PSTI фиксируем 1
                int completedBlockNumber = wasPstiPhase
                        ? 1
                        : Math.min(trainingTargetX, Math.max(1, currentBlockNumber));

                boolean isTrainingCycleComplete = (!wasPstiPhase && completedBlockNumber >= trainingTargetX);
                boolean snapshotWithoutModulation = withoutModulationMode;
                String snapshotBreathRatio = resolveSnapshotBreathRatio(wasPstiPhase);

                if (!wasPstiPhase && !snapshotWithoutModulation) {
                    trainingMacroDumpCount++;
                }
                currentTrainingMicroSliceCount = 0;

                float macroPhase = getServiceContourPhase();
                float currentModulationSec = currentModulationPeriodMs / 1000.0f;

                serviceLastPhimNumeric = macroPhase;
                serviceLastLfHfNumeric = metrics.lfHfRatio;
                serviceLastTpNumeric = metrics.totalPower;
                double iaPct = (metrics.lfPower + metrics.hfPower > 0.0)
                        ? Math.max(0.0, Math.min(100.0, ((2.0 * metrics.lfPower / (metrics.lfPower + metrics.hfPower)) - 1.0) * 100.0))
                        : 100.0;
                serviceLastIaNumeric = iaPct;

                // Усреднённая EMA по микросрезам завершённого макродампа
                double macroAvgEma = 0.0;
                synchronized (currentMacroDumpEmaList) {
                    if (!currentMacroDumpEmaList.isEmpty()) {
                        double sumEma = 0.0;
                        int validCount = 0;
                        for (Double val : currentMacroDumpEmaList) {
                            if (val != null && !Double.isNaN(val) && !Double.isInfinite(val)) {
                                sumEma += val;
                                validCount++;
                            }
                        }
                        if (validCount > 0) {
                            macroAvgEma = sumEma / validCount;
                        }
                        currentMacroDumpEmaList.clear();
                    }
                }

                // Точный момент завершения макро-дампа (мастер-таймлайн Room)
                long dumpEndTime = System.currentTimeMillis();

                // Автономное формирование неизменяемого SessionSnapshot с текущим сквозным dumpIndex и breathRatio
                SessionSnapshot dumpSnapshot = new SessionSnapshot(
                        dumpEndTime,
                        metrics,
                        currentModulationSec,
                        wasPstiPhase,
                        true,  // isMacroDump = true
                        snapshotWithoutModulation,
                        sliceCounter,
                        dumpCounter,
                        completedBlockNumber,
                        macroPhase,
                        snapshotBreathRatio,
                        previousCycleDeviation,
                        currentCycleEma,
                        macroAvgEma
                );

                synchronized (snapshotBuffer) {
                    snapshotBuffer.add(dumpSnapshot);
                }

                // Нарезка и маршрутизация DataPoint строго по временным границам макро-дампа
                sliceAndRouteDataPoints(currentDumpStartTime, dumpEndTime, wasPstiPhase);

                // Смещаем границу начала следующего дампа на текущую точку завершения
                currentDumpStartTime = dumpEndTime;

                // Определяем следующую фазу заранее для передачи в QuantumContext (устранение гонки потоков)
                boolean nextIsPstiPhase;
                if (wasPstiPhase) {
                    nextIsPstiPhase = false;
                } else if (isTrainingCycleComplete) {
                    nextIsPstiPhase = true;
                } else {
                    nextIsPstiPhase = false;
                }

                // Автономное переключение фаз и номера текущего собираемого блока внутри сервиса ДО вызова колбэка
                if (wasPstiPhase) {
                    stopPostiRecording();
                    // После завершения PSTI следующий собираемый тренировочный блок — №1
                    currentBlockNumber = 1;
                    if (DEBUG) {
                        Log.d(TAG, String.format(Locale.US, "[PSTI] Завершён макро-дамп теста PSTI (Dump #%d) | Финальный LF/HF дампа: %.4f",
                                dumpCounter, metrics.lfHfRatio));
                    }
                } else if (isTrainingCycleComplete) {
                    // Тренировочный цикл завершён: переходим в фазу PSTI, счётчик блоков сбрасываем в 1
                    currentBlockNumber = 1;
                    startPostiRecording();
                } else {
                    // Промежуточный тренировочный блок закрыт: переводим счётчик на следующий собираемый блок
                    currentBlockNumber = Math.min(trainingTargetX, completedBlockNumber + 1);
                }

                if (DEBUG) {
                    Log.d(TAG, String.format(Locale.US, "[HRV_SERVICE] [МАКРО-ДАМП] Сформирован дамп (Dump #%d, PSTI phase: %b) | Без модуляции: %b | Блок %d/%d | RMSSD: %.1f ms | LF/HF: %.2f | Фаза (цикл): %.2f | Ratio: %s | MacroAvgEMA: %.4f | RtQl: %s",
                            dumpCounter, wasPstiPhase, snapshotWithoutModulation, completedBlockNumber, trainingTargetX, metrics.rmssd, metrics.lfHfRatio, macroPhase, snapshotBreathRatio, macroAvgEma, formatRtQlBracketed(getCurrentSessionRtQl())));
                }

                if (callback != null) {
                    if (dumpCounter == 1 && !wasPstiPhase) {
                        callback.onFirstDumpBaselineReady(currentModulationSec, new ArrayList<>(dumpData));
                    }

                    QuantumContext quantum = new QuantumContext(dumpCounter, completedBlockNumber, wasPstiPhase, nextIsPstiPhase, trainingTargetX, macroPhase);
                    callback.onMacroDumpCompleted(avgHr, metrics, TARGET_MACRO_RR_COUNT, quantum);
                }

                // Очищаем выборки микросрезов и чистых 150-RR окон при старте нового тренировочного цикла после PSTI
                if (wasPstiPhase) {
                    synchronized (trainingMicroSliceLfHfList) {
                        trainingMicroSliceLfHfList.clear();
                    }
                    synchronized (cleanTrainingRrBuffer) {
                        cleanTrainingRrBuffer.clear();
                    }
                    synchronized (cleanTrainingLfHfList) {
                        cleanTrainingLfHfList.clear();
                    }
                    synchronized (cleanTestLfHfList) {
                        cleanTestLfHfList.clear();
                    }
                }

                // Инкремент сквозного счетчика дампов
                dumpCounter++;

                if (callback != null) {
                    callback.onMacroRrCountChanged(0, dumpCounter, isPostiTraceActive);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * Нарезка и маршрутизация секундных точек DataPoint по временным рамкам макро-дампа.
     * Отсекает лишние хвосты на стыках и распределяет данные в целевые списки.
     */
    private void sliceAndRouteDataPoints(long startTime, long endTime, boolean isPsti) {
        synchronized (rawSessionDataPoints) {
            List<DataPoint> sliceList = new ArrayList<>();
            for (DataPoint dp : rawSessionDataPoints) {
                long dpTime = dp.getTimestamp();
                if (dpTime >= startTime && dpTime <= endTime) {
                    sliceList.add(dp);
                }
            }

            if (!sliceList.isEmpty()) {
                if (isPsti) {
                    synchronized (testDataPoints) {
                        testDataPoints.addAll(sliceList);
                    }
                } else {
                    synchronized (trainingDataPoints) {
                        trainingDataPoints.addAll(sliceList);
                    }
                }
            }

            rawSessionDataPoints.removeIf(dp -> dp.getTimestamp() <= endTime);
        }
    }

    private void evaluateCyclePhaseCorrection(List<Integer> cycleRrList, int totalMs) {
        // Минимальный объем выборки для расчета фазы — 30 RR
        if (cycleRrList == null || cycleRrList.size() < 30) return;
        int rrCount = cycleRrList.size();
        long periodSnapshot = currentModulationPeriodMs;
        String ratioSnapshot = currentBreathRatio;

        try {
            float startPhase = MayerWaveAnalyzer.calculateInitialPhase(cycleRrList, periodSnapshot);
            float shiftedPhase = shiftPhaseToWindowEnd(startPhase, totalMs, periodSnapshot);
            synchronized (contourLock) {
                latestCyclePhase = shiftedPhase;
                lastPhaseAnchorValue = shiftedPhase;
                lastPhaseAnchorElapsedMs = SystemClock.elapsedRealtime();
                suppressStalePhaseCorrection = false;
            }
            serviceLastPhimNumeric = shiftedPhase;
            if (DEBUG && callback != null) {
                callback.onCyclePhaseDiagnostic(rrCount, totalMs, periodSnapshot, ratioSnapshot, startPhase, shiftedPhase);
            }
            if (callback != null) {
                callback.onPhaseCorrectionCalculated(shiftedPhase);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void processAndSaveWindow(List<Integer> windowData) {
        try {
            HrvCalculator.Metrics metrics = HrvCalculator.calculate(windowData);
            if (metrics != null && metrics.isValid) {
                sliceCounter++;
                float currentModulationSec = currentModulationPeriodMs / 1000.0f;
                int activeBlockNum = Math.max(1, currentBlockNumber);

                if (!isPostiTraceActive && !Double.isNaN(metrics.lfHfRatio) && !Double.isInfinite(metrics.lfHfRatio) && metrics.lfHfRatio > 0.0) {
                    synchronized (trainingMicroSliceLfHfList) {
                        trainingMicroSliceLfHfList.add(metrics.lfHfRatio);
                    }
                }

                long sliceTimestampMs = System.currentTimeMillis();
                float endContourPhase;
                int fullCyclesInSlice;
                float startContourPhase;
                long windowDurationMs;
                final boolean modulationEnabled = isModulationEnabled();

                synchronized (contourLock) {
                    endContourPhase = getServiceContourPhase();
                    if (!hasMicroContourBaseline) {
                        lastMicroSliceTimestampMs = sliceTimestampMs;
                        lastMicroContourPhase = endContourPhase;
                        lastMicroSliceTotalCycles = contourTotalFullCycles;
                        hasMicroContourBaseline = true;
                    }

                    startContourPhase = normalizePhase01(lastMicroContourPhase);
                    windowDurationMs = Math.max(0L, sliceTimestampMs - lastMicroSliceTimestampMs);

                    // Монотонное приращение полных циклов между границами соседних микросрезов
                    fullCyclesInSlice = Math.max(0, contourTotalFullCycles - lastMicroSliceTotalCycles);

                    lastMicroSliceTimestampMs = sliceTimestampMs;
                    lastMicroContourPhase = endContourPhase;
                    lastMicroSliceTotalCycles = contourTotalFullCycles;
                    contourCompletedFullCycles = contourTotalFullCycles;
                }

                double nExp = 0.0;
                double nFact = 0.0;
                double cycleIaPct = 0.0;
                double currentDeviation = 0.0;
                double trendDelta = 0.0;

                if (modulationEnabled) {
                    if (!isPostiTraceActive && !withoutModulationMode) {
                        currentTrainingMicroSliceCount = Math.min(5, currentTrainingMicroSliceCount + 1);
                    }

                    nExp = HrvCalculator.calculateExpectedCycles(windowDurationMs, currentModulationPeriodMs);
                    nFact = HrvCalculator.calculateFactCyclesFromPhase(startContourPhase, endContourPhase, fullCyclesInSlice);
                    cycleIaPct = HrvCalculator.calculateCycleAttractorIndexPercent(nFact, nExp);
                    currentDeviation = HrvCalculator.calculateCycleDeviation(nFact, nExp);
                    trendDelta = hasPreviousCycleDeviation ? (currentDeviation - previousCycleDeviation) : 0.0;

                    currentTrendDelta = trendDelta;
                    previousCycleDeviation = currentDeviation;
                    hasPreviousCycleDeviation = true;

                    int sign = resolveStrictPolaritySign(trendDelta, currentDeviation);
                    if (sign == 0) {
                        closeRtQlRunIfNeeded();
                    } else if (rtQlPrevSign == 0) {
                        rtQlPrevSign = sign;
                        rtQlCurrentRunLen = 1;
                    } else if (sign == -rtQlPrevSign) {
                        rtQlCurrentRunLen++;
                        rtQlPrevSign = sign;
                    } else {
                        // Знак сохранился (+/+ -> +/+ или -/- -> -/-): закрываем старую серию и начинаем новую с текущей строки
                        closeRtQlRunIfNeeded();
                        rtQlPrevSign = sign;
                        rtQlCurrentRunLen = 1;
                    }

                    currentCycleEma = HrvCalculator.updateCycleEma(
                            currentCycleEma,
                            nFact,
                            nExp,
                            HrvCalculator.DEFAULT_CYCLE_EMA_ALPHA
                    );

                    synchronized (currentMacroDumpEmaList) {
                        currentMacroDumpEmaList.add(currentCycleEma);
                    }
                    synchronized (sessionEmaSeries) {
                        sessionEmaSeries.add(currentCycleEma);
                    }
                } else {
                    closeRtQlRunIfNeeded();
                    cycleIaPct = 0.0;
                    currentTrendDelta = 0.0;
                    previousCycleDeviation = 0.0;
                    hasPreviousCycleDeviation = false;
                    if (isPostiTraceActive) {
                        currentCycleEma = 0.0;
                    }
                }

                serviceLastLfHfNumeric = metrics.lfHfRatio;
                serviceLastTpNumeric = metrics.totalPower;
                serviceLastIaNumeric = (metrics.lfPower + metrics.hfPower > 0.0)
                        ? Math.max(0.0, Math.min(100.0, ((2.0 * metrics.lfPower / (metrics.lfPower + metrics.hfPower)) - 1.0) * 100.0))
                        : 100.0;

                float phim = endContourPhase;
                String snapshotBreathRatio = resolveSnapshotBreathRatio(isPostiTraceActive);

                SessionSnapshot snapshot = new SessionSnapshot(
                        sliceTimestampMs,
                        metrics,
                        currentModulationSec,
                        isPostiTraceActive,
                        false, // isMacroDump = false (микро-срез)
                        withoutModulationMode,
                        sliceCounter,
                        dumpCounter,
                        activeBlockNum,
                        phim,
                        snapshotBreathRatio,
                        trendDelta,
                        currentDeviation,
                        currentCycleEma
                );
                synchronized (snapshotBuffer) {
                    snapshotBuffer.add(snapshot);
                }

                if (DEBUG) {
                    Log.d(TAG, String.format(Locale.US,
                            "[CYCLE_SLICE] #%d (Dump #%d, PSTI=%b, modEnabled=%b) | N_fact=%.3f / N_exp=%.3f | IA=%.1f%% | CTp=%.4f | CTd=%.4f | EMA=%.4f | RtQlSeg=%d",
                            sliceCounter, dumpCounter, isPostiTraceActive, modulationEnabled, nFact, nExp, cycleIaPct, trendDelta, currentDeviation, currentCycleEma, getCurrentSegmentRtQlTransitions()));
                }

                if (callback != null) {
                    callback.onMicroSliceCalculated(sliceCounter, dumpCounter, isPostiTraceActive, metrics);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public List<Integer> getSessionRrData() {
        return sessionManager.getRawSessionData();
    }

    public List<Integer> getFilteredSessionRrData() {
        return sessionManager.getFilteredSessionData();
    }

    public boolean isRecording() {
        return isRecording;
    }

    public List<SessionSnapshot> flushSnapshotBuffer() {
        synchronized (snapshotBuffer) {
            List<SessionSnapshot> snapshotCopy = new ArrayList<>(snapshotBuffer);
            snapshotBuffer.clear();
            return snapshotCopy;
        }
    }

    public void addSnapshot(SessionSnapshot snapshot) {
        synchronized (snapshotBuffer) {
            snapshotBuffer.add(snapshot);
        }
    }

    @Override
    public void onDestroy() {
        isRecording = false;
        calibrationCompleted = false;
        isPostiTraceActive = false;
        withoutModulationMode = false;
        suppressStalePhaseCorrection = false;
        udpBroadcastEnabled.set(false);
        stopUdpBroadcastScheduler();
        stopUdpDiscoveryListener();
        stopAudioAndClock();
        releaseWakeLockSafe();
        super.onDestroy();
    }
}
