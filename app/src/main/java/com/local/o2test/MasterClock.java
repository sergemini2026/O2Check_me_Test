package com.local.o2test;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.animation.LinearInterpolator;

public class MasterClock {
    private static final long DEFAULT_DURATION_MS = 12000L;
    private static final long MIN_DURATION_MS = 6000L;
    private static final long MAX_DURATION_MS = 18000L;
    private static final long MAX_DURATION_STEP_MS = 250L;
    private static final float MIN_PHASE_LEAD_OFFSET = -0.45f;
    private static final float MAX_PHASE_LEAD_OFFSET = 0.45f;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ValueAnimator clockAnimator;
    private volatile boolean isRunning = false;
    private volatile MasterClockListener listener;
    private volatile float currentPhaseValue = 0f;
    private volatile long lastTickElapsedMs = 0L;
    private volatile long lastAnchorElapsedMs = 0L;
    private volatile float lastAnchorPhase = 0.0f;

    // Коэффициент упреждения фазы при автокоррекции (по умолчанию +30% цикла)
    private volatile float phaseLeadOffset = 0.30f;

    // Базовая длительность цикла в мс (динамическая, от 6000 до 18000 мс; по умолчанию 12000 мс / 0.0833 Гц)
    private volatile long baseDurationMs = DEFAULT_DURATION_MS;
    private volatile long targetDurationMs = DEFAULT_DURATION_MS;

    // Временная скорректированная длительность цикла при автокоррекции фазы (0L — коррекция не активна)
    private volatile long phaseCorrectionDurationMs = 0L;

    // Флаг защиты обработчика обновления аниматора от повторного входа
    private volatile boolean isUpdatingAnimation = false;

    public interface MasterClockListener {
        void onTick(float phase);
    }

    public MasterClock(MasterClockListener listener) {
        this.listener = listener;
    }

    /**
     * Нормализация произвольной фазы в диапазон [0.0f, 1.0f).
     */
    private static float normalizePhase01(float rawPhase) {
        if (Float.isNaN(rawPhase) || Float.isInfinite(rawPhase)) {
            return 0.0f;
        }
        float p = rawPhase % 1.0f;
        if (p < 0.0f) {
            p += 1.0f;
        }
        return p % 1.0f;
    }

    /**
     * Шаг Б.1 / Б.2: единый маппинг сырой фазы [0.0..1.0) в фазу [0.0..1.0)
     * для соотношений вдох/выдох ("1/1" — 50/50, "1/2" — 1/3 вдох, 2/3 выдох).
     */
    public static float mapPhaseForRatio(float rawPhase, String breathRatio) {
        float p = normalizePhase01(rawPhase);
        if ("1/2".equals(breathRatio)) {
            float inhaleSplit = 1.0f / 3.0f;
            if (p < inhaleSplit) {
                return 0.5f * (p / inhaleSplit);
            } else {
                return 0.5f + 0.5f * ((p - inhaleSplit) / (1.0f - inhaleSplit));
            }
        }
        return p;
    }

