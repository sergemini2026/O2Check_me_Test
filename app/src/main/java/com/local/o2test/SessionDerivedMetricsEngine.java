package com.local.o2test;

import com.local.o2test.db.entity.HrvSnapshotEntity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Единый фасад производных метрик сессии (IA, RtQl, nRtQl, RtRt, PSTI).
 *
 * Правила и инварианты:
 * - Не изменяет формулу нормировки TP, алгоритм FFT, парсер байтов и интерполяцию.
 * - Не применяет инверсию (100 - value) к RtRt: используется прямая шкала [0.0..100.0] и формат %.2f.
 * - Полярность для nRtQl определяется через resolveCtPolarity (округление CTp/CTd до 2 знаков)
 *   с исключением фазы PSTI, макро-дампов и режима withoutModulation.
 * - Отдаёт наружу неизменяемые потокобезопасные снимки DerivedMetricsSnapshot для UI, UDP, БД и PDF.
 */
public final class SessionDerivedMetricsEngine {

    private static final double DEFAULT_RTQL_MAX_PER_DUMP = 5.0;

    /**
     * Неизменяемый потокобезопасный снимок производных метрик сессии.
     */
    public static final class DerivedMetricsSnapshot {
        public final double currentIaPct;
        public final double cycleIaPct;
        public final double currentRtQl;
        public final int currentNRtQl;
        public final int segmentRtQlTransitions;
        public final int sessionTotalRtQlTransitions;
        public final int trainingMacroDumpCount;
        public final int currentTrainingMicroSliceCount;
        public final double finalizedTrainingDumps;
        public final boolean sessionRtQlFinalized;
        public final double currentRtRt;
        public final double currentAvgEma;
        public final int emaSampleCount;
        public final double lastPstiScore;
        public final double avgPstiScore;
        public final double lastPstiLfHfRatio;
        public final double lastLfHfRatio;
        public final double baselineLfHf;
        public final int cleanTrainingWindowsCount;
        public final int cleanTestWindowsCount;
        public final boolean pstiPhaseActive;
        public final boolean withoutModulationActive;
        public final boolean calibrationCompleted;

        public DerivedMetricsSnapshot(
                double currentIaPct,
                double cycleIaPct,
                double currentRtQl,
                int currentNRtQl,
                int segmentRtQlTransitions,
                int sessionTotalRtQlTransitions,
                int trainingMacroDumpCount,
                int currentTrainingMicroSliceCount,
                double finalizedTrainingDumps,
                boolean sessionRtQlFinalized,
                double currentRtRt,
                double currentAvgEma,
                int emaSampleCount,
                double lastPstiScore,
                double avgPstiScore,
                double lastPstiLfHfRatio,
                double lastLfHfRatio,
                double baselineLfHf,
                int cleanTrainingWindowsCount,
                int cleanTestWindowsCount,
                boolean pstiPhaseActive,
                boolean withoutModulationActive,
                boolean calibrationCompleted
        ) {
            this.currentIaPct = currentIaPct;
            this.cycleIaPct = cycleIaPct;
            this.currentRtQl = currentRtQl;
            this.currentNRtQl = currentNRtQl;
            this.segmentRtQlTransitions = segmentRtQlTransitions;
            this.sessionTotalRtQlTransitions = sessionTotalRtQlTransitions;
            this.trainingMacroDumpCount = trainingMacroDumpCount;
            this.currentTrainingMicroSliceCount = currentTrainingMicroSliceCount;
            this.finalizedTrainingDumps = finalizedTrainingDumps;
            this.sessionRtQlFinalized = sessionRtQlFinalized;
            this.currentRtRt = currentRtRt;
            this.currentAvgEma = currentAvgEma;
            this.emaSampleCount = emaSampleCount;
            this.lastPstiScore = lastPstiScore;
            this.avgPstiScore = avgPstiScore;
            this.lastPstiLfHfRatio = lastPstiLfHfRatio;
            this.lastLfHfRatio = lastLfHfRatio;
            this.baselineLfHf = baselineLfHf;
            this.cleanTrainingWindowsCount = cleanTrainingWindowsCount;
            this.cleanTestWindowsCount = cleanTestWindowsCount;
            this.pstiPhaseActive = pstiPhaseActive;
            this.withoutModulationActive = withoutModulationActive;
            this.calibrationCompleted = calibrationCompleted;
        }
    }

