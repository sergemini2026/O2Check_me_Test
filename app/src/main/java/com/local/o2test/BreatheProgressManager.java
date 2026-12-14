package com.local.o2test;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

public class BreatheProgressManager {
    private BreatheAnimationView pacerView;

    private volatile boolean isActive = false;
    private volatile float currentDegrees = 360.0f;
    private volatile long lastFrameTime = 0L;

    // Ровно 5 минут в секундах для каждого цикла (дамп или PSTI)
    private static final float DURATION_CYCLE_SEC = 5.0f * 60.0f;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable animationRunnable;

    public BreatheProgressManager(BreatheAnimationView pacerView) {
        this.pacerView = pacerView;
        reset();
    }

    public void setModulationPeriod(float periodSec) {
        // Не используется
    }

    private void removeCallbacksSafe() {
        if (animationRunnable != null) {
            handler.removeCallbacks(animationRunnable);
        }
    }

    private void applyProgressToView() {
        if (pacerView != null) {
            float progress = Math.max(0.0f, Math.min(1.0f, currentDegrees / 360.0f));
            pacerView.setProgress(progress);
        }
    }

    public void reset() {
        isActive = false;
        removeCallbacksSafe();
        lastFrameTime = 0L;
        currentDegrees = 360.0f;
        applyProgressToView();
    }

    /**
     * Запуск прогресс-бара по нажатию кнопки «Монитор»
     */
    public void start() {
        isActive = true;
        currentDegrees = 360.0f;
        lastFrameTime = SystemClock.elapsedRealtime();
        applyProgressToView();
        startLoop();
    }

    /**
     * Перезапуск/синхронизация цикла при завершении дампа или старте PSTI
     */
    public void restart() {
        isActive = true;
        currentDegrees = 360.0f;
        lastFrameTime = SystemClock.elapsedRealtime();
        applyProgressToView();
        startLoop();
    }

    public void stop() {
        isActive = false;
        removeCallbacksSafe();
        lastFrameTime = 0L;
        reset();
    }

    public void startPostiStack() {
        // Синхронизируем прогресс-бар при начале замера PSTI
        restart();
    }

    public void finishPostiStack() {
        // Синхронизируем прогресс-бар при возврате к тренировке
        restart();
    }

    /**
     * Перепривязка к новому экземпляру BreatheAnimationView при перестройке UI
     * без сброса текущего прогресса и угла.
     */
    public void attachView(BreatheAnimationView newPacerView) {
        this.pacerView = newPacerView;
        applyProgressToView();
    }

    /**
     * Восстановление текущего угла прогресса (0..360°) без запуска цикла анимации.
     */
    public void restoreDegrees(float degrees) {
        currentDegrees = Math.max(0.0f, Math.min(360.0f, degrees));
        lastFrameTime = SystemClock.elapsedRealtime();
        applyProgressToView();
    }

    /**
     * Синхронизация угла прогресс-бара по прошедшему времени текущего 5-минутного цикла (в секундах).
     */
    public void syncWithElapsedSec(float elapsedSec) {
        float speedDegPerSec = 360.0f / DURATION_CYCLE_SEC;
        float clampedElapsed = Math.max(0.0f, elapsedSec);
        float nextDegrees = 360.0f - (speedDegPerSec * clampedElapsed);
        lastFrameTime = SystemClock.elapsedRealtime();

        if (nextDegrees <= 0.0f) {
            currentDegrees = 0.0f;
            isActive = false;
            applyProgressToView();
            return;
        }

        currentDegrees = nextDegrees;
        applyProgressToView();
    }

    /**
     * Продолжение работы прогресс-бара с текущего угла currentDegrees без сброса на 360°.
     */
    public void resume() {
        if (currentDegrees <= 0.0f) {
            currentDegrees = 360.0f;
        }
        isActive = true;
        lastFrameTime = SystemClock.elapsedRealtime();
        applyProgressToView();
        startLoop();
    }

    public float getCurrentDegrees() {
        return currentDegrees;
    }

    private void startLoop() {
        removeCallbacksSafe();
        animationRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isActive) return;

                long now = SystemClock.elapsedRealtime();
                float dt;
                if (lastFrameTime <= 0L) {
                    lastFrameTime = now;
                    dt = 0.0f;
                } else {
                    dt = (now - lastFrameTime) / 1000.0f;
                    lastFrameTime = now;
                }

                if (dt < 0.0f) {
                    dt = 0.0f;
                }
                // При длительной паузе / выходе из сна ограничиваем dt длительностью цикла,
                // чтобы прогресс соответствовал реальному ходу времени сессии
                if (dt > DURATION_CYCLE_SEC) {
                    dt = DURATION_CYCLE_SEC;
                }

                // Угловая скорость для 5 минут (360 градусов / 300 секунд = 1.2 град/сек)
                float speedDegPerSec = 360.0f / DURATION_CYCLE_SEC;

                currentDegrees -= speedDegPerSec * dt;

                if (currentDegrees <= 0.0f) {
                    currentDegrees = 0.0f;
                    isActive = false; // Дошли до конца и остановились, ожидая внешнего restart() по завершению дампа
                    applyProgressToView();
                    return; // Прекращаем дальнейший пост задержек до нового старта
                }

                applyProgressToView();

                if (isActive) {
                    handler.postDelayed(this, 30);
                }
            }
        };
        handler.post(animationRunnable);
    }
}
