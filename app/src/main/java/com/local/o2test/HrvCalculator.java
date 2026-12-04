package com.local.o2test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class HrvCalculator {

    private static final double MACHINE_RHYTHM_MAX_MXDM_MS = 50.0;
    private static final double MACHINE_RHYTHM_MAX_ARTIFACT_PCT = 2.0;
    private static final double MACHINE_RHYTHM_SI_CAP = 2500.0;

    public static final double DEFAULT_CYCLE_EMA_ALPHA = 0.25;
    public static final double DEFAULT_RETENTION_THRESHOLD = 0.05;

    public static class Metrics {
        public final double rmssd;
        public final double sdnn;
        public final double pnn50;
        public final double lfPower;
        public final double hfPower;
        public final double totalPower;
        public final double lfHfRatio;
        public final double sd1;
        public final double sd2;
        public final double sd1sd2Ratio;
        public final double baevskySi;
        public final double sampleEntropy;
        public final double dfaAlpha1;
        public final int artifactsDetected;
        public final double artifactPct;
        public final boolean isValid;

        public Metrics(double rmssd, double sdnn, double pnn50, double lfPower,
                       double hfPower, double totalPower, double lfHfRatio,
                       double sd1, double sd2, double sd1sd2Ratio, double baevskySi,
                       int artifactsDetected, double artifactPct, boolean isValid) {
            this(rmssd, sdnn, pnn50, lfPower, hfPower, totalPower, lfHfRatio,
                 sd1, sd2, sd1sd2Ratio, baevskySi, 0.0, 1.0, artifactsDetected, artifactPct, isValid);
        }

        public Metrics(double rmssd, double sdnn, double pnn50, double lfPower,
                       double hfPower, double totalPower, double lfHfRatio,
                       double sd1, double sd2, double sd1sd2Ratio, double baevskySi,
                       double sampleEntropy, double dfaAlpha1, int artifactsDetected, double artifactPct, boolean isValid) {
            this.rmssd = rmssd;
            this.sdnn = sdnn;
            this.pnn50 = pnn50;
            this.lfPower = lfPower;
            this.hfPower = hfPower;
            this.totalPower = totalPower;
            this.lfHfRatio = lfHfRatio;
            this.sd1 = sd1;
            this.sd2 = sd2;
            this.sd1sd2Ratio = sd1sd2Ratio;
            this.baevskySi = baevskySi;
            this.sampleEntropy = sampleEntropy;
            this.dfaAlpha1 = dfaAlpha1;
            this.artifactsDetected = artifactsDetected;
            this.artifactPct = artifactPct;
            this.isValid = isValid;
        }
    }

    private static class CleanRrResult {
        final List<Double> cleanRr;
        final int artifactsDetected;
        final double artifactPct;
        final boolean hasConsecutiveArtifacts;

        CleanRrResult(List<Double> cleanRr, int artifactsDetected, double artifactPct, boolean hasConsecutiveArtifacts) {
            this.cleanRr = cleanRr;
            this.artifactsDetected = artifactsDetected;
            this.artifactPct = artifactPct;
            this.hasConsecutiveArtifacts = hasConsecutiveArtifacts;
        }
    }

    public static class PstiResult {
        public final double pstiScore;
        public final double pstiRmssdRatio;
        public final boolean isValid;

        public PstiResult(double pstiScore, double pstiRmssdRatio, boolean isValid) {
            this.pstiScore = pstiScore;
            this.pstiRmssdRatio = pstiRmssdRatio;
            this.isValid = isValid;
        }
    }

    /**
     * Расчёт фактического числа дыхательных циклов N_fact по фазам [0.0..1.0) фазового контура:
     * учитывает полные закрытые циклы и дробный остаток при переходе от startPhase к endPhase.
     */
    public static double calculateFactCyclesFromPhase(float startPhase, float endPhase, int completedFullCycles) {
        if (Float.isNaN(startPhase) || Float.isInfinite(startPhase)
                || Float.isNaN(endPhase) || Float.isInfinite(endPhase)) {
            return Math.max(0, completedFullCycles);
        }

        double s = startPhase % 1.0;
        if (s < 0.0) s += 1.0;

        double e = endPhase % 1.0;
        if (e < 0.0) e += 1.0;

        int full = Math.max(0, completedFullCycles);
        double fractional = e - s;
        if (fractional < 0.0) {
            fractional += 1.0;
        }

        return full + fractional;
    }

    /**
     * Расчёт ожидаемого числа циклов N_exp по фактической длительности окна (мс) и периоду модуляции T_mod (мс).
     */
    public static double calculateExpectedCycles(long windowDurationMs, long modulationPeriodMs) {
        if (windowDurationMs <= 0L || modulationPeriodMs <= 0L) {
            return 0.0;
        }
        return (double) windowDurationMs / (double) modulationPeriodMs;
    }

    /**
     * Новый Индекс Аттрактора (IA, %) по отношению k = N_fact / N_exp в коридоре [0 .. 2]:
     * k = 1.0 -> 100%, k = 0.0 или k = 2.0 -> 0%.
     * При выходе k за [0 .. 2] или при некорректных входных данных возвращает 0.0% без разрыва ряда.
     */
    public static double calculateCycleAttractorIndexPercent(double nFact, double nExp) {
        if (nExp <= 0.0 || Double.isNaN(nFact) || Double.isInfinite(nFact)
                || Double.isNaN(nExp) || Double.isInfinite(nExp)) {
            return 0.0;
        }
        double k = nFact / nExp;
        if (k < 0.0 || k > 2.0 || Double.isNaN(k) || Double.isInfinite(k)) {
            return 0.0;
        }
        double score = (1.0 - Math.abs(k - 1.0)) * 100.0;
        return Math.max(0.0, Math.min(100.0, score));
    }

    /**
     * Вычисляет текущее отклонение e_n = (N_fact / N_exp) - 1.0 от точки точного совпадения k = 1.0.
     */
    public static double calculateCycleDeviation(double nFact, double nExp) {
        if (nExp <= 0.0 || Double.isNaN(nFact) || Double.isInfinite(nFact)
                || Double.isNaN(nExp) || Double.isInfinite(nExp)) {
            return 0.0;
        }
        return (nFact / nExp) - 1.0;
    }

    /**
     * Обновляет экспоненциальное скользящее среднее EMA по отклонению e_n = k_n - 1.0 с коэффициентом alpha.
     */
    public static double updateCycleEma(double prevEma, double nFact, double nExp, double alpha) {
        double safePrev = (Double.isNaN(prevEma) || Double.isInfinite(prevEma)) ? 0.0 : prevEma;
        if (nExp <= 0.0 || Double.isNaN(nFact) || Double.isInfinite(nFact)
                || Double.isNaN(nExp) || Double.isInfinite(nExp)) {
            return safePrev;
        }
        double safeAlpha = Math.max(0.0, Math.min(1.0, alpha));
        double eN = (nFact / nExp) - 1.0;
        return safeAlpha * eN + (1.0 - safeAlpha) * safePrev;
    }

    /**
     * Вычисляет Retention Rate (RtRt, %) — долю микросрезов, где |ema| >= threshold.
     */
    public static double calculateRetentionRatePct(List<Double> emaSeries, double threshold) {
        if (emaSeries == null || emaSeries.isEmpty()) {
            return 0.0;
        }
        double safeThreshold = Math.max(0.0, threshold);
        int retainedCount = 0;
        int validCount = 0;
        for (Double val : emaSeries) {
            if (val == null || Double.isNaN(val) || Double.isInfinite(val)) {
                continue;
            }
            validCount++;
            if (Math.abs(val) >= safeThreshold) {
                retainedCount++;
            }
        }
        if (validCount == 0) {
            return 0.0;
        }
        return (retainedCount * 100.0) / validCount;
    }

    /**
     * 1. ИЗОЛИРОВАННЫЙ РАСЧЕТ ИНДЕКСА АТТРАКТОРА (IA) ДЛЯ АКТИВНОЙ ФАЗЫ
     * Нормализует спектральные мощности к диапазону 0-2 (центр на 1.0) и переводит в % по формуле (IA - 1) * 100
     */
    public static double calculateAttractorIndexPercent(List<Integer> rawRrList) {
        Metrics m = calculateRawMetrics(rawRrList);
        if (!m.isValid) return 0.0;

        double iaNormalized = (m.lfPower + m.hfPower > 0) ? (2.0 * m.lfPower / (m.lfPower + m.hfPower)) : 1.0;
        iaNormalized = Math.max(0.0, Math.min(2.0, iaNormalized));

        double iaPercent = (iaNormalized - 1.0) * 100.0;
        return Math.max(0.0, Math.min(100.0, iaPercent));
    }

    /**
     * 2. ИЗОЛИРОВАННЫЙ РАСЧЕТ СТАНДАРТНОГО LF/HF ДЛЯ БАЗОВОЙ ПАССИВНОЙ ФАЗЫ (калибровка, первые 100 интервалов)
     */
    public static double calculateStandardLfHf(List<Integer> rawRrList) {
        Metrics m = calculateRawMetrics(rawRrList);
        if (!m.isValid) return 0.0;

        // Честный расчет без искусственного ограничения (clamping)
        return (m.hfPower > 0) ? (m.lfPower / m.hfPower) : 0.0;
    }

    /**
     * 3. ИЗОЛИРОВАННЫЙ РАСЧЕТ LF/HF ДЛЯ 5-МИНУТНОГО ТЕСТОВОГО ОКНА (PSTI) С NOTCH-ФИЛЬТРАЦИЕЙ
     * Устраняет следовой резонансный пик волн Майера в полосе 0.09 - 0.11 Гц
     */
    public static double calculateTestLfHfWithNotch(List<Integer> rawRrList) {
        if (rawRrList == null || rawRrList.size() < 30) return 0.0;

        List<Double> cleanRr = cleanRrIntervals(rawRrList);
        if (cleanRr.size() < 16) return 0.0;

        int N = cleanRr.size();
        double[] timeStamps = new double[N];
        double currentTime = 0;
        for (int i = 0; i < N; i++) {
            timeStamps[i] = currentTime;
            currentTime += cleanRr.get(i) / 1000.0;
        }

        double samplingFreq = 4.0;
        double dt = 1.0 / samplingFreq;
        int numSamples = (int) Math.floor(currentTime * samplingFreq);
        if (numSamples < 32) return 0.0;

        double[] rrArray = new double[N];
        for (int i = 0; i < N; i++) rrArray[i] = cleanRr.get(i);

        double[] resampled = pchipInterpolate(timeStamps, rrArray, numSamples, dt);
        double[] zTrend = smoothnessPriorsDetrend(resampled, 500.0);
        double[] detrended = new double[numSamples];
        for (int i = 0; i < numSamples; i++) {
            detrended[i] = resampled[i] - zTrend[i];
        }

        int segmentLength = Math.min(128, numSamples);
        int overlap = segmentLength / 2;
        int step = segmentLength - overlap;
        int fftSize = 256;

        double hannPowerSum = 0;
        double[] hannWindow = new double[segmentLength];
        for (int i = 0; i < segmentLength; i++) {
            hannWindow[i] = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (segmentLength - 1)));
            hannPowerSum += hannWindow[i] * hannWindow[i];
        }

        double[] avgPsd = new double[fftSize / 2];
        int segmentCount = 0;

        for (int start = 0; start + segmentLength <= numSamples; start += step) {
            double[] real = new double[fftSize];
            double[] imag = new double[fftSize];

            for (int i = 0; i < segmentLength; i++) {
                real[i] = detrended[start + i] * hannWindow[i];
            }

            fft(real, imag);
            double norm = 2.0 / (samplingFreq * hannPowerSum);

            for (int k = 0; k < fftSize / 2; k++) {
                double power = (real[k] * real[k] + imag[k] * imag[k]) * norm;
                avgPsd[k] += power;
            }
            segmentCount++;
        }

        if (segmentCount == 0) segmentCount = 1;
        for (int k = 0; k < fftSize / 2; k++) {
            avgPsd[k] /= segmentCount;
        }

        double df = samplingFreq / fftSize;
        int startBin = (int) Math.round(0.09 / df);
        int endBin = (int) Math.round(0.11 / df);

        if (startBin > 0 && endBin < avgPsd.length && startBin <= endBin) {
            double neighborAvg = (avgPsd[startBin - 1] + avgPsd[Math.min(avgPsd.length - 1, endBin + 1)]) / 2.0;
            for (int k = startBin; k <= endBin; k++) {
                avgPsd[k] = neighborAvg;
            }
        }

        double lfPower = 0;
        double hfPower = 0;
        for (int k = 0; k < fftSize / 2; k++) {
            double freq = k * df;
            double bandPower = avgPsd[k] * df;

            if (freq >= 0.04 && freq < 0.15) {
                lfPower += bandPower;
            } else if (freq >= 0.15 && freq <= 0.40) {
                hfPower += bandPower;
            }
        }

        // Возвращаем честное значение без усечения в 5.0
        return (hfPower > 0) ? (lfPower / hfPower) : 0.0;
    }

    public static PstiResult calculatePsti(List<Integer> baselineRrList, List<Integer> traceRrList) {
        if (baselineRrList == null || baselineRrList.size() < 16 || traceRrList == null || traceRrList.size() < 16) {
            return new PstiResult(0.0, 0.0, false);
        }
        Metrics baselineMetrics = calculate(baselineRrList);
        Metrics traceMetrics = calculate(traceRrList);

        if (!baselineMetrics.isValid || !traceMetrics.isValid) {
            return new PstiResult(0.0, 0.0, false);
        }

        double rmssdRatio = traceMetrics.rmssd / baselineMetrics.rmssd;
        double rmssdScore = Math.min(1.0, Math.max(0.0, rmssdRatio)) * 50.0;

        double powerRatio = Math.min(1.0, traceMetrics.totalPower / baselineMetrics.totalPower);
        double powerScore = Math.max(0.0, powerRatio) * 50.0;

        double pstiScore = Math.min(100.0, Math.max(0.0, rmssdScore + powerScore));

        return new PstiResult(pstiScore, rmssdRatio, true);
    }

    private static CleanRrResult cleanRrIntervalsWithStats(List<Integer> rawRrList) {
        List<Double> cleanRr = new ArrayList<>();
        int consecutiveArtifacts = 0;
        int droppedCount = 0;
        boolean hasConsecutive = false;

        for (int i = 0; i < rawRrList.size(); i++) {
            double rr = rawRrList.get(i);
            if (rr < 300 || rr > 2000) {
                consecutiveArtifacts++;
                if (consecutiveArtifacts >= 3) {
                    hasConsecutive = true;
                }
                droppedCount++;
                continue;
            }
            if (!cleanRr.isEmpty()) {
                double prev = cleanRr.get(cleanRr.size() - 1);
                if (Math.abs(rr - prev) / prev > 0.25) {
                    consecutiveArtifacts++;
                    if (consecutiveArtifacts >= 3) {
                        hasConsecutive = true;
                    }
                    if (consecutiveArtifacts < 3) {
                        droppedCount++;
                        continue;
                    }
                } else {
                    consecutiveArtifacts = 0;
                }
            } else {
                consecutiveArtifacts = 0;
            }
            cleanRr.add(rr);
        }

        double pct = rawRrList.isEmpty() ? 100.0 : ((double) droppedCount / rawRrList.size()) * 100.0;
        return new CleanRrResult(cleanRr, droppedCount, pct, hasConsecutive);
    }

    private static List<Double> cleanRrIntervals(List<Integer> rawRrList) {
        return cleanRrIntervalsWithStats(rawRrList).cleanRr;
    }

    private static Metrics calculateRawMetrics(List<Integer> rawRrList) {
        if (rawRrList == null || rawRrList.size() < 16) {
            return new Metrics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.0, 1.0, 0, 100.0, false);
        }

        CleanRrResult cleanResult = cleanRrIntervalsWithStats(rawRrList);
        List<Double> cleanRr = cleanResult.cleanRr;
        int artifactsDetected = cleanResult.artifactsDetected;
        double artifactPct = cleanResult.artifactPct;
        boolean hasConsecutiveArtifacts = cleanResult.hasConsecutiveArtifacts;

        if (cleanRr.size() < 16) {
            return new Metrics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.0, 1.0, artifactsDetected, artifactPct, false);
        }

        int N = cleanRr.size();
        double sumDiffSq = 0.0;
        int nn50Count = 0;
        int totalPairs = N - 1;

        for (int i = 0; i < totalPairs; i++) {
            double diff = Math.abs(cleanRr.get(i + 1) - cleanRr.get(i));
            sumDiffSq += diff * diff;
            if (diff > 50.0) nn50Count++;
        }

        double rmssd = Math.sqrt(sumDiffSq / totalPairs);
        double pnn50 = ((double) nn50Count / totalPairs) * 100.0;

        double sumRr = 0.0;
        for (double rr : cleanRr) sumRr += rr;
        double meanRr = sumRr / N;

        double sumSdnnSq = 0.0;
        for (double rr : cleanRr) {
            double diff = rr - meanRr;
            sumSdnnSq += diff * diff;
        }
        double sdnn = Math.sqrt(sumSdnnSq / (N - 1));

        double sumSqPerp = 0.0;
        double sumSqLong = 0.0;
        for (int i = 0; i < N - 1; i++) {
            double rr_i = cleanRr.get(i);
            double rr_next = cleanRr.get(i + 1);
            sumSqPerp += Math.pow(rr_next - rr_i, 2);
            sumSqLong += Math.pow((rr_next + rr_i) - 2 * meanRr, 2);
        }

        double sd1 = Math.sqrt(sumSqPerp / (2.0 * (N - 1)));
        double sd2 = Math.sqrt(sumSqLong / (2.0 * (N - 1)));
        double sd1sd2Ratio = (sd2 > 0) ? (sd1 / sd2) : 0.0;

        List<Integer> cleanRrInt = new ArrayList<>();
        for (double d : cleanRr) cleanRrInt.add((int) Math.round(d));

        double rawBaevskySi = calculateBaevskySI(cleanRrInt);
        double mxdmMs = cleanRrInt.isEmpty() ? 0.0 : (Collections.max(cleanRrInt) - Collections.min(cleanRrInt));

        boolean isMachineRhythm = !hasConsecutiveArtifacts
                && artifactPct <= MACHINE_RHYTHM_MAX_ARTIFACT_PCT
                && mxdmMs <= MACHINE_RHYTHM_MAX_MXDM_MS;

        double baevskySi = isMachineRhythm
                ? Math.min(rawBaevskySi, MACHINE_RHYTHM_SI_CAP)
                : rawBaevskySi;

        double rTol = 0.2 * sdnn;
        if (rTol < 1.0) rTol = 1.0;
        double sampleEntropy = calculateSampleEntropy(cleanRr, 2, rTol);
        double dfaAlpha1 = calculateDfaAlpha1(cleanRr);

        double[] timeStamps = new double[N];
        double currentTime = 0;
        for (int i = 0; i < N; i++) {
            timeStamps[i] = currentTime;
            currentTime += cleanRr.get(i) / 1000.0;
        }

        double samplingFreq = 4.0;
        double dt = 1.0 / samplingFreq;
        int numSamples = (int) Math.floor(currentTime * samplingFreq);

        double lfPower = 0;
        double hfPower = 0;
        double totalPower = sdnn * sdnn;

        if (numSamples >= 32) {
            double[] rrArray = new double[N];
            for (int i = 0; i < N; i++) rrArray[i] = cleanRr.get(i);

            double[] resampled = pchipInterpolate(timeStamps, rrArray, numSamples, dt);
            double[] zTrend = smoothnessPriorsDetrend(resampled, 500.0);
            double[] detrended = new double[numSamples];
            for (int i = 0; i < numSamples; i++) {
                detrended[i] = resampled[i] - zTrend[i];
            }

            int segmentLength = Math.min(128, numSamples);
            int overlap = segmentLength / 2;
            int step = segmentLength - overlap;
            int fftSize = 256;

            double hannPowerSum = 0;
            double[] hannWindow = new double[segmentLength];
            for (int i = 0; i < segmentLength; i++) {
                hannWindow[i] = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (segmentLength - 1)));
                hannPowerSum += hannWindow[i] * hannWindow[i];
            }

            double[] avgPsd = new double[fftSize / 2];
            int segmentCount = 0;

            for (int start = 0; start + segmentLength <= numSamples; start += step) {
                double[] real = new double[fftSize];
                double[] imag = new double[fftSize];

                for (int i = 0; i < segmentLength; i++) {
                    real[i] = detrended[start + i] * hannWindow[i];
                }

                fft(real, imag);
                double norm = 2.0 / (samplingFreq * hannPowerSum);

                for (int k = 0; k < fftSize / 2; k++) {
                    double power = (real[k] * real[k] + imag[k] * imag[k]) * norm;
                    avgPsd[k] += power;
                }
                segmentCount++;
            }

            if (segmentCount == 0) segmentCount = 1;
            double df = samplingFreq / fftSize;
            double vlfPower = 0;

            for (int k = 0; k < fftSize / 2; k++) {
                avgPsd[k] /= segmentCount;
                double freq = k * df;
                double bandPower = avgPsd[k] * df;

                if (freq >= 0.0033 && freq < 0.04) {
                    vlfPower += bandPower;
                } else if (freq >= 0.04 && freq < 0.15) {
                    lfPower += bandPower;
                } else if (freq >= 0.15 && freq <= 0.40) {
                    hfPower += bandPower;
                }
            }
            totalPower = vlfPower + lfPower + hfPower;
        }

        // Честный расчет LF/HF ratio
        double lfHfRatio = (hfPower > 0) ? (lfPower / hfPower) : 0.0;
        boolean isValid = validateMetrics(rmssd, baevskySi, sd1sd2Ratio, artifactPct);

        return new Metrics(rmssd, sdnn, pnn50, lfPower, hfPower, totalPower, lfHfRatio,
                           sd1, sd2, sd1sd2Ratio, baevskySi, sampleEntropy, dfaAlpha1,
                           artifactsDetected, artifactPct, isValid);
    }

    public static Metrics calculate(List<Integer> rawRrList) {
        return calculateRawMetrics(rawRrList);
    }

    private static double calculateDfaAlpha1(List<Double> cleanRr) {
        int N = cleanRr.size();
        if (N < 16) return 1.0;

        double mean = 0;
        for (double val : cleanRr) mean += val;
        mean /= N;

        double[] y = new double[N];
        double sum = 0;
        for (int i = 0; i < N; i++) {
            sum += (cleanRr.get(i) - mean);
            y[i] = sum;
        }

        int[] scales = {4, 5, 6, 7, 8, 10, 12, 14, 16};
        List<Double> logN = new ArrayList<>();
        List<Double> logF = new ArrayList<>();

        for (int n : scales) {
            int numSegments = N / n;
            if (numSegments < 1) continue;

            double rmsSum = 0;
            for (int seg = 0; seg < numSegments; seg++) {
                int start = seg * n;
                double sumX = 0, sumY = 0, sumXY = 0, sumX2 = 0;
                for (int i = 0; i < n; i++) {
                    double xVal = i + 1;
                    double yVal = y[start + i];
                    sumX += xVal;
                    sumY += yVal;
                    sumXY += xVal * yVal;
                    sumX2 += xVal * xVal;
                }
                double slope = (n * sumXY - sumX * sumY) / (n * sumX2 - sumX * sumX);
                double intercept = (sumY - slope * sumX) / n;

                double segVar = 0;
                for (int i = 0; i < n; i++) {
                    double fit = slope * (i + 1) + intercept;
                    double err = y[start + i] - fit;
                    segVar += err * err;
                }
                rmsSum += (segVar / n);
            }

            double fn = Math.sqrt(rmsSum / numSegments);
            if (fn > 0) {
                logN.add(Math.log(n));
                logF.add(Math.log(fn));
            }
        }

        if (logN.size() < 3) return 1.0;

        double sumX = 0, sumY = 0, sumXY = 0, sumX2 = 0;
        int mSize = logN.size();
        for (int i = 0; i < mSize; i++) {
            double x = logN.get(i);
            double yVal = logF.get(i);
            sumX += x;
            sumY += yVal;
            sumXY += x * yVal;
            sumX2 += x * x;
        }

        double alpha1 = (mSize * sumXY - sumX * sumY) / (mSize * sumX2 - sumX * sumX);
        if (Double.isNaN(alpha1) || alpha1 <= 0) return 1.0;
        return alpha1;
    }

    private static double calculateSampleEntropy(List<Double> cleanRr, int m, double r) {
        int N = cleanRr.size();
        if (N <= m + 1) return 0.0;

        double[] data = new double[N];
        for (int i = 0; i < N; i++) data[i] = cleanRr.get(i);

        long A = 0;
        long B = 0;

        for (int i = 0; i < N - m; i++) {
            for (int j = i + 1; j < N - m; j++) {
                boolean matchM = true;
                for (int k = 0; k < m; k++) {
                    if (Math.abs(data[i + k] - data[j + k]) > r) {
                        matchM = false;
                        break;
                    }
                }
                if (matchM) {
                    B++;
                    if (i < N - m - 1 && j < N - m - 1) {
                        if (Math.abs(data[i + m] - data[j + m]) <= r) {
                            A++;
                        }
                    }
                }
            }
        }

        if (B == 0 || A == 0) return 0.0;
        return -Math.log((double) A / (double) B);
    }

    private static double calculateBaevskySI(List<Integer> rrIntervals) {
        if (rrIntervals.isEmpty()) return 0.0;

        int minRr = Collections.min(rrIntervals);
        int maxRr = Collections.max(rrIntervals);
        int binSize = 50;

        int numBins = (maxRr - minRr) / binSize + 1;
        if (numBins <= 0) numBins = 1;

        int[] bins = new int[numBins];
        int maxFreq = 0;
        int modeBinStart = minRr;

        for (int rr : rrIntervals) {
            int binIndex = (rr - minRr) / binSize;
            if (binIndex >= numBins) binIndex = numBins - 1;
            if (binIndex < 0) binIndex = 0;

            bins[binIndex]++;
            if (bins[binIndex] > maxFreq) {
                maxFreq = bins[binIndex];
                modeBinStart = minRr + binIndex * binSize;
            }
        }

        int n = rrIntervals.size();
        double amol = ((double) maxFreq / n) * 100.0;
        double moSec = (modeBinStart + binSize / 2.0) / 1000.0;
        double mxdmSec = (maxRr - minRr) / 1000.0;

        if (moSec <= 0 || mxdmSec <= 0) return 0.0;

        return amol / (2.0 * moSec * mxdmSec);
    }

    private static boolean validateMetrics(double rmssd, double baevskySi, double sd1sd2Ratio, double artifactPct) {
        if (rmssd < 3.0 || rmssd > 250.0) return false;
        if (baevskySi < 5.0 || baevskySi > 4000.0) return false;
        if (sd1sd2Ratio < 0.05 || sd1sd2Ratio > 3.0) return false;
        if (artifactPct > 30.0) return false;
        return true;
    }

    private static double[] pchipInterpolate(double[] x, double[] y, int numSamples, double dt) {
        int n = x.length;
        double[] resampled = new double[numSamples];

        if (n < 3) {
            int idx = 0;
            for (int i = 0; i < numSamples; i++) {
                double t = i * dt;
                while (idx < n - 2 && x[idx + 1] < t) idx++;
                double t0 = x[idx], t1 = x[idx + 1];
                resampled[i] = y[idx] + (y[idx + 1] - y[idx]) * ((t - t0) / (t1 - t0));
            }
            return resampled;
        }

        double[] h = new double[n - 1];
        double[] delta = new double[n - 1];
        for (int i = 0; i < n - 1; i++) {
            h[i] = x[i + 1] - x[i];
            delta[i] = (y[i + 1] - y[i]) / h[i];
        }

        double[] d = new double[n];
        d[0] = pchipEndSlope(h[0], h[1], delta[0], delta[1]);
        d[n - 1] = pchipEndSlope(h[n - 2], h[n - 3], delta[n - 2], delta[n - 3]);

        for (int i = 1; i < n - 1; i++) {
            if (delta[i - 1] * delta[i] <= 0) {
                d[i] = 0;
            } else {
                double w1 = 2 * h[i] + h[i - 1];
                double w2 = h[i] + 2 * h[i - 1];
                d[i] = (w1 + w2) / (w1 / delta[i - 1] + w2 / delta[i]);
            }
        }

        int seg = 0;
        for (int i = 0; i < numSamples; i++) {
            double t = i * dt;
            while (seg < n - 2 && x[seg + 1] < t) {
                seg++;
            }
            double hSeg = h[seg];
            double s = (t - x[seg]) / hSeg;
            double s2 = s * s;
            double s3 = s2 * s;

            double h00 = 2 * s3 - 3 * s2 + 1;
            double h10 = s3 - 2 * s2 + s;
            double h01 = -2 * s3 + 3 * s2;
            double h11 = s3 - s2;

            resampled[i] = h00 * y[seg] + h10 * hSeg * d[seg] + h01 * y[seg + 1] + h11 * hSeg * d[seg + 1];
        }

        return resampled;
    }

    private static double pchipEndSlope(double h1, double h2, double del1, double del2) {
        double d = ((2 * h1 + h2) * del1 - h1 * del2) / (h1 + h2);
        if (Math.signum(d) != Math.signum(del1)) {
            d = 0;
        } else if ((Math.signum(del1) != Math.signum(del2)) && (Math.abs(d) > Math.abs(3 * del1))) {
            d = 3 * del1;
        }
        return d;
    }

    private static double[] smoothnessPriorsDetrend(double[] y, double lambda) {
        int N = y.length;
        double[] zTrend = new double[N];
        if (N < 3) {
            System.arraycopy(y, 0, zTrend, 0, N);
            return zTrend;
        }

        double alpha = lambda * lambda;
        double[] d = new double[N];
        double[] e = new double[N - 1];
        double[] f = new double[N - 2];

        for (int i = 0; i < N; i++) {
            if (i == 0 || i == N - 1) d[i] = 1.0 + alpha;
            else if (i == 1 || i == N - 2) d[i] = 1.0 + 5.0 * alpha;
            else d[i] = 1.0 + 6.0 * alpha;
        }

        for (int i = 0; i < N - 1; i++) {
            if (i == 0 || i == N - 2) e[i] = -2.0 * alpha;
            else e[i] = -4.0 * alpha;
        }

        for (int i = 0; i < N - 2; i++) f[i] = alpha;

        double[] dL = new double[N];
        double[] l1 = new double[N - 1];
        double[] l2 = new double[N - 2];

        for (int i = 0; i < N; i++) {
            double sumD = d[i];
            if (i >= 1) sumD -= l1[i - 1] * l1[i - 1] * dL[i - 1];
            if (i >= 2) sumD -= l2[i - 2] * l2[i - 2] * dL[i - 2];
            dL[i] = sumD;

            if (i < N - 1) {
                double sumL1 = e[i];
                if (i >= 1) sumL1 -= l2[i - 1] * l1[i - 1] * dL[i - 1];
                l1[i] = sumL1 / dL[i];
            }

            if (i < N - 2) l2[i] = f[i] / dL[i];
        }

        double[] w = new double[N];
        for (int i = 0; i < N; i++) {
            double val = y[i];
            if (i >= 1) val -= l1[i - 1] * w[i - 1];
            if (i >= 2) val -= l2[i - 2] * w[i - 2];
            w[i] = val;
        }

        double[] v = new double[N];
        for (int i = 0; i < N; i++) v[i] = w[i] / dL[i];

        for (int i = N - 1; i >= 0; i--) {
            double val = v[i];
            if (i < N - 1) val -= l1[i] * zTrend[i + 1];
            if (i < N - 2) val -= l2[i] * zTrend[i + 2];
            zTrend[i] = val;
        }

        return zTrend;
    }

    private static void fft(double[] real, double[] imag) {
        int n = real.length;
        if (n <= 1) return;

        for (int i = 0; i < n; i++) {
            int j = Integer.reverse(i) >>> (32 - Integer.numberOfTrailingZeros(n));
            if (j > i) {
                double tempR = real[i];
                real[i] = real[j];
                real[j] = tempR;

                double tempI = imag[i];
                imag[i] = imag[j];
                imag[j] = tempI;
            }
        }

        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len;
            double wlenR = Math.cos(ang);
            double wlenI = Math.sin(ang);

            for (int i = 0; i < n; i += len) {
                double wR = 1;
                double wI = 0;
                for (int j = 0; j < len / 2; j++) {
                    int u = i + j;
                    int v = i + j + len / 2;

                    double vR = real[v] * wR - imag[v] * wI;
                    double vI = real[v] * wI + imag[v] * wR;

                    real[v] = real[u] - vR;
                    imag[v] = imag[u] - vI;

                    real[u] += vR;
                    imag[u] += vI;

                    double nextWR = wR * wlenR - wI * wlenI;
                    double nextWI = wR * wlenI + wI * wlenR;
                    wR = nextWR;
                    wI = nextWI;
                }
            }
        }
    }

    public static List<Integer> parseRrIntervals(byte[] data) {
        List<Integer> rrList = new ArrayList<>();
        if (data == null || data.length < 2) return rrList;

        byte flags = data[0];
        boolean is16BitHr = (flags & 0x01) != 0;
        boolean rrPresent = (flags & 0x10) != 0;

        if (!rrPresent) return rrList;

        int offset = is16BitHr ? 3 : 2;
        if ((flags & 0x08) != 0) offset += 2;

        while (offset + 1 < data.length) {
            int rr1024 = ((data[offset + 1] & 0xFF) << 8) | (data[offset] & 0xFF);
            int rrMs = (int) Math.round((rr1024 / 1024.0) * 1000.0);
            rrList.add(rrMs);
            offset += 2;
        }
        return rrList;
    }
}