    /**
     * Итоговый срез для экспорта в БД/отчёт и сверки с контрольным расчётом по снимкам.
     */
    public static final class ReportExportMetrics {
        public final double finalRtRt;
        public final double finalAvgEma;
        public final double engineRtQl;
        public final int engineNRtQl;
        public final int snapshotNRtQl;
        public final double snapshotRtQl;
        public final List<Double> emaSeries;

        public ReportExportMetrics(
                double finalRtRt,
                double finalAvgEma,
                double engineRtQl,
                int engineNRtQl,
                int snapshotNRtQl,
                double snapshotRtQl,
                List<Double> emaSeries
        ) {
            this.finalRtRt = finalRtRt;
            this.finalAvgEma = finalAvgEma;
            this.engineRtQl = engineRtQl;
            this.engineNRtQl = engineNRtQl;
            this.snapshotNRtQl = snapshotNRtQl;
            this.snapshotRtQl = snapshotRtQl;
            this.emaSeries = emaSeries != null ? emaSeries : Collections.emptyList();
        }
    }

    private final Object lock = new Object();

    // IA (индекс аттрактора)
    private double currentIaPct = Double.NaN;
    private double cycleIaPct = 0.0;
    private double lastLfHfRatio = Double.NaN;
    private double baselineLfHf = 0.0;

    // RtQl и nRtQl (качество удержания и число переходов полярности)
    private int rtQlPrevSign = 0;
    private int rtQlCurrentRunLen = 0;
    private int rtQlSegmentTransitions = 0;
    private int rtQlSessionTotalTransitions = 0;
    private int currentNRtQl = 0;
    private int trainingMacroDumpCount = 0;
    private int currentTrainingMicroSliceCount = 0;
    private double finalizedTrainingDumps = 0.0;
    private boolean sessionRtQlFinalized = false;

    // RtRt (ошибка удержания, прямая шкала 0..100, без инверсии)
    private final List<Double> sessionEmaSeries = new ArrayList<>();
    private double currentCycleEma = 0.0;

    // PSTI (след когерентности)
    private final List<Double> cleanTrainingLfHfList = new ArrayList<>();
    private final List<Double> cleanTestLfHfList = new ArrayList<>();
    private final List<Double> pstiDumpScoresList = new ArrayList<>();
    private double lastPstiScore = 0.0;
    private double lastPstiLfHfRatio = 0.0;

    // Состояние фаз сессии
    private boolean pstiPhaseActive = false;
    private boolean withoutModulationActive = false;
    private boolean calibrationCompleted = false;

    public void resetSession() {
        synchronized (lock) {
            currentIaPct = Double.NaN;
            cycleIaPct = 0.0;
            lastLfHfRatio = Double.NaN;
            baselineLfHf = 0.0;

            rtQlPrevSign = 0;
            rtQlCurrentRunLen = 0;
            rtQlSegmentTransitions = 0;
            rtQlSessionTotalTransitions = 0;
            currentNRtQl = 0;
            trainingMacroDumpCount = 0;
            currentTrainingMicroSliceCount = 0;
            finalizedTrainingDumps = 0.0;
            sessionRtQlFinalized = false;

            sessionEmaSeries.clear();
            currentCycleEma = 0.0;

            cleanTrainingLfHfList.clear();
            cleanTestLfHfList.clear();
            pstiDumpScoresList.clear();
            lastPstiScore = 0.0;
            lastPstiLfHfRatio = 0.0;

            pstiPhaseActive = false;
            withoutModulationActive = false;
            calibrationCompleted = false;
        }
    }

    public void onCalibrationCompleted(double baselineLfHfValue) {
        synchronized (lock) {
            this.calibrationCompleted = true;
            if (!Double.isNaN(baselineLfHfValue) && !Double.isInfinite(baselineLfHfValue) && baselineLfHfValue > 0.0) {
                this.baselineLfHf = baselineLfHfValue;
                this.lastLfHfRatio = baselineLfHfValue;
            }
        }
    }

    public void onPstiPhaseStarted() {
        synchronized (lock) {
            closeRtQlRunLocked();
            rtQlSessionTotalTransitions += rtQlSegmentTransitions;
            rtQlSegmentTransitions = 0;
            currentTrainingMicroSliceCount = 0;

            withoutModulationActive = false;
            pstiPhaseActive = true;
            cleanTestLfHfList.clear();
        }
    }

    public void onPstiPhaseCompleted() {
        synchronized (lock) {
            pstiPhaseActive = false;
            cleanTestLfHfList.clear();
        }
    }

