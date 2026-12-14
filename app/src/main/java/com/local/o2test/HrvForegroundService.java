package com.local.o2test;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import androidx.core.app.NotificationCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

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

    private final IBinder binder = new LocalBinder();
    private PowerManager.WakeLock wakeLock;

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

    private volatile double currentTrendDelta = 0.0;
    private volatile double currentCycleEma = 0.0;
    private volatile double previousCycleDeviation = 0.0;
    private boolean hasPreviousCycleDeviation = false;
    private final List<Double> currentMacroDumpEmaList = Collections.synchronizedList(new ArrayList<>());
    private final List<Double> sessionEmaSeries = Collections.synchronizedList(new ArrayList<>());

    // --- МАКРО-СЛОЙ И СЧЕТЧИКИ ИНДЕКСОВ ---
    private static final int TARGET_MACRO_RR_COUNT = 300;
    private final List<Integer> macroRrBuffer = Collections.synchronizedList(new ArrayList<>());
    private final List<Integer> macroHrWindow = Collections.synchronizedList(new ArrayList<>());

    private int trainingTargetX = 1;
    private volatile int sliceCounter = 0;
    private volatile int dumpCounter = 1;
    private volatile int currentBlockNumber = 0;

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

        PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (powerManager != null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "O2Test::HrvWakeLock");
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
    }

    private void stopForegroundServiceInternal() {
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

    public void setPresetPattern(int targetX) {
        this.trainingTargetX = Math.max(1, targetX);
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
            resumePhase = normalizePhase01(latestCyclePhase);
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
            stopAudioAndClock();
        } else if (isRecording && !isPostiTraceActive) {
            restartAudioAndClockFromCurrentState();
        }
    }

    // Возвращает актуальный признак режима без модуляции в сервисе
    public boolean isWithoutModulationMode() {
        return withoutModulationMode;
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
        // Устаревшая блокировка смены периода на dumpCounter == 1 (от удалённого теста частоты Майера) удалена:
        // период применяется сразу в допустимых границах [MIN_MODULATION_PERIOD_MS .. MAX_MODULATION_PERIOD_MS].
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

        synchronized (contourLock) {
            lastMicroContourPhase = safeInitialPhase;
            latestCyclePhase = safeInitialPhase;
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
        // Сохраняем нормализованную фазу в latestCyclePhase для консистентности макро-дампа
        float normalized = targetPhase % 1.0f;
        if (normalized < 0f) {
            normalized += 1.0f;
        }
        float currentPhaseNow;
        synchronized (contourLock) {
            currentPhaseNow = normalizePhase01(latestCyclePhase);
            latestCyclePhase = normalized;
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

        // Перед остановкой сохраняем текущую фазу активного генератора, чтобы при пробуждении
        // старт шёл с реальной точки остановки, а не с устаревшего буфера
        if (clock != null) {
            float lastLivePhase = normalizePhase01(clock.getCurrentPhaseValue());
            synchronized (contourLock) {
                latestCyclePhase = lastLivePhase;
                lastMicroContourPhase = lastLivePhase;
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
        MasterClock clock = serviceMasterClock;
        if (clock != null && clock.isRunning()) {
            return normalizePhase01(clock.getCurrentPhaseValue());
        }
        synchronized (contourLock) {
            return normalizePhase01(latestCyclePhase);
        }
    }

    private void updateContourPhaseTracking(float phase) {
        float norm = normalizePhase01(phase);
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
            hasMicroContourBaseline = true;
        }
    }

    private void resetCycleMetricsState() {
        long now = System.currentTimeMillis();
        float startPhase = getServiceContourPhase();
        synchronized (contourLock) {
            lastMicroSliceTimestampMs = now;
            lastMicroContourPhase = startPhase;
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
        currentBlockNumber = 0;
        withoutModulationMode = false;
        suppressStalePhaseCorrection = false;
        currentBreathRatio = "1/1";
        synchronized (contourLock) {
            latestCyclePhase = 0.0f;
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
        isRecording = false;
        isPostiTraceActive = false;
        postiCompletionTriggered = false;
        withoutModulationMode = false;
        suppressStalePhaseCorrection = false;
        currentBreathRatio = "1/1";
        stopAudioAndClock();

        synchronized (contourLock) {
            contourActive = false;
            contourCompletedFullCycles = 0;
            contourTotalFullCycles = 0;
            lastMicroSliceTotalCycles = 0;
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

                if (!wasPstiPhase) {
                    currentBlockNumber++;
                }

                int completedBlockNumber = currentBlockNumber;
                boolean isTrainingCycleComplete = (!wasPstiPhase && currentBlockNumber >= trainingTargetX);
                boolean snapshotWithoutModulation = withoutModulationMode;
                String snapshotBreathRatio = resolveSnapshotBreathRatio(wasPstiPhase);

                float macroPhase = getServiceContourPhase();
                float currentModulationSec = currentModulationPeriodMs / 1000.0f;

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

                // Автономное переключение фаз внутри сервиса ДО вызова колбэка
                if (wasPstiPhase) {
                    stopPostiRecording();
                    if (DEBUG) {
                        Log.d(TAG, String.format(Locale.US, "[PSTI] Завершён макро-дамп теста PSTI (Dump #%d) | Финальный LF/HF дампа: %.4f",
                                dumpCounter, metrics.lfHfRatio));
                    }
                } else if (isTrainingCycleComplete) {
                    currentBlockNumber = 0;
                    startPostiRecording();
                }

                if (DEBUG) {
                    Log.d(TAG, String.format(Locale.US, "[HRV_SERVICE] [МАКРО-ДАМП] Сформирован дамп (Dump #%d, PSTI phase: %b) | Без модуляции: %b | Блок %d/%d | RMSSD: %.1f ms | LF/HF: %.2f | Фаза (цикл): %.2f | Ratio: %s | MacroAvgEMA: %.4f",
                            dumpCounter, wasPstiPhase, snapshotWithoutModulation, completedBlockNumber, trainingTargetX, metrics.rmssd, metrics.lfHfRatio, macroPhase, snapshotBreathRatio, macroAvgEma));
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
                suppressStalePhaseCorrection = false;
            }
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
                boolean isContourReady;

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

                    MasterClock clock = serviceMasterClock;
                    isContourReady = contourActive && (clock != null && clock.isRunning());
                }

                double nExp = 0.0;
                double nFact = 0.0;
                double cycleIaPct = 0.0;
                double currentDeviation = 0.0;
                double trendDelta = 0.0;

                if (!isPostiTraceActive && isContourReady) {
                    nExp = HrvCalculator.calculateExpectedCycles(windowDurationMs, currentModulationPeriodMs);
                    nFact = HrvCalculator.calculateFactCyclesFromPhase(startContourPhase, endContourPhase, fullCyclesInSlice);
                    cycleIaPct = HrvCalculator.calculateCycleAttractorIndexPercent(nFact, nExp);
                    currentDeviation = HrvCalculator.calculateCycleDeviation(nFact, nExp);
                    trendDelta = hasPreviousCycleDeviation ? (currentDeviation - previousCycleDeviation) : 0.0;

                    currentTrendDelta = trendDelta;
                    previousCycleDeviation = currentDeviation;
                    hasPreviousCycleDeviation = true;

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
                    cycleIaPct = 0.0;
                    currentTrendDelta = 0.0;
                    previousCycleDeviation = 0.0;
                    hasPreviousCycleDeviation = false;
                    if (isPostiTraceActive) {
                        currentCycleEma = 0.0;
                    }
                }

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
                            "[CYCLE_SLICE] #%d (Dump #%d, PSTI=%b, contourReady=%b) | N_fact=%.3f / N_exp=%.3f | IA=%.1f%% | CTp=%.4f | CTd=%.4f | EMA=%.4f",
                            sliceCounter, dumpCounter, isPostiTraceActive, isContourReady, nFact, nExp, cycleIaPct, trendDelta, currentDeviation, currentCycleEma));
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
        isPostiTraceActive = false;
        withoutModulationMode = false;
        suppressStalePhaseCorrection = false;
        stopAudioAndClock();
        releaseWakeLockSafe();
        super.onDestroy();
    }
}