    private long getActiveDurationClampedLocked() {
        long active = (phaseCorrectionDurationMs > 0L) ? phaseCorrectionDurationMs : baseDurationMs;
        if (active <= 0L) {
            active = DEFAULT_DURATION_MS;
        }
        return Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, active));
    }

    private void updateAnchorLocked(float phase, long nowMs) {
        float norm = normalizePhase01(phase);
        currentPhaseValue = norm;
        lastAnchorPhase = norm;
        lastAnchorElapsedMs = nowMs;
    }

    private float computeAndSyncPhaseLocked(long nowMs) {
        float basePhase = normalizePhase01(currentPhaseValue);
        if (!isRunning) {
            currentPhaseValue = basePhase;
            return basePhase;
        }
        long anchorMs = lastAnchorElapsedMs;
        if (anchorMs > 0L && nowMs > anchorMs) {
            long deltaMs = nowMs - anchorMs;
            long activeDuration = getActiveDurationClampedLocked();
            float deltaPhase = (float) ((double) deltaMs / (double) activeDuration);
            float advancedPhase = normalizePhase01(lastAnchorPhase + deltaPhase);
            currentPhaseValue = advancedPhase;
            return advancedPhase;
        }
        currentPhaseValue = basePhase;
        return basePhase;
    }

    public void setPhaseLeadOffset(float offset) {
        if (Float.isNaN(offset) || Float.isInfinite(offset)) {
            return;
        }
        this.phaseLeadOffset = Math.max(MIN_PHASE_LEAD_OFFSET, Math.min(MAX_PHASE_LEAD_OFFSET, offset));
    }

    public float getPhaseLeadOffset() {
        return phaseLeadOffset;
    }

    public void setBaseDurationMs(long durationMs) {
        long clamped = Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, durationMs));
        long nowMs = SystemClock.elapsedRealtime();
        float syncedPhase = computeAndSyncPhaseLocked(nowMs);
        this.targetDurationMs = clamped;

        // Сбрасываем активную коррекцию длительности, чтобы новый период цикла (например 18000 мс при 1/2)
        // не накладывался на старый тайминг и не зависал в переходном шаге.
        this.phaseCorrectionDurationMs = 0L;
        this.baseDurationMs = clamped;
        updateAnchorLocked(syncedPhase, nowMs);

        if (isRunning) {
            Runnable restartAnimatorTask = () -> {
                if (!isRunning) return;
                long restartNowMs = SystemClock.elapsedRealtime();
                // Пересчитываем фазу к моменту выполнения задачи в UI-потоке, чтобы не потерять доли цикла
                float livePhase = computeAndSyncPhaseLocked(restartNowMs);
                createAndStartAnimator(livePhase, this.baseDurationMs);
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                restartAnimatorTask.run();
            } else {
                mainHandler.post(restartAnimatorTask);
            }
        }
    }

    public long getBaseDurationMs() {
        return baseDurationMs;
    }

    public float getCurrentPhaseValue() {
        long nowMs = SystemClock.elapsedRealtime();
        return computeAndSyncPhaseLocked(nowMs);
    }

    public void start(float initialPhase) {
        if (isRunning) return;
        isRunning = true;
        phaseCorrectionDurationMs = 0L;
        isUpdatingAnimation = false;
        long nowMs = SystemClock.elapsedRealtime();
        lastTickElapsedMs = nowMs;

        final float normalizedPhase = normalizePhase01(initialPhase);
        updateAnchorLocked(normalizedPhase, nowMs);

        long startDuration = Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, targetDurationMs));
        this.baseDurationMs = startDuration;

        Runnable startTask = () -> {
            if (!isRunning) return;
            createAndStartAnimator(normalizedPhase, startDuration);
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            startTask.run();
        } else {
            mainHandler.post(startTask);
        }
    }

    /**
     * Проверяет, что при isRunning == true аниматор действительно работает и выдаёт тики.
     * Если аниматор отсутствует, остановлен или тики прекратились после отключения/включения экрана —
     * вычисляет актуальную фазу по монотонно идущему SystemClock.elapsedRealtime() и
     * мягко пересоздаёт аниматор с актуальной фазой и длительностью.
     */
    public void resumeIfStalled() {
        if (!isRunning) {
            return;
        }
        Runnable checkTask = () -> {
            if (!isRunning) {
                return;
            }
            long nowMs = SystemClock.elapsedRealtime();
            float realPhaseNow = computeAndSyncPhaseLocked(nowMs);
            long lastMs = lastTickElapsedMs;
            long staleThresholdMs = Math.max(250L, baseDurationMs / 12L);
            boolean animatorMissingOrStopped = (clockAnimator == null)
                    || (!clockAnimator.isStarted() && !clockAnimator.isRunning());
            boolean ticksStalled = (lastMs > 0L) && ((nowMs - lastMs) > staleThresholdMs);

            if (animatorMissingOrStopped || ticksStalled) {
                updateAnchorLocked(realPhaseNow, nowMs);
                long resumeDuration = (phaseCorrectionDurationMs > 0L)
                        ? phaseCorrectionDurationMs
                        : baseDurationMs;
                createAndStartAnimator(realPhaseNow, resumeDuration);
            }
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            checkTask.run();
        } else {
            mainHandler.post(checkTask);
        }
    }

    private static long stepDurationSmoothly(long currentMs, long desiredMs) {
        long clampedDesired = Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, desiredMs));
        long diff = clampedDesired - currentMs;
        if (diff == 0L) {
            return currentMs;
        }
        long step = (long) (Math.signum(diff) * Math.min(Math.abs(diff), MAX_DURATION_STEP_MS));
        return Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, currentMs + step));
    }

    private void createAndStartAnimator(float startPhase, long durationMs) {
        if (!isRunning) return;

        if (clockAnimator != null) {
            clockAnimator.cancel();
            clockAnimator = null;
        }

        long nowStartMs = SystemClock.elapsedRealtime();
        final float safeStart = normalizePhase01(startPhase);
        final long safeDuration = Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, durationMs));
        updateAnchorLocked(safeStart, nowStartMs);
        lastTickElapsedMs = nowStartMs;

        ValueAnimator animator = ValueAnimator.ofFloat(safeStart, safeStart + 1.0f);
        animator.setDuration(safeDuration);
        animator.setInterpolator(new LinearInterpolator());
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.addUpdateListener(animation -> {
            if (!isRunning || clockAnimator != animation || isUpdatingAnimation) return;
            isUpdatingAnimation = true;
            try {
                Object animVal = animation.getAnimatedValue();
                if (!(animVal instanceof Float)) return;

                long tickNowMs = SystemClock.elapsedRealtime();
                lastTickElapsedMs = tickNowMs;
                float val = (float) animVal;
                float phase = normalizePhase01(val);
                updateAnchorLocked(phase, tickNowMs);

                long currentBase = baseDurationMs;
                long correctionDur = phaseCorrectionDurationMs;
                boolean atCycleBoundary = (phase < 0.05f || phase > 0.95f);

                if (correctionDur > 0L) {
                    if (animation.getDuration() != correctionDur) {
                        animation.setDuration(correctionDur);
                    }
                    // На границе цикла возвращаем базовую длительность активного периода без ступенчатого сдвига
                    if (atCycleBoundary) {
                        phaseCorrectionDurationMs = 0L;
                        if (animation.getDuration() != currentBase) {
                            animation.setDuration(currentBase);
                        }
                    }
                } else if (animation.getDuration() != currentBase) {
                    // Гарантируем соответствие длительности аниматора актуальному baseDurationMs
                    animation.setDuration(currentBase);
                }

                MasterClockListener activeListener = listener;
                if (activeListener != null && isRunning) {
                    activeListener.onTick(phase);
                }
            } finally {
                isUpdatingAnimation = false;
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (isRunning && clockAnimator == animation) {
                    long endNowMs = SystemClock.elapsedRealtime();
                    float syncedPhase = computeAndSyncPhaseLocked(endNowMs);
                    createAndStartAnimator(syncedPhase, baseDurationMs);
                }
            }
        });

        clockAnimator = animator;
        animator.start();
    }

    /**
     * Сверхмягкая фазовая автокоррекция с учетом упреждения фазы без пересоздания аниматора.
     */
    public void adjustPhase(float targetPhase) {
        if (!isRunning) return;

        long nowMs = SystemClock.elapsedRealtime();
        float currentPhaseNow = computeAndSyncPhaseLocked(nowMs);
        updateAnchorLocked(currentPhaseNow, nowMs);

        final float lead = phaseLeadOffset;
        float normTarget = normalizePhase01(targetPhase + lead);

        float diff = normTarget - currentPhaseNow;
        if (diff > 0.5f) diff -= 1.0f;
        if (diff < -0.5f) diff += 1.0f;

        if (Math.abs(diff) < 0.02f) return;

        long currentBase = baseDurationMs;
        long adjustedDuration = (long) (currentBase * (1.0f - (diff * 0.4f)));

        long minLimit = Math.max(MIN_DURATION_MS, (long) (currentBase * 0.85f));
        long maxLimit = Math.min(MAX_DURATION_MS, (long) (currentBase * 1.15f));
        if (adjustedDuration < minLimit) adjustedDuration = minLimit;
        if (adjustedDuration > maxLimit) adjustedDuration = maxLimit;

        phaseCorrectionDurationMs = adjustedDuration;

        final long finalAdjustedDuration = adjustedDuration;
        Runnable applyDurationTask = () -> {
            if (isRunning && clockAnimator != null && clockAnimator.isRunning()) {
                clockAnimator.setDuration(finalAdjustedDuration);
            }
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyDurationTask.run();
        } else {
            mainHandler.post(applyDurationTask);
        }
    }

    public void stop() {
        isRunning = false;
        lastTickElapsedMs = 0L;
        lastAnchorElapsedMs = 0L;
        lastAnchorPhase = 0.0f;
        phaseCorrectionDurationMs = 0L;
        isUpdatingAnimation = false;
        mainHandler.removeCallbacksAndMessages(null);

        Runnable stopTask = () -> {
            if (clockAnimator != null) {
                clockAnimator.cancel();
                clockAnimator = null;
            }
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopTask.run();
        } else {
            mainHandler.post(stopTask);
        }
    }

    public boolean isRunning() {
        return isRunning;
    }
}