    public void onWithoutModulationChanged(boolean active) {
        synchronized (lock) {
            this.withoutModulationActive = active;
            if (active) {
                closeRtQlRunLocked();
                currentTrainingMicroSliceCount = 0;
            }
        }
    }

    public void finalizeSession() {
        synchronized (lock) {
            closeRtQlRunLocked();
            rtQlSessionTotalTransitions += rtQlSegmentTransitions;
            rtQlSegmentTransitions = 0;

            int tailSlices = (currentTrainingMicroSliceCount >= 2)
                    ? Math.min(currentTrainingMicroSliceCount, 5)
                    : 0;
            finalizedTrainingDumps = trainingMacroDumpCount + (tailSlices / 6.0);
            sessionRtQlFinalized = true;
            currentTrainingMicroSliceCount = 0;

            rtQlPrevSign = 0;
            rtQlCurrentRunLen = 0;
            rtQlSegmentTransitions = 0;

            pstiPhaseActive = false;
            withoutModulationActive = false;
            calibrationCompleted = false;

            cleanTrainingLfHfList.clear();
            cleanTestLfHfList.clear();
        }
    }

    public void onCleanPstiWindowEvaluated(boolean pstiPhase, double lfHfRatio) {
        if (Double.isNaN(lfHfRatio) || Double.isInfinite(lfHfRatio) || lfHfRatio <= 0.0) {
            return;
        }
        synchronized (lock) {
            if (pstiPhase) {
                cleanTestLfHfList.add(lfHfRatio);
            } else {
                cleanTrainingLfHfList.add(lfHfRatio);
            }
        }
    }

    public void onMicroSlice(
            boolean pstiPhase,
            boolean withoutModulation,
            boolean modulationEnabled,
            double lfPower,
            double hfPower,
            double lfHfRatio,
            double cycleIaPctValue,
            double trendDelta,
            double currentDeviation,
            double cycleEma
    ) {
        synchronized (lock) {
            this.pstiPhaseActive = pstiPhase;
            this.withoutModulationActive = withoutModulation;

            if (!Double.isNaN(lfHfRatio) && !Double.isInfinite(lfHfRatio)) {
                this.lastLfHfRatio = lfHfRatio;
            }
            this.currentIaPct = computeSpectralIaPct(lfPower, hfPower);

            if (modulationEnabled) {
                if (!pstiPhase && !withoutModulation) {
                    currentTrainingMicroSliceCount = Math.min(5, currentTrainingMicroSliceCount + 1);
                }
                this.cycleIaPct = sanitizeNonNegative(cycleIaPctValue);

                int sign = resolveStrictPolaritySign(trendDelta, currentDeviation);
                if (sign == 0) {
                    closeRtQlRunLocked();
                } else if (rtQlPrevSign == 0) {
                    rtQlPrevSign = sign;
                    rtQlCurrentRunLen = 1;
                } else if (sign == -rtQlPrevSign) {
                    rtQlCurrentRunLen++;
                    rtQlPrevSign = sign;
                } else {
                    closeRtQlRunLocked();
                    rtQlPrevSign = sign;
                    rtQlCurrentRunLen = 1;
                }

                this.currentCycleEma = sanitizeFiniteOrZero(cycleEma);
                if (!Double.isNaN(cycleEma) && !Double.isInfinite(cycleEma)) {
                    sessionEmaSeries.add(cycleEma);
                }
            } else {
                closeRtQlRunLocked();
                this.cycleIaPct = 0.0;
                if (pstiPhase) {
                    this.currentCycleEma = 0.0;
                }
            }
        }
    }

    public void recordSnapshotEma(double emaVal) {
        if (Double.isNaN(emaVal) || Double.isInfinite(emaVal)) {
            return;
        }
        synchronized (lock) {
            sessionEmaSeries.add(emaVal);
            currentCycleEma = emaVal;
        }
    }

    public void onMacroDumpCompleted(
            boolean wasPstiPhase,
            boolean snapshotWithoutModulation,
            double lfPower,
            double hfPower,
            double lfHfRatio,
            List<SessionSnapshot> currentSnapshotsBuffer
    ) {
        synchronized (lock) {
            if (!wasPstiPhase && !snapshotWithoutModulation) {
                trainingMacroDumpCount++;
            }
            currentTrainingMicroSliceCount = 0;

            if (!Double.isNaN(lfHfRatio) && !Double.isInfinite(lfHfRatio)) {
                this.lastLfHfRatio = lfHfRatio;
            }
            this.currentIaPct = computeSpectralIaPct(lfPower, hfPower);

            int computedFromBuffer = countTransitionsFromSessionSnapshots(currentSnapshotsBuffer);
            int totalFromCounters = rtQlSessionTotalTransitions + getCurrentSegmentRtQlTransitionsLocked();
            this.currentNRtQl = Math.max(computedFromBuffer, totalFromCounters);

            if (wasPstiPhase) {
                cleanTrainingLfHfList.clear();
                cleanTestLfHfList.clear();
            }
        }
    }

    public void onPstiDumpEvaluated(double dumpPstiScore, double lfHfRatio) {
        if (Double.isNaN(dumpPstiScore) || Double.isInfinite(dumpPstiScore)) {
            return;
        }
        synchronized (lock) {
            double clampedScore = Math.max(0.0, Math.min(100.0, dumpPstiScore));
            this.lastPstiLfHfRatio = lfHfRatio;
            this.pstiDumpScoresList.add(clampedScore);
            double sum = 0.0;
            for (double v : pstiDumpScoresList) {
                sum += v;
            }
            this.lastPstiScore = pstiDumpScoresList.isEmpty() ? 0.0 : (sum / pstiDumpScoresList.size());
        }
    }

    public void syncNRtQlFromEntitySnapshots(List<HrvSnapshotEntity> snapshots) {
        int count = countTransitionsFromEntitySnapshots(snapshots);
        synchronized (lock) {
            if (count > this.currentNRtQl) {
                this.currentNRtQl = count;
            }
        }
    }

    public DerivedMetricsSnapshot snapshot() {
        synchronized (lock) {
            double avgEma = computeMeanLocked(sessionEmaSeries);
            double rtRt = sessionEmaSeries.isEmpty()
                    ? Double.NaN
                    : toDirectRtRt(HrvCalculator.calculateRetentionRatePct(
                            new ArrayList<>(sessionEmaSeries),
                            HrvCalculator.DEFAULT_RETENTION_THRESHOLD));
            double avgPsti = computeMeanLocked(pstiDumpScoresList);
            double rtQl = computeCurrentRtQlLocked();
            int nRtQl = Math.max(currentNRtQl, rtQlSessionTotalTransitions + getCurrentSegmentRtQlTransitionsLocked());

            return new DerivedMetricsSnapshot(
                    currentIaPct,
                    cycleIaPct,
                    rtQl,
                    nRtQl,
                    rtQlSegmentTransitions,
                    rtQlSessionTotalTransitions,
                    trainingMacroDumpCount,
                    currentTrainingMicroSliceCount,
                    finalizedTrainingDumps,
                    sessionRtQlFinalized,
                    rtRt,
                    avgEma,
                    sessionEmaSeries.size(),
                    lastPstiScore,
                    avgPsti,
                    lastPstiLfHfRatio,
                    lastLfHfRatio,
                    baselineLfHf,
                    cleanTrainingLfHfList.size(),
                    cleanTestLfHfList.size(),
                    pstiPhaseActive,
                    withoutModulationActive,
                    calibrationCompleted
            );
        }
    }

    public int getCurrentSegmentRtQlTransitions() {
        synchronized (lock) {
            return getCurrentSegmentRtQlTransitionsLocked();
        }
    }

    public int getRtQlSessionTotalTransitions() {
        synchronized (lock) {
            return rtQlSessionTotalTransitions + getCurrentSegmentRtQlTransitionsLocked();
        }
    }

    public int getCurrentNRtQl() {
        synchronized (lock) {
            return Math.max(currentNRtQl, rtQlSessionTotalTransitions + getCurrentSegmentRtQlTransitionsLocked());
        }
    }

    public int getTrainingMacroDumpCount() {
        synchronized (lock) {
            return trainingMacroDumpCount;
        }
    }

    public double getFinalizedTrainingDumps() {
        synchronized (lock) {
            return finalizedTrainingDumps;
        }
    }

    public double getCurrentSessionRtQl() {
        synchronized (lock) {
            return computeCurrentRtQlLocked();
        }
    }

    public double getCurrentSessionAvgEma() {
        synchronized (lock) {
            return computeMeanLocked(sessionEmaSeries);
        }
    }

    public double getCurrentCycleEma() {
        synchronized (lock) {
            return currentCycleEma;
        }
    }

    public double getCurrentRtRt() {
        synchronized (lock) {
            if (sessionEmaSeries.isEmpty()) {
                return Double.NaN;
            }
            double raw = HrvCalculator.calculateRetentionRatePct(
                    new ArrayList<>(sessionEmaSeries),
                    HrvCalculator.DEFAULT_RETENTION_THRESHOLD);
            return toDirectRtRt(raw);
        }
    }

    public double getCurrentIaPct() {
        synchronized (lock) {
            return currentIaPct;
        }
    }

    public double getLastPstiScore() {
        synchronized (lock) {
            return lastPstiScore;
        }
    }

    public List<Double> getEmaSeriesCopy() {
        synchronized (lock) {
            return new ArrayList<>(sessionEmaSeries);
        }
    }

    public List<Double> getCleanTrainingLfHfCopy() {
        synchronized (lock) {
            return new ArrayList<>(cleanTrainingLfHfList);
        }
    }

    public List<Double> getCleanTestLfHfCopy() {
        synchronized (lock) {
            return new ArrayList<>(cleanTestLfHfList);
        }
    }

    public ReportExportMetrics exportForReport(
            List<Double> serviceEmaSeries,
            double serviceAvgEma,
            List<HrvSnapshotEntity> reportSnapshots,
            double fallbackDirectRtRt
    ) {
        List<Double> engineEmaCopy = getEmaSeriesCopy();
        List<Double> effectiveEma = (serviceEmaSeries != null && !serviceEmaSeries.isEmpty())
                ? serviceEmaSeries
                : engineEmaCopy;

        double computedRawRtRt = Double.NaN;
        if (!effectiveEma.isEmpty()) {
            computedRawRtRt = HrvCalculator.calculateRetentionRatePct(
                    effectiveEma,
                    HrvCalculator.DEFAULT_RETENTION_THRESHOLD
            );
        }
        if (Double.isNaN(computedRawRtRt) || Double.isInfinite(computedRawRtRt)) {
            computedRawRtRt = Double.isNaN(fallbackDirectRtRt) ? 0.0 : fallbackDirectRtRt;
        }
        double finalRtRt = toDirectRtRt(computedRawRtRt);

        double finalAvgEma = (serviceEmaSeries != null && !serviceEmaSeries.isEmpty())
                ? serviceAvgEma
                : computeMeanLocked(effectiveEma);

        int snapshotNRtQl = countTransitionsFromEntitySnapshots(reportSnapshots);
        double snapshotRtQl = computeSessionRtQlFromSnapshots(reportSnapshots);
        int engineNRtQl = getCurrentNRtQl();
        double engineRtQl = getCurrentSessionRtQl();

        return new ReportExportMetrics(
                finalRtRt,
                finalAvgEma,
                engineRtQl,
                engineNRtQl,
                snapshotNRtQl,
                snapshotRtQl,
                effectiveEma
        );
    }

    public static String formatNRtQl(int nRtQl) {
        return String.format(Locale.US, "nRtQl:%d", Math.max(0, nRtQl));
    }

    public static int calculateRtQlPercent(double rtQl) {
        if (Double.isNaN(rtQl) || Double.isInfinite(rtQl) || rtQl <= 0.0) {
            return 0;
        }
        double pct = (rtQl / DEFAULT_RTQL_MAX_PER_DUMP) * 100.0;
        return (int) Math.round(Math.max(0.0, Math.min(100.0, pct)));
    }

    public static String formatRtQlBracketed(double rtQl) {
        double safeVal = (Double.isNaN(rtQl) || Double.isInfinite(rtQl)) ? 0.0 : Math.max(0.0, rtQl);
        return String.format(Locale.US, "[%.2f] [%d]%%", safeVal, calculateRtQlPercent(safeVal));
    }

    public static double toDirectRtRt(double rawRtRt) {
        if (Double.isNaN(rawRtRt) || Double.isInfinite(rawRtRt)) {
            return Double.NaN;
        }
        return Math.max(0.0, Math.min(100.0, rawRtRt));
    }

    public static int resolveCtPolarity(double ctp, double ctd) {
        if (Double.isNaN(ctp) || Double.isInfinite(ctp) || Double.isNaN(ctd) || Double.isInfinite(ctd)) {
            return 0;
        }
        double ctpRounded = Math.round(ctp * 100.0) / 100.0;
        double ctdRounded = Math.round(ctd * 100.0) / 100.0;
        if (ctpRounded > 0.0 && ctdRounded > 0.0) {
            return 1;
        }
        if (ctpRounded < 0.0 && ctdRounded < 0.0) {
            return -1;
        }
        return 0;
    }

    public static int countTransitionsFromEntitySnapshots(List<HrvSnapshotEntity> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            return 0;
        }
        int transitions = 0;
        int prevPolarity = 0;
        for (HrvSnapshotEntity s : snapshots) {
            if (s == null || s.isPstiPhase() || s.isMacroDump() || s.isWithoutModulation()) {
                continue;
            }
            int pol = resolveCtPolarity(s.getCtp(), s.getCtd());
            if (pol != 0 && prevPolarity != 0 && pol != prevPolarity) {
                transitions++;
            }
            if (pol != 0) {
                prevPolarity = pol;
            }
        }
        return transitions;
    }

    public static int countTransitionsFromSessionSnapshots(List<SessionSnapshot> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            return 0;
        }
        int transitions = 0;
        int prevPolarity = 0;
        for (SessionSnapshot s : snapshots) {
            if (s == null || s.isPstiPhase() || s.isMacroDump() || s.isWithoutModulation()) {
                continue;
            }
            int pol = resolveCtPolarity(s.getCtp(), s.getCtd());
            if (pol != 0 && prevPolarity != 0 && pol != prevPolarity) {
                transitions++;
            }
            if (pol != 0) {
                prevPolarity = pol;
            }
        }
        return transitions;
    }

    public static double computeSessionRtQlFromSnapshots(List<HrvSnapshotEntity> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            return 0.0;
        }
        int modulatedSlicesCount = 0;
        int transitions = 0;
        int prevPolarity = 0;

        for (HrvSnapshotEntity s : snapshots) {
            if (s == null || s.isPstiPhase() || s.isMacroDump() || s.isWithoutModulation()) {
                continue;
            }
            modulatedSlicesCount++;
            int pol = resolveCtPolarity(s.getCtp(), s.getCtd());
            if (pol != 0 && prevPolarity != 0 && pol != prevPolarity) {
                transitions++;
            }
            if (pol != 0) {
                prevPolarity = pol;
            }
        }
        if (transitions == 0 || modulatedSlicesCount <= 0) {
            return 0.0;
        }
        double dumpsCount = modulatedSlicesCount / 6.0;
        return transitions / dumpsCount;
    }

    private void closeRtQlRunLocked() {
        if (rtQlCurrentRunLen >= 2) {
            rtQlSegmentTransitions += (rtQlCurrentRunLen - 1);
        }
        rtQlCurrentRunLen = 0;
        rtQlPrevSign = 0;
    }

    private int getCurrentSegmentRtQlTransitionsLocked() {
        int active = (rtQlCurrentRunLen >= 2) ? (rtQlCurrentRunLen - 1) : 0;
        return rtQlSegmentTransitions + active;
    }

    private double computeCurrentRtQlLocked() {
        int totalTransitions = rtQlSessionTotalTransitions + getCurrentSegmentRtQlTransitionsLocked();
        int tailSlices = (currentTrainingMicroSliceCount >= 2)
                ? Math.min(currentTrainingMicroSliceCount, 5)
                : 0;
        double denom = sessionRtQlFinalized
                ? finalizedTrainingDumps
                : (trainingMacroDumpCount + (tailSlices / 6.0));
        return denom > 0.0 ? ((double) totalTransitions / denom) : 0.0;
    }

    private static int resolveStrictPolaritySign(double ctp, double ctd) {
        if (Double.isNaN(ctp) || Double.isInfinite(ctp) || Double.isNaN(ctd) || Double.isInfinite(ctd)) {
            return 0;
        }
        if (ctp > 0.0 && ctd > 0.0) return 1;
        if (ctp < 0.0 && ctd < 0.0) return -1;
        return 0;
    }

    private static double computeSpectralIaPct(double lfPower, double hfPower) {
        double denom = lfPower + hfPower;
        if (denom <= 0.0) {
            return 100.0;
        }
        double ia = ((2.0 * lfPower / denom) - 1.0) * 100.0;
        return Math.max(0.0, Math.min(100.0, ia));
    }

    private static double sanitizeNonNegative(double val) {
        if (Double.isNaN(val) || Double.isInfinite(val) || val < 0.0) {
            return 0.0;
        }
        return val;
    }

    private static double sanitizeFiniteOrZero(double val) {
        if (Double.isNaN(val) || Double.isInfinite(val)) {
            return 0.0;
        }
        return val;
    }

    private static double computeMeanLocked(List<Double> values) {
        if (values == null || values.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        int count = 0;
        for (Double v : values) {
            if (v != null && !Double.isNaN(v) && !Double.isInfinite(v)) {
                sum += v;
                count++;
            }
        }
        return count > 0 ? (sum / count) : 0.0;
    }
}
