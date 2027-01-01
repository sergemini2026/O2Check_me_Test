package com.local.o2test;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.pdf.PdfDocument;
import android.os.Environment;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.Log;

import com.local.o2test.db.entity.HrvSnapshotEntity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class PdfExporter {

    private static final boolean DEBUG = true;
    private static final String TAG = "PdfExporter";

    public interface PdfExportCallback {
        void onSuccess(String filePath, String fileName);
        void onError(String errorMessage);
    }

    private static final int PAGE_WIDTH = 595;
    private static final int PAGE_HEIGHT = 842;
    private static final int MARGIN = 40;

    // Нормализует итоговое значение RtRt в диапазон [0.0..100.0]
    private static double sanitizeRtRt(double rawRtRt) {
        if (Double.isNaN(rawRtRt) || Double.isInfinite(rawRtRt)) {
            return Double.NaN;
        }
        return Math.max(0.0, Math.min(100.0, rawRtRt));
    }

    // Форматирует итоговое значение RtRt с точностью %.2f
    private static String formatRtRt(double rawRtRt) {
        double value = sanitizeRtRt(rawRtRt);
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return "--";
        }
        return String.format(Locale.US, "%.2f", value);
    }

    private static int resolveCtPolarity(double ctp, double ctd) {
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

    private static boolean[] computePhaseSlipRowsFallback(List<HrvSnapshotEntity> logSnapshots) {
        int count = (logSnapshots != null) ? logSnapshots.size() : 0;
        boolean[] phaseSlipRows = new boolean[count];
        if (count < 2) {
            return phaseSlipRows;
        }

        int[] polarities = new int[count];
        boolean[] activeModulation = new boolean[count];
        for (int i = 0; i < count; i++) {
            HrvSnapshotEntity s = logSnapshots.get(i);
            if (s == null) continue;
            boolean isWithoutModRow = s.isPstiPhase() || s.isWithoutModulation();
            activeModulation[i] = !isWithoutModRow;
            if (!isWithoutModRow) {
                polarities[i] = resolveCtPolarity(s.getCtp(), s.getCtd());
            }
        }

        for (int i = 0; i < count - 1; i++) {
            if (!activeModulation[i] || !activeModulation[i + 1]) {
                continue;
            }
            int prevPol = polarities[i];
            int nextPol = polarities[i + 1];
            if ((prevPol == 1 && nextPol == -1) || (prevPol == -1 && nextPol == 1)) {
                phaseSlipRows[i] = true;
                phaseSlipRows[i + 1] = true;
            }
        }
        return phaseSlipRows;
    }

    private static double computeZeroModLfHfFallback(List<HrvSnapshotEntity> slices, double baselineLfHf) {
        if (slices == null || slices.isEmpty()) {
            return 0.0;
        }
        boolean hasBaseline = !Double.isNaN(baselineLfHf) && !Double.isInfinite(baselineLfHf) && baselineLfHf > 0.0;
        double sum = 0.0;
        int count = 0;

        for (HrvSnapshotEntity s : slices) {
            if (s == null) continue;
            boolean noMod = s.isWithoutModulation() || s.isPstiPhase();
            if (!noMod) continue;

            double val = s.getLfHfRatio();
            if (Double.isNaN(val) || Double.isInfinite(val) || val < 0.0) continue;

            if (s.isPstiPhase() && hasBaseline && val > baselineLfHf) {
                continue;
            }
            sum += val;
            count++;
        }
        return count > 0 ? (sum / count) : 0.0;
    }

    private static double computeMaxLfHfFallback(List<HrvSnapshotEntity> logSnapshots, boolean[] phaseSlipRows) {
        if (logSnapshots == null || logSnapshots.isEmpty()) {
            return 0.0;
        }
        double slipMax = Double.NEGATIVE_INFINITY;
        boolean hasSlip = false;
        double fallbackMax = Double.NEGATIVE_INFINITY;
        boolean hasFallback = false;

        for (int i = 0; i < logSnapshots.size(); i++) {
            HrvSnapshotEntity s = logSnapshots.get(i);
            if (s == null || s.isPstiPhase() || s.isMacroDump()) continue;

            double val = s.getLfHfRatio();
            if (Double.isNaN(val) || Double.isInfinite(val) || val < 0.0) continue;

            if (!hasFallback || val > fallbackMax) {
                fallbackMax = val;
                hasFallback = true;
            }
            if (phaseSlipRows != null && i < phaseSlipRows.length && phaseSlipRows[i]) {
                if (!hasSlip || val > slipMax) {
                    slipMax = val;
                    hasSlip = true;
                }
            }
        }
        if (hasSlip) return slipMax;
        return hasFallback ? fallbackMax : 0.0;
    }

    private static String formatSpo2SummaryFallback(List<DataPoint> trainingPoints, List<DataPoint> testPoints) {
        List<Integer> values = new ArrayList<>();
        if (trainingPoints != null) {
            for (DataPoint dp : trainingPoints) {
                if (dp != null && dp.spo2 > 0) values.add(dp.spo2);
            }
        }
        if (testPoints != null) {
            for (DataPoint dp : testPoints) {
                if (dp != null && dp.spo2 > 0) values.add(dp.spo2);
            }
        }
        if (values.isEmpty()) {
            return "-- / -- / --";
        }
        Collections.sort(values);
        int min = values.get(0);
        int max = values.get(values.size() - 1);
        int mid = values.size() / 2;
        double median = (values.size() % 2 == 0)
                ? (values.get(mid - 1) + values.get(mid)) / 2.0
                : values.get(mid);
        return String.format(Locale.US, "%.1f%% / %d%% / %d%%", median, min, max);
    }

    public static void generateHrvPdfReport(
            Context context,
            String profileName,
            String workoutMode,
            int trainingTargetX,
            long startTime,
            long endTime,
            List<HrvSnapshotEntity> snapshots,
            List<Integer> rawRrList,
            List<DataPoint> trainingDataPoints,
            List<DataPoint> testDataPoints,
            String customDirPath,
            double pstiScore,
            double pstiRmssdRatio,
            List<Double> pstiHistory,
            double sessionRtRt,
            PdfExportCallback callback
    ) {
        generateHrvPdfReportInternal(
                context,
                profileName,
                workoutMode,
                trainingTargetX,
                startTime,
                endTime,
                snapshots,
                rawRrList,
                trainingDataPoints,
                testDataPoints,
                customDirPath,
                pstiScore,
                pstiRmssdRatio,
                pstiHistory,
                null,
                sessionRtRt,
                Double.NaN,
                0.0,
                null,
                null,
                callback
        );
    }

    public static void generateHrvPdfReport(
            Context context,
            String profileName,
            String workoutMode,
            int trainingTargetX,
            long startTime,
            long endTime,
            List<HrvSnapshotEntity> snapshots,
            List<Integer> rawRrList,
            List<DataPoint> trainingDataPoints,
            List<DataPoint> testDataPoints,
            String customDirPath,
            double pstiScore,
            double pstiRmssdRatio,
            List<Double> pstiHistory,
            List<Double> rtQlHistory,
            double sessionRtRt,
            PdfExportCallback callback
    ) {
        generateHrvPdfReportInternal(
                context,
                profileName,
                workoutMode,
                trainingTargetX,
                startTime,
                endTime,
                snapshots,
                rawRrList,
                trainingDataPoints,
                testDataPoints,
                customDirPath,
                pstiScore,
                pstiRmssdRatio,
                pstiHistory,
                rtQlHistory,
                sessionRtRt,
                Double.NaN,
                0.0,
                null,
                null,
                callback
        );
    }

    public static void generateHrvPdfReport(
            Context context,
            String profileName,
            String workoutMode,
            int trainingTargetX,
            long startTime,
            long endTime,
            List<HrvSnapshotEntity> snapshots,
            List<Integer> rawRrList,
            List<DataPoint> trainingDataPoints,
            List<DataPoint> testDataPoints,
            String customDirPath,
            double pstiScore,
            double pstiRmssdRatio,
            List<Double> pstiHistory,
            List<Double> rtQlHistory,
            double sessionRtRt,
            double sessionRtQl,
            PdfExportCallback callback
    ) {
        generateHrvPdfReportInternal(
                context,
                profileName,
                workoutMode,
                trainingTargetX,
                startTime,
                endTime,
                snapshots,
                rawRrList,
                trainingDataPoints,
                testDataPoints,
                customDirPath,
                pstiScore,
                pstiRmssdRatio,
                pstiHistory,
                rtQlHistory,
                sessionRtRt,
                sessionRtQl,
                0.0,
                null,
                null,
                callback
        );
    }

    public static void generateHrvPdfReport(
            Context context,
            String profileName,
            String workoutMode,
            int trainingTargetX,
            long startTime,
            long endTime,
            List<HrvSnapshotEntity> snapshots,
            List<Integer> rawRrList,
            List<DataPoint> trainingDataPoints,
            List<DataPoint> testDataPoints,
            String customDirPath,
            double pstiScore,
            double pstiRmssdRatio,
            List<Double> pstiHistory,
            List<Double> rtQlHistory,
            double sessionRtRt,
            double sessionRtQl,
            double baselineLfHf,
            PdfExportCallback callback
    ) {
        generateHrvPdfReportInternal(
                context,
                profileName,
                workoutMode,
                trainingTargetX,
                startTime,
                endTime,
                snapshots,
                rawRrList,
                trainingDataPoints,
                testDataPoints,
                customDirPath,
                pstiScore,
                pstiRmssdRatio,
                pstiHistory,
                rtQlHistory,
                sessionRtRt,
                sessionRtQl,
                baselineLfHf,
                null,
                null,
                callback
        );
    }

    public static void generateHrvPdfReport(
            Context context,
            String profileName,
            String workoutMode,
            int trainingTargetX,
            long startTime,
            long endTime,
            List<HrvSnapshotEntity> snapshots,
            List<Integer> rawRrList,
            List<DataPoint> trainingDataPoints,
            List<DataPoint> testDataPoints,
            String customDirPath,
            double pstiScore,
            double pstiRmssdRatio,
            List<Double> pstiHistory,
            List<Double> rtQlHistory,
            double sessionRtRt,
            double sessionRtQl,
            double baselineLfHf,
            ClinicalConclusionBuilder.ConclusionResult precomputedConclusion,
            PdfExportCallback callback
    ) {
        generateHrvPdfReportInternal(
                context,
                profileName,
                workoutMode,
                trainingTargetX,
                startTime,
                endTime,
                snapshots,
                rawRrList,
                trainingDataPoints,
                testDataPoints,
                customDirPath,
                pstiScore,
                pstiRmssdRatio,
                pstiHistory,
                rtQlHistory,
                sessionRtRt,
                sessionRtQl,
                baselineLfHf,
                precomputedConclusion,
                null,
                callback
        );
    }

    public static void generateHrvPdfReport(
            Context context,
            String profileName,
            String workoutMode,
            int trainingTargetX,
            long startTime,
            long endTime,
            List<HrvSnapshotEntity> snapshots,
            List<Integer> rawRrList,
            List<DataPoint> trainingDataPoints,
            List<DataPoint> testDataPoints,
            String customDirPath,
            double pstiScore,
            double pstiRmssdRatio,
            List<Double> pstiHistory,
            List<Double> rtQlHistory,
            double sessionRtRt,
            double sessionRtQl,
            double baselineLfHf,
            ClinicalConclusionBuilder.ConclusionResult precomputedConclusion,
            SessionExportManager.PdfReportComputedData computedReportData,
            PdfExportCallback callback
    ) {
        generateHrvPdfReportInternal(
                context,
                profileName,
                workoutMode,
                trainingTargetX,
                startTime,
                endTime,
                snapshots,
                rawRrList,
                trainingDataPoints,
                testDataPoints,
                customDirPath,
                pstiScore,
                pstiRmssdRatio,
                pstiHistory,
                rtQlHistory,
                sessionRtRt,
                sessionRtQl,
                baselineLfHf,
                precomputedConclusion,
                computedReportData,
                callback
        );
    }

    private static void generateHrvPdfReportInternal(
            Context context,
            String profileName,
            String workoutMode,
            int trainingTargetX,
            long startTime,
            long endTime,
            List<HrvSnapshotEntity> snapshots,
            List<Integer> rawRrList,
            List<DataPoint> trainingDataPoints,
            List<DataPoint> testDataPoints,
            String customDirPath,
            double pstiScore,
            double pstiRmssdRatio,
            List<Double> pstiHistory,
            List<Double> rtQlHistory,
            double sessionRtRt,
            double sessionRtQl,
            double baselineLfHf,
            ClinicalConclusionBuilder.ConclusionResult precomputedConclusion,
            SessionExportManager.PdfReportComputedData computedReportData,
            PdfExportCallback callback
    ) {
        final double pstiLfHfRatio = pstiRmssdRatio;
        PdfDocument document = new PdfDocument();
        SimpleDateFormat sdf = new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US);
        final long safeEndTime = (endTime > 0L) ? endTime : System.currentTimeMillis();
        final long safeStartTime = (startTime > 0L) ? startTime : Math.max(0L, safeEndTime - 60000L);

        final List<HrvSnapshotEntity> orderedSlices = orderSlicesByDumpIndexAndTime(snapshots);

        final double avgRmssd;
        final double avgSdnn;
        final double avgSi;
        final double avgLfHf;
        final double avgTp;
        final double avgSampEn;
        final double avgDfa;
        final int validCount;

        if (computedReportData != null && computedReportData.summaryMetrics != null) {
            ClinicalConclusionBuilder.SessionSummaryMetrics metrics = computedReportData.summaryMetrics;
            avgRmssd = metrics.avgRmssd;
            avgSdnn = metrics.avgSdnn;
            avgSi = metrics.avgSi;
            avgLfHf = metrics.avgLfHf;
            avgTp = metrics.avgTp;
            avgSampEn = metrics.avgSampEn;
            avgDfa = metrics.avgDfa;
            validCount = metrics.validSnapshotCount;
        } else {
            double sumRmssd = 0, sumSdnn = 0, sumSi = 0, sumLfHf = 0, sumTp = 0, sumSampEn = 0, sumDfa = 0;
            int count = 0;
            if (!orderedSlices.isEmpty()) {
                for (HrvSnapshotEntity s : orderedSlices) {
                    if (s.getBaevskySi() <= 0) continue;
                    sumRmssd += s.getRmssd();
                    sumSdnn += s.getSdnn();
                    sumSi += s.getBaevskySi();

                    double lf = s.getLfPower();
                    double hf = s.getHfPower();
                    double lfHfVal = (lf + hf > 0) ? (2.0 * lf / (lf + hf)) : s.getLfHfRatio();
                    if (lfHfVal < 0) lfHfVal = 0;
                    if (lfHfVal > 2.0) lfHfVal = 2.0;
                    sumLfHf += lfHfVal;

                    sumTp += s.getTotalPower();
                    sumSampEn += s.getSampleEntropy();
                    sumDfa += s.getDfaAlpha1();
                    count++;
                }
                if (count > 0) {
                    sumRmssd /= count;
                    sumSdnn /= count;
                    sumSi /= count;
                    sumLfHf /= count;
                    sumTp /= count;
                    sumSampEn /= count;
                    sumDfa /= count;
                }
            }
            avgRmssd = sumRmssd;
            avgSdnn = sumSdnn;
            avgSi = sumSi;
            avgLfHf = sumLfHf;
            avgTp = sumTp;
            avgSampEn = sumSampEn;
            avgDfa = sumDfa;
            validCount = count;
        }

        // Единое итоговое значение RtRt сессии для сводки отчёта
        final double summaryRtRtPct = sanitizeRtRt(sessionRtRt);

        List<Integer> trainingRrList = new ArrayList<>();
        if (trainingDataPoints != null) {
            for (DataPoint dp : trainingDataPoints) {
                if (dp.rrMs >= 300 && dp.rrMs <= 2500) {
                    trainingRrList.add(dp.rrMs);
                }
            }
        }

        List<Integer> testRrList = new ArrayList<>();
        if (testDataPoints != null) {
            for (DataPoint dp : testDataPoints) {
                if (dp.rrMs >= 300 && dp.rrMs <= 2500) {
                    testRrList.add(dp.rrMs);
                }
            }
        }

        final List<HrvSnapshotEntity> logSnapshots;
        final boolean[] phaseSlipRows;
        final double zeroModLfHf;
        final double maxLfHf;
        final String spo2Summary;

        if (computedReportData != null) {
            logSnapshots = computedReportData.logSnapshots;
            phaseSlipRows = (computedReportData.phaseSlipRows.length == logSnapshots.size())
                    ? computedReportData.phaseSlipRows
                    : computePhaseSlipRowsFallback(logSnapshots);
            zeroModLfHf = computedReportData.zeroModLfHf;
            maxLfHf = computedReportData.maxLfHf;
            spo2Summary = computedReportData.spo2Summary;
        } else {
            List<HrvSnapshotEntity> fallbackLogs = new ArrayList<>();
            if (!orderedSlices.isEmpty()) {
                Set<Integer> processedPstiDumps = new HashSet<>();
                for (int i = 0; i < orderedSlices.size(); i++) {
                    HrvSnapshotEntity s = orderedSlices.get(i);
                    if (s == null) continue;
                    if (!s.isPstiPhase()) {
                        if (!s.isMacroDump()) {
                            fallbackLogs.add(s);
                        }
                    } else {
                        if (s.isMacroDump()) {
                            if (!processedPstiDumps.contains(s.getDumpIndex())) {
                                processedPstiDumps.add(s.getDumpIndex());
                                fallbackLogs.add(s);
                            }
                        }
                    }
                }
            }
            logSnapshots = fallbackLogs;
            phaseSlipRows = computePhaseSlipRowsFallback(logSnapshots);
            zeroModLfHf = computeZeroModLfHfFallback(orderedSlices, baselineLfHf);
            maxLfHf = computeMaxLfHfFallback(logSnapshots, phaseSlipRows);
            spo2Summary = formatSpo2SummaryFallback(trainingDataPoints, testDataPoints);
        }

        try {
            int currentPageNumber = 1;

            PdfDocument.PageInfo pageInfo1 = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
            PdfDocument.Page page1 = document.startPage(pageInfo1);
            Canvas canvas1 = page1.getCanvas();
            canvas1.drawColor(Color.WHITE);

            Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            textPaint.setStyle(Paint.Style.FILL);

            Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            strokePaint.setStyle(Paint.Style.STROKE);

            Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            fillPaint.setStyle(Paint.Style.FILL);

            textPaint.setColor(Color.parseColor("#0F172A"));
            textPaint.setTextSize(15);
            textPaint.setFakeBoldText(true);
            canvas1.drawText("ОТЧЕТ АНАЛИЗА ВАРИАБЕЛЬНОСТИ СЕРДЕЧНОГО РИТМА", MARGIN, 36, textPaint);

            textPaint.setTextSize(9.0f);
            textPaint.setFakeBoldText(false);
            textPaint.setColor(Color.parseColor("#334155"));
            String headerInfoLine = String.format(Locale.US, "Профиль: %s  |  Режим: %s  |  Период: %s — %s",
                    profileName, workoutMode, sdf.format(new Date(safeStartTime)), sdf.format(new Date(safeEndTime)));
            canvas1.drawText(headerInfoLine, MARGIN, 51, textPaint);

            strokePaint.setColor(Color.parseColor("#CBD5E1"));
            strokePaint.setStrokeWidth(1f);
            canvas1.drawLine(MARGIN, 58, PAGE_WIDTH - MARGIN, 58, strokePaint);

            textPaint.setColor(Color.parseColor("#0F172A"));
            textPaint.setTextSize(11f);
            textPaint.setFakeBoldText(true);
            canvas1.drawText("1. Сводные вегетативные показатели и индекс следа (PSTI)", MARGIN, 73, textPaint);

            double iaPercent = (computedReportData != null && computedReportData.summaryMetrics != null)
                    ? computedReportData.summaryMetrics.iaPercent
                    : Math.max(0.0, Math.min(100.0, (avgLfHf - 1.0) * 100.0));
            String summaryRtQlDisplay = (!Double.isNaN(sessionRtQl) && !Double.isInfinite(sessionRtQl))
                    ? String.format(Locale.US, "%.2f", Math.max(0.0, sessionRtQl))
                    : "--";
            String summaryRtRtDisplay = formatRtRt(summaryRtRtPct);

            drawMetricRow(canvas1, 86, "Индекс Аттрактора (IA):", String.format(Locale.US, "%.1f%%", iaPercent), "Степень вовлечения в когерентность (0-100%)");
            drawMetricRow(canvas1, 99, "med_RtQl/dump:", summaryRtQlDisplay, "Качество удержания (среднее переходов на дамп за сессию)");
            drawMetricRow(canvas1, 112, "RtRt:", summaryRtRtDisplay, "Коэффициент Ошибки Удержания (0 - 100%)");
            drawMetricRow(canvas1, 125, "Индекс PSTI (след):", String.format(Locale.US, "%.1f%%", pstiScore), "Средний индекс по дампам теста PSTI");
            drawMetricRow(canvas1, 138, "Индекс Баевского (SI):", String.format(Locale.US, "%.1f у.е.", avgSi), "Индекс напряжения регуляторных систем");
            drawMetricRow(canvas1, 151, "Энтропия (SampEn):", String.format(Locale.US, "%.2f", avgSampEn), "Хаотичность и сложность регуляции");
            drawMetricRow(canvas1, 164, "DFA alpha1:", String.format(Locale.US, "%.2f", avgDfa), "Фрактальная корреляция (самоподобие)");
            drawMetricRow(canvas1, 177, "RMSSD (мск):", String.format(Locale.US, "%.1f", avgRmssd), "Норма: 20-100 (Вагусный тонус)");
            drawMetricRow(canvas1, 190, "SDNN (мск):", String.format(Locale.US, "%.1f", avgSdnn), "Общая вариабельность ритма");
            drawMetricRow(canvas1, 203, "0_mod_LF/HF:", String.format(Locale.US, "%.2f", zeroModLfHf), "Среднее LF/HF без модуляции (с учётом PSTI)");
            drawMetricRow(canvas1, 216, "max_LF/HF:", String.format(Locale.US, "%.2f", maxLfHf), "Макс. LF/HF в переходах фазы (иначе за сессию)");
            drawMetricRow(canvas1, 229, "Общая мощность (TP):", String.format(Locale.US, "%.0f ms²", avgTp), "Суммарный вегетативный резерв");
            drawMetricRow(canvas1, 242, "SpO2 (Med/Min/Max):", spo2Summary, "Единый срез оксигенации по сессии");

            // Единый источник статуса блока 1 и заключения блока 7
            ClinicalConclusionBuilder.ConclusionResult resolvedConclusion = precomputedConclusion;
            if (resolvedConclusion == null) {
                ClinicalConclusionBuilder.SessionSummaryMetrics fallbackMetrics =
                        (computedReportData != null && computedReportData.summaryMetrics != null)
                                ? computedReportData.summaryMetrics
                                : new ClinicalConclusionBuilder.SessionSummaryMetrics(
                                        avgRmssd,
                                        avgSdnn,
                                        avgSi,
                                        avgLfHf,
                                        iaPercent,
                                        avgTp,
                                        avgSampEn,
                                        avgDfa,
                                        pstiScore,
                                        validCount
                                );
                resolvedConclusion = ClinicalConclusionBuilder.build(fallbackMetrics, null);
            }
            final String statusTitle = resolvedConclusion.title;
            final String statusDesc = resolvedConclusion.description;
            final int statusColor = Color.parseColor(resolvedConclusion.colorHex);

            // Строка статуса состояния в рамке — в нижней части блока 1 без заголовка
            int markerTop = 249;
            int markerBottom = markerTop + 18;
            fillPaint.setColor(Color.parseColor("#F8FAFC"));
            canvas1.drawRect(MARGIN, markerTop, PAGE_WIDTH - MARGIN, markerBottom, fillPaint);
            strokePaint.setColor(statusColor);
            strokePaint.setStrokeWidth(1f);
            canvas1.drawRect(MARGIN, markerTop, PAGE_WIDTH - MARGIN, markerBottom, strokePaint);

            TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            titlePaint.setTextSize(8.8f);
            titlePaint.setFakeBoldText(true);
            titlePaint.setColor(statusColor);

            canvas1.save();
            canvas1.translate(MARGIN + 8, markerTop + 3);
            StaticLayout.Builder.obtain(statusTitle, 0, statusTitle.length(), titlePaint, PAGE_WIDTH - 2 * MARGIN - 16)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build().draw(canvas1);
            canvas1.restore();

            List<HrvSnapshotEntity> dumpSnapshots = new ArrayList<>();
            for (HrvSnapshotEntity s : orderedSlices) {
                if (s.isMacroDump()) {
                    dumpSnapshots.add(s);
                }
            }

            List<DataPoint> allPoints = new ArrayList<>();
            if (trainingDataPoints != null) allPoints.addAll(trainingDataPoints);
            if (testDataPoints != null) allPoints.addAll(testDataPoints);

            // Фиксированная высота блока 4 (SpO2: 36, HR: 72 + заголовок/строка/отступы)
            int bottomLimit = PAGE_HEIGHT - MARGIN;
            int block4Height = !dumpSnapshots.isEmpty() ? 156 : 0;
            int block4Top = bottomLimit - block4Height;

            // Блоки 2 и 3 занимают всё свободное пространство между блоком 1 и блоком 4
            int blocksAreaTop = markerBottom + 7;
            int blocksAreaBottom = !dumpSnapshots.isEmpty() ? (block4Top - 8) : bottomLimit;
            int blocksAreaHeight = Math.max(140, blocksAreaBottom - blocksAreaTop);
            int gapBetween2And3 = 8;
            int block2Height = (blocksAreaHeight - gapBetween2And3) / 2;
            int block3Top = blocksAreaTop + block2Height + gapBetween2And3;
            int block3Height = Math.max(60, blocksAreaBottom - block3Top);

            // Блок 2: Динамика RtQl и PSTI по сессиям
            textPaint.setColor(Color.parseColor("#0F172A"));
            textPaint.setTextSize(10.5f);
            textPaint.setFakeBoldText(true);
            canvas1.drawText("2. Динамика RtQl и PSTI по сессиям", MARGIN, blocksAreaTop + 10, textPaint);

            int currentY = blocksAreaTop + 16;
            int block2GridAvailableHeight = Math.max(50, (blocksAreaTop + block2Height) - currentY);

            int pstiCount = (pstiHistory != null) ? pstiHistory.size() : 0;
            int rtQlCount = (rtQlHistory != null) ? rtQlHistory.size() : 0;
            int totalSessions = Math.max(pstiCount, rtQlCount);

            if (totalSessions == 0) {
                textPaint.setTextSize(9.0f);
                textPaint.setFakeBoldText(false);
                textPaint.setColor(Color.parseColor("#64748B"));
                canvas1.drawText("Нет данных RtQl и PSTI по предшествующим сессиям.", MARGIN, currentY + 14, textPaint);
            } else {
                int itemsPerRow = 15;
                int rowsCount = (int) Math.ceil((double) totalSessions / itemsPerRow);
                int rowGap = 5;
                int rowHeight = Math.max(46, (block2GridAvailableHeight - (rowsCount - 1) * rowGap) / Math.max(1, rowsCount));

                for (int r = 0; r < rowsCount; r++) {
                    if (currentY + rowHeight > blocksAreaTop + block2Height) {
                        break;
                    }
                    int subStart = r * itemsPerRow;
                    int subEnd = Math.min(subStart + itemsPerRow, totalSessions);

                    List<Double> subRtQl = (rtQlHistory != null && subStart < rtQlHistory.size())
                            ? rtQlHistory.subList(subStart, Math.min(subEnd, rtQlHistory.size()))
                            : Collections.emptyList();
                    List<Double> subPsti = (pstiHistory != null && subStart < pstiHistory.size())
                            ? pstiHistory.subList(subStart, Math.min(subEnd, pstiHistory.size()))
                            : Collections.emptyList();

                    String title = String.format(
                            Locale.US,
                            "Сессии %d - %d | RtQl (розовый, макс. 5) | PSTI (рост=зел, равно=син, спад=кр)",
                            subStart + 1,
                            subEnd
                    );

                    drawRtQlPstiPairedGridRow(
                            canvas1,
                            subRtQl,
                            subPsti,
                            pstiHistory,
                            subStart,
                            MARGIN,
                            currentY,
                            PAGE_WIDTH - 2 * MARGIN,
                            rowHeight,
                            title
                    );
                    currentY += rowHeight + rowGap;
                }
            }

            // Блок 3: Гистограмма RR-интервалов за сессию
            textPaint.setColor(Color.parseColor("#0F172A"));
            textPaint.setTextSize(10.5f);
            textPaint.setFakeBoldText(true);
            canvas1.drawText("3. Гистограмма RR-интервалов за сессию", MARGIN, block3Top + 10, textPaint);

            int captionHeight = 14;
            int histTop = block3Top + 16;
            int histHeight = Math.max(54, (block3Top + block3Height) - histTop - captionHeight);
            drawHistogram(canvas1, rawRrList, MARGIN, histTop, PAGE_WIDTH - 2 * MARGIN, histHeight,
                    Color.parseColor("#DC2626"), "Распределение RR-интервалов (мс)");

            TextPaint histExpPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            histExpPaint.setTextSize(7.2f);
            histExpPaint.setColor(Color.parseColor("#334155"));
            String histLine = "Ширина и форма: широкое основание — высокая вариабельность; узкий пик — ригидность.";
            canvas1.drawText(histLine, MARGIN, histTop + histHeight + 11, histExpPaint);

            // Первый график тренировочной сессии (дамп #1) на странице 1 — без изменения высоты графиков
            int nextDumpIndexToRender = 0;
            if (!dumpSnapshots.isEmpty()) {
                textPaint.setColor(Color.parseColor("#0F172A"));
                textPaint.setTextSize(10.5f);
                textPaint.setFakeBoldText(true);
                canvas1.drawText("4. Динамика SpO2 и ЧСС по дампам сессии (макро-уровень)", MARGIN, block4Top + 10, textPaint);

                HrvSnapshotEntity snapshot0 = dumpSnapshots.get(0);
                long dumpEndTime0 = snapshot0.getTimestamp();
                long dumpStartTime0 = safeStartTime > 0 ? safeStartTime : (dumpEndTime0 - 300000L);
                if (dumpStartTime0 > dumpEndTime0) {
                    dumpStartTime0 = dumpEndTime0;
                }

                List<DataPoint> dumpPoints0 = new ArrayList<>();
                for (DataPoint dp : allPoints) {
                    long dpTime = dp.getTimestamp();
                    if (dpTime >= dumpStartTime0 && dpTime <= dumpEndTime0) {
                        dumpPoints0.add(dp);
                    }
                }

                String phaseStr0 = snapshot0.isPstiPhase() ? "Тест PSTI" : "Тренировка";
                String headerTitle0 = snapshot0.isPstiPhase()
                        ? String.format(Locale.US, "Дамп #%d (Тест PSTI) | %s | Фаза: %s",
                                snapshot0.getDumpIndex(), workoutMode, phaseStr0)
                        : String.format(Locale.US, "Дамп #%d (Тренировка) | Блок %d/%d | %s | Фаза: %s",
                                snapshot0.getDumpIndex(), snapshot0.getBlockNumber(), trainingTargetX, workoutMode, phaseStr0);

                int chartY0 = block4Top + 16;
                drawOxygenationChart(canvas1, dumpPoints0, MARGIN, chartY0, PAGE_WIDTH - 2 * MARGIN, 36,
                        Color.parseColor("#0284C7"), headerTitle0 + " — SpO2 (%)", dumpStartTime0, dumpEndTime0);
                chartY0 += 40;

                drawHeartRateChart(canvas1, dumpPoints0, MARGIN, chartY0, PAGE_WIDTH - 2 * MARGIN, 72,
                        Color.parseColor("#10B981"), "ЧСС (HR, уд/мин)", dumpStartTime0, dumpEndTime0);
                chartY0 += 82;

                SimpleDateFormat timeFmt0 = new SimpleDateFormat("HH:mm:ss", Locale.US);
                double lf0 = snapshot0.getLfPower();
                double hf0 = snapshot0.getHfPower();
                double lfHfVal0 = (lf0 + hf0 > 0) ? (2.0 * lf0 / (lf0 + hf0)) : snapshot0.getLfHfRatio();
                double iaPct0 = Math.max(0.0, Math.min(100.0, (lfHfVal0 - 1.0) * 100.0));
                float modSec0 = snapshot0.getModulationSec() > 0 ? snapshot0.getModulationSec() : 10.0f;

                String snapshotLine0 = String.format(Locale.US,
                        "[%s] RMSSD:%.1f | SDNN:%.1f | SI:%.1f | IA:%.0f%% | LF/HF:%.2f | TP:%.0f | SampEn:%.2f | DFA:%.2f | T:%.1fс",
                        timeFmt0.format(new Date(snapshot0.getTimestamp())), snapshot0.getRmssd(), snapshot0.getSdnn(),
                        snapshot0.getBaevskySi(), iaPct0, snapshot0.getLfHfRatio(), snapshot0.getTotalPower(),
                        snapshot0.getSampleEntropy(), snapshot0.getDfaAlpha1(), modSec0);

                fillPaint.setColor(Color.parseColor("#F1F5F9"));
                canvas1.drawRect(MARGIN, chartY0, PAGE_WIDTH - MARGIN, chartY0 + 13, fillPaint);

                textPaint.setTextSize(7.3f);
                textPaint.setFakeBoldText(true);
                textPaint.setColor(Color.parseColor("#0F172A"));
                canvas1.drawText(snapshotLine0, MARGIN + 4, chartY0 + 9, textPaint);

                nextDumpIndexToRender = 1;
            }

            // Остальные дампы блока 4 — с новой страницы
            if (nextDumpIndexToRender < dumpSnapshots.size()) {
                document.finishPage(page1);
                PdfDocument.PageInfo pageInfoMacro = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
                page1 = document.startPage(pageInfoMacro);
                canvas1 = page1.getCanvas();
                canvas1.drawColor(Color.WHITE);
                currentY = 40;

                textPaint.setColor(Color.parseColor("#0F172A"));
                textPaint.setTextSize(11f);
                textPaint.setFakeBoldText(true);
                canvas1.drawText("4. Динамика SpO2 и ЧСС по дампам сессии (продолжение)", MARGIN, currentY, textPaint);
                currentY += 15;

                for (int d = nextDumpIndexToRender; d < dumpSnapshots.size(); d++) {
                    if (currentY + 225 > PAGE_HEIGHT - MARGIN) {
                        document.finishPage(page1);
                        PdfDocument.PageInfo pageInfoN = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
                        page1 = document.startPage(pageInfoN);
                        canvas1 = page1.getCanvas();
                        canvas1.drawColor(Color.WHITE);
                        currentY = 45;
                    }

                    HrvSnapshotEntity snapshot = dumpSnapshots.get(d);

                    int dumpIdx = snapshot.getDumpIndex();
                    boolean isPstiPhase = snapshot.isPstiPhase();
                    int blockNumber = snapshot.getBlockNumber();
                    String phaseStr = isPstiPhase ? "Тест PSTI" : "Тренировка";

                    long dumpEndTime = snapshot.getTimestamp();
                    long dumpStartTime = (d > 0)
                            ? dumpSnapshots.get(d - 1).getTimestamp()
                            : (safeStartTime > 0 ? safeStartTime : (dumpEndTime - 300000L));
                    if (dumpStartTime > dumpEndTime) {
                        dumpStartTime = dumpEndTime;
                    }

                    List<DataPoint> dumpPoints = new ArrayList<>();
                    for (DataPoint dp : allPoints) {
                        long dpTime = dp.getTimestamp();
                        if (dpTime >= dumpStartTime && dpTime <= dumpEndTime) {
                            dumpPoints.add(dp);
                        }
                    }

                    String headerTitle = isPstiPhase
                            ? String.format(Locale.US, "Дамп #%d (Тест PSTI) | %s | Фаза: %s",
                                    dumpIdx, workoutMode, phaseStr)
                            : String.format(Locale.US, "Дамп #%d (Тренировка) | Блок %d/%d | %s | Фаза: %s",
                                    dumpIdx, blockNumber, trainingTargetX, workoutMode, phaseStr);

                    drawOxygenationChart(canvas1, dumpPoints, MARGIN, currentY, PAGE_WIDTH - 2 * MARGIN, 45, Color.parseColor("#0284C7"), headerTitle + " — SpO2 (%)", dumpStartTime, dumpEndTime);
                    currentY += 50;

                    drawHeartRateChart(canvas1, dumpPoints, MARGIN, currentY, PAGE_WIDTH - 2 * MARGIN, 90, Color.parseColor("#10B981"), "ЧСС (HR, уд/мин)", dumpStartTime, dumpEndTime);
                    currentY += 105;

                    SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
                    double lf = snapshot.getLfPower();
                    double hf = snapshot.getHfPower();
                    double lfHfVal = (lf + hf > 0) ? (2.0 * lf / (lf + hf)) : snapshot.getLfHfRatio();
                    double iaPct = Math.max(0.0, Math.min(100.0, (lfHfVal - 1.0) * 100.0));
                    float modSec = snapshot.getModulationSec() > 0 ? snapshot.getModulationSec() : 10.0f;

                    String snapshotLine = String.format(Locale.US,
                            "[%s] RMSSD:%.1f | SDNN:%.1f | SI:%.1f | IA:%.0f%% | LF/HF:%.2f | TP:%.0f | SampEn:%.2f | DFA:%.2f | T:%.1fс",
                            timeFmt.format(new Date(snapshot.getTimestamp())), snapshot.getRmssd(), snapshot.getSdnn(),
                            snapshot.getBaevskySi(), iaPct, snapshot.getLfHfRatio(), snapshot.getTotalPower(),
                            snapshot.getSampleEntropy(), snapshot.getDfaAlpha1(), modSec);

                    fillPaint.setColor(Color.parseColor("#F1F5F9"));
                    canvas1.drawRect(MARGIN, currentY, PAGE_WIDTH - MARGIN, currentY + 14, fillPaint);

                    textPaint.setTextSize(7.5f);
                    textPaint.setFakeBoldText(true);
                    textPaint.setColor(Color.parseColor("#0F172A"));
                    canvas1.drawText(snapshotLine, MARGIN + 4, currentY + 10, textPaint);
                    currentY += 20;
                }
            }

            document.finishPage(page1);

            PdfDocument.PageInfo pageInfoPoincare = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
            PdfDocument.Page pagePoincare = document.startPage(pageInfoPoincare);
            Canvas canvasPoincare = pagePoincare.getCanvas();
            canvasPoincare.drawColor(Color.WHITE);

            textPaint.setColor(Color.parseColor("#0F172A"));
            textPaint.setTextSize(11f);
            textPaint.setFakeBoldText(true);
            canvasPoincare.drawText("5. Скатертограмма Пуанкаре и анализ геометрии", MARGIN, 36, textPaint);

            int plotHeight = 295;
            int currentPoincareY = 52;

            textPaint.setTextSize(10f);
            textPaint.setFakeBoldText(true);
            textPaint.setColor(Color.parseColor("#0F172A"));
            String titleTraining = "Тренировка";
            float tw1 = textPaint.measureText(titleTraining);
            canvasPoincare.drawText(titleTraining, (PAGE_WIDTH - tw1) / 2f, currentPoincareY, textPaint);
            currentPoincareY += 8;

            drawPoincarePlot(canvasPoincare, trainingRrList, MARGIN, currentPoincareY, PAGE_WIDTH - 2 * MARGIN, plotHeight);
            currentPoincareY += plotHeight + 20;

            String titlePsti = "Тест PSTI";
            float tw2 = textPaint.measureText(titlePsti);
            canvasPoincare.drawText(titlePsti, (PAGE_WIDTH - tw2) / 2f, currentPoincareY, textPaint);
            currentPoincareY += 8;

            drawPoincarePlot(canvasPoincare, testRrList, MARGIN, currentPoincareY, PAGE_WIDTH - 2 * MARGIN, plotHeight);
            currentPoincareY += plotHeight + 15;

            textPaint.setTextSize(9.5f);
            textPaint.setFakeBoldText(true);
            canvasPoincare.drawText("Расшифровка показателей Пуанкаре:", MARGIN, currentPoincareY, textPaint);
            currentPoincareY += 11;

            TextPaint poincareDescPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            poincareDescPaint.setTextSize(8.0f);
            poincareDescPaint.setColor(Color.parseColor("#334155"));

            String singlePoincareDesc = "Каждый удар сердца сравнивается с предыдущим. Точки образуют «облако», показывающее общую стабильность ритма. Цветовой градиент отражает смену фаз от серовато-голубых точек в начале сеанса до насыщенных темно-синих во время активных фаз теста. SD1 (поперечная ось) отвечает за короткие интервалы и парасимпатический тонус, а SD2 (продольная ось) характеризует долгосрочные резервы и общую стабильность регуляции.";

            canvasPoincare.save();
            canvasPoincare.translate(MARGIN, currentPoincareY);
            StaticLayout.Builder.obtain(singlePoincareDesc, 0, singlePoincareDesc.length(), poincareDescPaint, PAGE_WIDTH - 2 * MARGIN)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build().draw(canvasPoincare);
            canvasPoincare.restore();

            document.finishPage(pagePoincare);

            SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss", Locale.US);
            int rowsPerPage = 21;
            int totalLogSnapshots = logSnapshots.size();

            TextPaint logLegendPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            logLegendPaint.setTextSize(7.2f);
            logLegendPaint.setColor(Color.parseColor("#475569"));
            String logLegendText = "Легенда: серый фон — RMSSD < 10 мс; голубой фон — режим без модуляции; голубой градиент — дыхание 1/2; розовый фон — проскок фазы.";

            List<Double> cumulativeEmaSeries = new ArrayList<>();
            int cumulativeMicroTransitions = 0;
            int prevPolarity = 0;
            int snapshotIdx = 0;

            PdfDocument.Page lastLogPage = null;
            Canvas lastLogCanvas = null;
            int lastLogBottomY = 0;

            while (snapshotIdx < totalLogSnapshots) {
                if (lastLogPage != null) {
                    document.finishPage(lastLogPage);
                }
                PdfDocument.PageInfo pageInfoN = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
                PdfDocument.Page pageN = document.startPage(pageInfoN);
                Canvas canvasN = pageN.getCanvas();
                canvasN.drawColor(Color.WHITE);

                textPaint.setColor(Color.parseColor("#0F172A"));
                textPaint.setTextSize(11f);
                textPaint.setFakeBoldText(true);
                canvasN.drawText("6. Хронологический лог сессии (Микро-срезы и тест PSTI)", MARGIN, 40, textPaint);

                canvasN.save();
                canvasN.translate(MARGIN, 45);
                StaticLayout.Builder.obtain(logLegendText, 0, logLegendText.length(), logLegendPaint, PAGE_WIDTH - 2 * MARGIN)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL).build().draw(canvasN);
                canvasN.restore();

                int startY = 72;
                textPaint.setTextSize(7.8f);
                textPaint.setFakeBoldText(true);
                textPaint.setColor(Color.parseColor("#0F172A"));

                // Уплотнённая сетка колонок в пределах MARGIN..PAGE_WIDTH-MARGIN (40..555)
                canvasN.drawText("Время", MARGIN, startY, textPaint);
                canvasN.drawText("RMSSD", MARGIN + 38, startY, textPaint);
                canvasN.drawText("SDNN", MARGIN + 70, startY, textPaint);
                canvasN.drawText("SI", MARGIN + 100, startY, textPaint);
                canvasN.drawText("IA", MARGIN + 128, startY, textPaint);
                canvasN.drawText("PhM", MARGIN + 156, startY, textPaint);
                canvasN.drawText("LF/HF", MARGIN + 186, startY, textPaint);
                canvasN.drawText("TP", MARGIN + 220, startY, textPaint);
                canvasN.drawText("CTp/CTd", MARGIN + 254, startY, textPaint);
                canvasN.drawText("nRtQl", MARGIN + 324, startY, textPaint);
                canvasN.drawText("RtRt", MARGIN + 362, startY, textPaint);
                canvasN.drawText("Модуляция", MARGIN + 412, startY, textPaint);

                strokePaint.setColor(Color.parseColor("#CBD5E1"));
                strokePaint.setStrokeWidth(1f);
                canvasN.drawLine(MARGIN, startY + 4, PAGE_WIDTH - MARGIN, startY + 4, strokePaint);

                textPaint.setColor(Color.parseColor("#1E293B"));
                textPaint.setFakeBoldText(false);

                int currentYLog = startY + 20;
                int rowsOnPage = 0;

                while (snapshotIdx < totalLogSnapshots && rowsOnPage < rowsPerPage) {
                    if (currentYLog + 18 > PAGE_HEIGHT - MARGIN) {
                        break;
                    }

                    HrvSnapshotEntity s = logSnapshots.get(snapshotIdx);
                    boolean isPstiPhase = s.isPstiPhase();
                    boolean isWithoutModRow = isPstiPhase || s.isWithoutModulation();
                    boolean isPhaseSlip = (snapshotIdx < phaseSlipRows.length) && phaseSlipRows[snapshotIdx];

                    boolean isPhaseChanged = (snapshotIdx == 0) || (logSnapshots.get(snapshotIdx - 1).isPstiPhase() != isPstiPhase);
                    boolean isNewPageStart = (rowsOnPage == 0);

                    if (isPhaseChanged || isNewPageStart) {
                        if (currentYLog + 18 > PAGE_HEIGHT - MARGIN) {
                            break;
                        }
                        fillPaint.setColor(Color.parseColor("#E2E8F0"));
                        canvasN.drawRect(MARGIN, currentYLog - 10, PAGE_WIDTH - MARGIN, currentYLog + 4, fillPaint);

                        textPaint.setTextSize(8.0f);
                        textPaint.setFakeBoldText(true);
                        textPaint.setColor(Color.parseColor("#0F172A"));

                        String centerTitleText = (isPstiPhase ? "Тест PSTI (Итоговый макро-дамп)" : "Тренировка (Микро-срезы)") + " — " + workoutMode;

                        float textWidth = textPaint.measureText(centerTitleText);
                        float centerX = MARGIN + (PAGE_WIDTH - 2 * MARGIN - textWidth) / 2f;
                        canvasN.drawText(centerTitleText, centerX, currentYLog, textPaint);

                        currentYLog += 16;
                        textPaint.setFakeBoldText(false);
                    }

                    if (currentYLog + 18 > PAGE_HEIGHT - MARGIN) {
                        break;
                    }

                    float modSec = s.getModulationSec() > 0 ? s.getModulationSec() : 10.0f;
                    String ratioLabel = isPstiPhase ? "--" : ("1/2".equals(s.getBreathRatio()) ? "1/2" : "1/1");
                    float rowTop = currentYLog - 8f;
                    float rowBottom = currentYLog + 6f;

                    if (s.getRmssd() < 10.0) {
                        fillPaint.setColor(Color.parseColor("#E5E7EB"));
                        canvasN.drawRect(MARGIN, rowTop, PAGE_WIDTH - MARGIN, rowBottom, fillPaint);
                    } else if (isWithoutModRow) {
                        fillPaint.setColor(Color.parseColor("#DBEAFE"));
                        canvasN.drawRect(MARGIN, rowTop, PAGE_WIDTH - MARGIN, rowBottom, fillPaint);
                    } else if (isPhaseSlip) {
                        fillPaint.setColor(Color.parseColor("#FCE7F3"));
                        canvasN.drawRect(MARGIN, rowTop, PAGE_WIDTH - MARGIN, rowBottom, fillPaint);
                    } else if ("1/2".equals(ratioLabel)) {
                        LinearGradient ratio1of2Gradient = new LinearGradient(
                                MARGIN,
                                rowTop,
                                PAGE_WIDTH - MARGIN,
                                rowBottom,
                                Color.parseColor("#E0F2FE"),
                                Color.parseColor("#BAE6FD"),
                                Shader.TileMode.CLAMP
                        );
                        Shader previousShader = fillPaint.getShader();
                        fillPaint.setShader(ratio1of2Gradient);
                        canvasN.drawRect(MARGIN, rowTop, PAGE_WIDTH - MARGIN, rowBottom, fillPaint);
                        fillPaint.setShader(previousShader);
                    }

                    double lf = s.getLfPower();
                    double hf = s.getHfPower();
                    double logLfHf = (lf + hf > 0) ? (2.0 * lf / (lf + hf)) : s.getLfHfRatio();
                    if (logLfHf < 0) logLfHf = 0;
                    if (logLfHf > 2.0) logLfHf = 2.0;

                    double iaPct = Math.max(0.0, Math.min(100.0, (logLfHf - 1.0) * 100.0));

                    double emaVal = s.getEma();
                    if (!Double.isNaN(emaVal) && !Double.isInfinite(emaVal)) {
                        cumulativeEmaSeries.add(emaVal);
                    }

                    String ctPairText;
                    String nRtQlText;
                    String rtRtText;
                    if (isPstiPhase) {
                        ctPairText = "--/--";
                        nRtQlText = "--";
                        rtRtText = "--";
                    } else {
                        double ctp = s.getCtp();
                        double ctd = s.getCtd();
                        boolean hasCtp = !Double.isNaN(ctp) && !Double.isInfinite(ctp);
                        boolean hasCtd = !Double.isNaN(ctd) && !Double.isInfinite(ctd);
                        if (hasCtp && hasCtd) {
                            ctPairText = String.format(Locale.US, "%+.2f/%+.2f", ctp, ctd);
                        } else if (hasCtp) {
                            ctPairText = String.format(Locale.US, "%+.2f/--", ctp);
                        } else if (hasCtd) {
                            ctPairText = String.format(Locale.US, "--/%+.2f", ctd);
                        } else {
                            ctPairText = "--/--";
                        }

                        int pol = s.isWithoutModulation() ? 0 : resolveCtPolarity(ctp, ctd);
                        if (pol != 0 && prevPolarity != 0 && pol != prevPolarity) {
                            cumulativeMicroTransitions++;
                        }
                        if (pol != 0) {
                            prevPolarity = pol;
                        }
                        nRtQlText = String.valueOf(cumulativeMicroTransitions);

                        if (cumulativeEmaSeries.isEmpty()) {
                            rtRtText = "--";
                        } else {
                            double rawRtRt = HrvCalculator.calculateRetentionRatePct(
                                    cumulativeEmaSeries,
                                    HrvCalculator.DEFAULT_RETENTION_THRESHOLD
                            );
                            rtRtText = formatRtRt(rawRtRt);
                        }
                    }

                    canvasN.drawText(timeFormat.format(new Date(s.getTimestamp())), MARGIN, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.1f", s.getRmssd()), MARGIN + 38, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.1f", s.getSdnn()), MARGIN + 70, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.1f", s.getBaevskySi()), MARGIN + 100, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.0f%%", iaPct), MARGIN + 128, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.2f", s.getPhim()), MARGIN + 156, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.2f", s.getLfHfRatio()), MARGIN + 186, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.0f", s.getTotalPower()), MARGIN + 220, currentYLog, textPaint);
                    canvasN.drawText(ctPairText, MARGIN + 254, currentYLog, textPaint);
                    canvasN.drawText(nRtQlText, MARGIN + 324, currentYLog, textPaint);
                    canvasN.drawText(rtRtText, MARGIN + 362, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.1f с (%s)", modSec, ratioLabel), MARGIN + 412, currentYLog, textPaint);

                    currentYLog += 18;
                    rowsOnPage++;
                    snapshotIdx++;
                }

                lastLogPage = pageN;
                lastLogCanvas = canvasN;
                lastLogBottomY = currentYLog;
            }

            // Блок 7: Итоговое клиническое заключение (встраивается на последнюю страницу лога при наличии места)
            final int conclusionBlockHeight = 112;
            Canvas canvasConclusion;
            PdfDocument.Page pageConclusion = null;
            int conclusionTopY;

            if (lastLogPage != null && lastLogCanvas != null && (lastLogBottomY + conclusionBlockHeight <= PAGE_HEIGHT - MARGIN)) {
                canvasConclusion = lastLogCanvas;
                conclusionTopY = lastLogBottomY + 14;
            } else {
                if (lastLogPage != null) {
                    document.finishPage(lastLogPage);
                    lastLogPage = null;
                }
                PdfDocument.PageInfo pageInfoConclusion = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
                pageConclusion = document.startPage(pageInfoConclusion);
                canvasConclusion = pageConclusion.getCanvas();
                canvasConclusion.drawColor(Color.WHITE);
                conclusionTopY = 40;
            }

            textPaint.setColor(Color.parseColor("#0F172A"));
            textPaint.setTextSize(12f);
            textPaint.setFakeBoldText(true);
            canvasConclusion.drawText("7. Итоговое клиническое заключение", MARGIN, conclusionTopY, textPaint);

            int boxTop = conclusionTopY + 14;
            int boxBottom = boxTop + 96;
            fillPaint.setColor(Color.parseColor("#F8FAFC"));
            canvasConclusion.drawRect(MARGIN, boxTop, PAGE_WIDTH - MARGIN, boxBottom, fillPaint);
            strokePaint.setColor(statusColor);
            strokePaint.setStrokeWidth(1.2f);
            canvasConclusion.drawRect(MARGIN, boxTop, PAGE_WIDTH - MARGIN, boxBottom, strokePaint);

            titlePaint.setColor(statusColor);
            canvasConclusion.save();
            canvasConclusion.translate(MARGIN + 12, boxTop + 8);
            StaticLayout.Builder.obtain(statusTitle, 0, statusTitle.length(), titlePaint, PAGE_WIDTH - 2 * MARGIN - 24)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build().draw(canvasConclusion);
            canvasConclusion.restore();

            TextPaint conclusionDescPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            conclusionDescPaint.setTextSize(9.5f);
            conclusionDescPaint.setColor(Color.parseColor("#1E293B"));
            canvasConclusion.save();
            canvasConclusion.translate(MARGIN + 12, boxTop + 30);
            StaticLayout.Builder.obtain(statusDesc, 0, statusDesc.length(), conclusionDescPaint, PAGE_WIDTH - 2 * MARGIN - 24)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build().draw(canvasConclusion);
            canvasConclusion.restore();

            if (pageConclusion != null) {
                document.finishPage(pageConclusion);
            } else if (lastLogPage != null) {
                document.finishPage(lastLogPage);
            }

            if (DEBUG) {
                Log.d(TAG, String.format(Locale.US, "[PDF_EXPORTER] Сформирован отчёт: срезов в логе=%d",
                        totalLogSnapshots));
            }

            String fileName = "HRV_Report_" + System.currentTimeMillis() + ".pdf";
            File targetDir;
            if (customDirPath != null && !customDirPath.isEmpty()) {
                targetDir = new File(customDirPath);
            } else {
                targetDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
            }
            if (!targetDir.exists()) targetDir.mkdirs();

            File pdfFile = new File(targetDir, fileName);
            try (FileOutputStream fos = new FileOutputStream(pdfFile)) {
                document.writeTo(fos);
            }
            document.close();

            File internalDir = context.getExternalFilesDir(null);
            if (internalDir != null) {
                if (!internalDir.exists()) internalDir.mkdirs();
                File internalFile = new File(internalDir, fileName);
                copyFile(pdfFile, internalFile);
            }

            if (callback != null) {
                callback.onSuccess(pdfFile.getAbsolutePath(), fileName);
            }

        } catch (IOException e) {
            document.close();
            if (callback != null) {
                callback.onError(e.getMessage());
            }
        }
    }

    private static List<HrvSnapshotEntity> orderSlicesByDumpIndexAndTime(List<HrvSnapshotEntity> source) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }
        List<HrvSnapshotEntity> sorted = new ArrayList<>(source);
        Collections.sort(sorted, new Comparator<HrvSnapshotEntity>() {
            @Override
            public int compare(HrvSnapshotEntity a, HrvSnapshotEntity b) {
                if (a == b) return 0;
                if (a == null) return 1;
                if (b == null) return -1;
                int dumpCmp = Integer.compare(a.getDumpIndex(), b.getDumpIndex());
                if (dumpCmp != 0) {
                    return dumpCmp;
                }
                return Long.compare(a.getTimestamp(), b.getTimestamp());
            }
        });

        Map<Integer, List<HrvSnapshotEntity>> grouped = new LinkedHashMap<>();
        for (HrvSnapshotEntity item : sorted) {
            if (item == null) continue;
            int idx = item.getDumpIndex();
            List<HrvSnapshotEntity> bucket = grouped.get(idx);
            if (bucket == null) {
                bucket = new ArrayList<>();
                grouped.put(idx, bucket);
            }
            bucket.add(item);
        }

        List<HrvSnapshotEntity> result = new ArrayList<>(sorted.size());
        for (List<HrvSnapshotEntity> bucket : grouped.values()) {
            result.addAll(bucket);
        }
        return result;
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[4096];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
        }
    }

    private static void drawMetricRow(Canvas canvas, int y, String label, String val, String desc) {
        Paint rowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        rowPaint.setTextSize(10f);

        rowPaint.setColor(Color.parseColor("#334155"));
        rowPaint.setFakeBoldText(false);
        canvas.drawText(label, MARGIN, y, rowPaint);

        rowPaint.setColor(Color.parseColor("#0F172A"));
        rowPaint.setFakeBoldText(true);
        canvas.drawText(val, MARGIN + 160, y, rowPaint);

        rowPaint.setFakeBoldText(false);
        rowPaint.setColor(Color.parseColor("#64748B"));
        canvas.drawText(desc, MARGIN + 260, y, rowPaint);
    }

    private static void drawRtQlPstiPairedGridRow(
            Canvas canvas,
            List<Double> subRtQl,
            List<Double> subPsti,
            List<Double> fullPstiHistory,
            int globalStartIndex,
            int left,
            int top,
            int width,
            int height,
            String title
    ) {
        Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fillPaint.setStyle(Paint.Style.FILL);

        Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokePaint.setStyle(Paint.Style.STROKE);

        fillPaint.setColor(Color.parseColor("#F8FAFC"));
        canvas.drawRect(left, top, left + width, top + height, fillPaint);

        strokePaint.setColor(Color.parseColor("#CBD5E1"));
        strokePaint.setStrokeWidth(1f);
        canvas.drawRect(left, top, left + width, top + height, strokePaint);

        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(Color.parseColor("#0F172A"));
        textPaint.setTextSize(8.0f);
        textPaint.setFakeBoldText(true);
        canvas.drawText(title, left + 8, top + 12, textPaint);

        int count = Math.max(
                subRtQl != null ? subRtQl.size() : 0,
                subPsti != null ? subPsti.size() : 0
        );
        if (count == 0) return;

        // 1 макро-дамп = 300 RR = 6 микросрезов по 50 RR -> максимум 5 переходов полярности
        final double RTQL_MAX_TRANSITIONS_PER_DUMP = 5.0;
        final double PSTI_MAX_VAL = 100.0;

        int plotLeft = left + 10;
        int plotTop = top + 18;
        int plotWidth = width - 20;
        int plotHeight = height - 34;

        float slotW = (float) plotWidth / 15f;
        float gapOuter = 2.0f;
        float gapInner = 1.0f;

        Paint valPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        valPaint.setTextSize(5.8f);
        valPaint.setColor(Color.parseColor("#334155"));

        for (int i = 0; i < count; i++) {
            float slotLeft = plotLeft + i * slotW + gapOuter;
            float slotRight = plotLeft + (i + 1) * slotW - gapOuter;
            float barW = Math.max(1.5f, (slotRight - slotLeft - gapInner) / 2.0f);
            float baseY = plotTop + plotHeight;

            // Левый столбец: RtQl (розовый, шкала 0..5 -> 1.0 = 20%, 2.0 = 40%, ..., 5.0 = 100%)
            Double rtRaw = (subRtQl != null && i < subRtQl.size()) ? subRtQl.get(i) : null;
            double rtVal = (rtRaw == null || Double.isNaN(rtRaw) || Double.isInfinite(rtRaw))
                    ? 0.0
                    : Math.max(0.0, Math.min(RTQL_MAX_TRANSITIONS_PER_DUMP, rtRaw));
            float rtH = (float) ((rtVal / RTQL_MAX_TRANSITIONS_PER_DUMP) * plotHeight);
            float rtLeft = slotLeft;
            float rtRight = rtLeft + barW;

            fillPaint.setColor(Color.parseColor("#EC4899"));
            canvas.drawRect(rtLeft, baseY - rtH, rtRight, baseY, fillPaint);

            // Правый столбец: PSTI (шкала 0..100, исходная цветовая логика роста/равенства/спада)
            Double pstiRaw = (subPsti != null && i < subPsti.size()) ? subPsti.get(i) : null;
            double pstiVal = (pstiRaw == null || Double.isNaN(pstiRaw) || Double.isInfinite(pstiRaw))
                    ? 0.0
                    : Math.max(0.0, Math.min(PSTI_MAX_VAL, pstiRaw));
            float pstiH = (float) ((pstiVal / PSTI_MAX_VAL) * plotHeight);
            float pstiLeft = rtRight + gapInner;
            float pstiRight = Math.min(slotRight, pstiLeft + barW);

            int globalIdx = globalStartIndex + i;
            int pstiColor;
            if (globalIdx <= 0 || fullPstiHistory == null || globalIdx >= fullPstiHistory.size()) {
                pstiColor = Color.parseColor("#0284C7");
            } else {
                double prevVal = fullPstiHistory.get(globalIdx - 1);
                if (pstiVal > prevVal) {
                    pstiColor = Color.parseColor("#047857");
                } else if (pstiVal == prevVal) {
                    pstiColor = Color.parseColor("#0284C7");
                } else {
                    pstiColor = Color.parseColor("#DC2626");
                }
            }

            fillPaint.setColor(pstiColor);
            canvas.drawRect(pstiLeft, baseY - pstiH, pstiRight, baseY, fillPaint);

            String label = (rtRaw != null ? String.format(Locale.US, "%.1f", rtVal) : "-")
                    + "/"
                    + (pstiRaw != null ? String.format(Locale.US, "%.0f", pstiVal) : "-");
            float labelW = valPaint.measureText(label);
            float centerX = (slotLeft + slotRight) / 2.0f;
            canvas.drawText(label, centerX - labelW / 2.0f, top + height - 3, valPaint);
        }
    }

    private static void drawHistogram(Canvas canvas, List<Integer> rawRrList, int left, int top, int width, int height, int lineColor, String title) {
        Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fillPaint.setStyle(Paint.Style.FILL);

        Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokePaint.setStyle(Paint.Style.STROKE);

        fillPaint.setColor(Color.parseColor("#F8FAFC"));
        canvas.drawRect(left, top, left + width, top + height, fillPaint);

        strokePaint.setColor(Color.parseColor("#CBD5E1"));
        strokePaint.setStrokeWidth(1f);
        canvas.drawRect(left, top, left + width, top + height, strokePaint);

        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(Color.parseColor("#0F172A"));
        textPaint.setTextSize(9.0f);
        textPaint.setFakeBoldText(true);
        canvas.drawText(title, left + 8, top + 12, textPaint);

        if (rawRrList == null || rawRrList.isEmpty()) return;

        int minRr = 2000, maxRr = 400;
        for (int rr : rawRrList) {
            if (rr >= 300 && rr <= 2500) {
                if (rr < minRr) minRr = rr;
                if (rr > maxRr) maxRr = rr;
            }
        }
        if (minRr >= maxRr) {
            minRr = 600;
            maxRr = 1200;
        } else {
            minRr = (minRr / 100) * 100;
            maxRr = ((maxRr / 100) + 1) * 100;
        }

        int binCount = 35;
        int binWidth = Math.max(1, (maxRr - minRr) / binCount);
        int[] bins = new int[binCount];
        int maxFreq = 1;

        for (int rr : rawRrList) {
            int binIdx = (rr - minRr) / binWidth;
            if (binIdx >= 0 && binIdx < binCount) {
                bins[binIdx]++;
                if (bins[binIdx] > maxFreq) maxFreq = bins[binIdx];
            }
        }

        int plotLeft = left + 12;
        int plotTop = top + 18;
        int plotWidth = width - 24;
        int plotHeight = height - 28;

        fillPaint.setColor(lineColor);
        float barW = (float) plotWidth / binCount;
        for (int i = 0; i < binCount; i++) {
            float barH = ((float) bins[i] / maxFreq) * plotHeight;
            canvas.drawRect(plotLeft + i * barW, plotTop + plotHeight - barH, plotLeft + (i + 1) * barW - 1, plotTop + plotHeight, fillPaint);
        }

        Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        labelPaint.setColor(Color.parseColor("#64748B"));
        labelPaint.setTextSize(7.5f);
        canvas.drawText(minRr + " мс", plotLeft, plotTop + plotHeight + 9, labelPaint);
        canvas.drawText(maxRr + " мс", plotLeft + plotWidth - 40, plotTop + plotHeight + 9, labelPaint);
    }

    private static void drawOxygenationChart(Canvas canvas, List<DataPoint> dataPoints, int left, int top, int width, int height, int lineColor, String title, long startTime, long endTime) {
        Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fillPaint.setStyle(Paint.Style.FILL);

        Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokePaint.setStyle(Paint.Style.STROKE);

        fillPaint.setColor(Color.parseColor("#F8FAFC"));
        canvas.drawRect(left, top, left + width, top + height, fillPaint);

        strokePaint.setColor(Color.parseColor("#CBD5E1"));
        strokePaint.setStrokeWidth(1f);
        canvas.drawRect(left, top, left + width, top + height, strokePaint);

        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(Color.parseColor("#0F172A"));
        textPaint.setTextSize(8.5f);
        textPaint.setFakeBoldText(true);
        canvas.drawText(title, left + 8, top + 11, textPaint);

        int plotLeft = left + 30;
        int plotTop = top + 15;
        int plotWidth = width - 40;
        int plotHeight = height - 18;

        textPaint.setTextSize(6.5f);
        textPaint.setFakeBoldText(false);
        textPaint.setColor(Color.parseColor("#64748B"));

        strokePaint.setColor(Color.parseColor("#E2E8F0"));
        strokePaint.setStrokeWidth(0.5f);

        float[] levels = {100f, 95f, 90f, 85f};
        for (float lvl : levels) {
            float y = plotTop + ((100f - lvl) / 15.0f) * plotHeight;
            canvas.drawLine(plotLeft, y, plotLeft + plotWidth, y, strokePaint);
            canvas.drawText(String.format(Locale.US, "%.0f%%", lvl), left + 6, y + 2, textPaint);
        }

        if (dataPoints == null || dataPoints.isEmpty()) return;

        strokePaint.setColor(lineColor);
        strokePaint.setStrokeWidth(1.5f);

        Path path = new Path();
        int size = dataPoints.size();
        for (int i = 0; i < size; i++) {
            DataPoint dp = dataPoints.get(i);
            float x = plotLeft + (i / (float) Math.max(1, size - 1)) * plotWidth;
            float spo2Val = Math.max(85f, Math.min(100f, (float) dp.spo2));
            float y = plotTop + ((100f - spo2Val) / 15.0f) * plotHeight;
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        canvas.drawPath(path, strokePaint);
    }

    private static float mapHrToY(float hr, float plotTop, float plotHeight) {
        float clamped = Math.max(40f, Math.min(200f, hr));
        if (clamped <= 50f) {
            float norm = (clamped - 40f) / 10f;
            return plotTop + plotHeight - (norm * 0.15f * plotHeight);
        } else if (clamped <= 80f) {
            float norm = (clamped - 50f) / 30f;
            return plotTop + plotHeight - ((0.15f + norm * 0.70f) * plotHeight);
        } else {
            float norm = (clamped - 80f) / 120f;
            return plotTop + plotHeight - ((0.85f + norm * 0.15f) * plotHeight);
        }
    }

    private static void drawHeartRateChart(Canvas canvas, List<DataPoint> dataPoints, int left, int top, int width, int height, int lineColor, String title, long startTime, long endTime) {
        Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fillPaint.setStyle(Paint.Style.FILL);

        Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokePaint.setStyle(Paint.Style.STROKE);

        fillPaint.setColor(Color.parseColor("#F8FAFC"));
        canvas.drawRect(left, top, left + width, top + height, fillPaint);

        strokePaint.setColor(Color.parseColor("#CBD5E1"));
        strokePaint.setStrokeWidth(1f);
        canvas.drawRect(left, top, left + width, top + height, strokePaint);

        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(Color.parseColor("#0F172A"));
        textPaint.setTextSize(8.5f);
        textPaint.setFakeBoldText(true);
        canvas.drawText(title, left + 8, top + 11, textPaint);

        int plotLeft = left + 30;
        int plotTop = top + 16;
        int plotWidth = width - 40;
        int plotHeight = height - 28;

        textPaint.setTextSize(6.5f);
        textPaint.setFakeBoldText(false);
        textPaint.setColor(Color.parseColor("#64748B"));

        strokePaint.setColor(Color.parseColor("#E2E8F0"));
        strokePaint.setStrokeWidth(0.5f);

        float[] hrLevels = {200f, 120f, 80f, 65f, 50f, 40f};
        for (float lvl : hrLevels) {
            float y = mapHrToY(lvl, plotTop, plotHeight);
            canvas.drawLine(plotLeft, y, plotLeft + plotWidth, y, strokePaint);
            canvas.drawText(String.format(Locale.US, "%.0f", lvl), left + 6, y + 2, textPaint);
        }

        if (dataPoints != null && !dataPoints.isEmpty()) {
            strokePaint.setColor(lineColor);
            strokePaint.setStrokeWidth(1.5f);

            Path path = new Path();
            int size = dataPoints.size();
            for (int i = 0; i < size; i++) {
                DataPoint dp = dataPoints.get(i);
                float x = plotLeft + (i / (float) Math.max(1, size - 1)) * plotWidth;
                float y = mapHrToY((float) dp.hr, plotTop, plotHeight);
                if (i == 0) path.moveTo(x, y);
                else path.lineTo(x, y);
            }
            canvas.drawPath(path, strokePaint);
        }

        SimpleDateFormat timeAxisFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
        String startStr = timeAxisFmt.format(new Date(startTime));
        String midStr = timeAxisFmt.format(new Date((startTime + endTime) / 2));
        String endStr = timeAxisFmt.format(new Date(endTime));

        Paint axisTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        axisTextPaint.setColor(Color.parseColor("#475569"));
        axisTextPaint.setTextSize(7.0f);

        float axisY = plotTop + plotHeight + 10;
        canvas.drawText(startStr, plotLeft, axisY, axisTextPaint);

        float midWidth = axisTextPaint.measureText(midStr);
        canvas.drawText(midStr, plotLeft + (plotWidth / 2f) - (midWidth / 2f), axisY, axisTextPaint);

        float endWidth = axisTextPaint.measureText(endStr);
        canvas.drawText(endStr, plotLeft + plotWidth - endWidth, axisY, axisTextPaint);
    }

    private static void drawPoincarePlot(Canvas canvas, List<Integer> rawRrList, int left, int top, int width, int height) {
        Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fillPaint.setStyle(Paint.Style.FILL);

        Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokePaint.setStyle(Paint.Style.STROKE);

        fillPaint.setColor(Color.parseColor("#F8FAFC"));
        canvas.drawRect(left, top, left + width, top + height, fillPaint);

        strokePaint.setColor(Color.parseColor("#CBD5E1"));
        strokePaint.setStrokeWidth(1f);
        canvas.drawRect(left, top, left + width, top + height, strokePaint);

        int plotLeft = left + 35;
        int plotTop = top + 15;
        int plotWidth = width - 50;
        int plotHeight = height - 40;

        if (rawRrList == null || rawRrList.size() < 2) {
            Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            textPaint.setColor(Color.parseColor("#64748B"));
            textPaint.setTextSize(10f);
            canvas.drawText("Недостаточно данных RR для построения Пуанкаре", left + 20, top + height / 2, textPaint);
            return;
        }

        int minRr = 500;
        int maxRr = 1300;
        for (int rr : rawRrList) {
            if (rr > 300 && rr < 2500) {
                if (rr < minRr) minRr = (rr / 100) * 100;
                if (rr > maxRr) maxRr = ((rr / 100) + 1) * 100;
            }
        }
        if (maxRr <= minRr) maxRr = minRr + 500;

        strokePaint.setColor(Color.parseColor("#94A3B8"));
        strokePaint.setStrokeWidth(1.2f);
        canvas.drawLine(plotLeft, plotTop + plotHeight, plotLeft + plotWidth, plotTop, strokePaint);

        int totalPairs = rawRrList.size() - 1;
        for (int i = 0; i < totalPairs; i++) {
            int rrN = rawRrList.get(i);
            int rrN1 = rawRrList.get(i + 1);

            if (rrN >= 300 && rrN <= 2000 && rrN1 >= 300 && rrN1 <= 2000) {
                float x = plotLeft + ((float) (rrN - minRr) / (maxRr - minRr)) * plotWidth;
                float y = plotTop + plotHeight - ((float) (rrN1 - minRr) / (maxRr - minRr)) * plotHeight;

                if (x >= plotLeft && x <= plotLeft + plotWidth && y >= plotTop && y <= plotTop + plotHeight) {
                    float progress = (float) i / Math.max(1, totalPairs);
                    int red = (int) (148 + progress * (2 - 148));
                    int green = (int) (163 + progress * (132 - 163));
                    int blue = (int) (184 + progress * (199 - 184));

                    fillPaint.setColor(Color.rgb(Math.max(0, red), Math.min(255, green), Math.min(255, blue)));
                    canvas.drawCircle(x, y, 1.8f, fillPaint);
                }
            }
        }

        Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        labelPaint.setColor(Color.parseColor("#475569"));
        labelPaint.setTextSize(8f);
        canvas.drawText(minRr + " мс", plotLeft, plotTop + plotHeight + 12, labelPaint);
        canvas.drawText(maxRr + " мс", plotLeft + plotWidth - 35, plotTop + plotHeight + 12, labelPaint);
        canvas.drawText("RR(n) мс", plotLeft + plotWidth / 2 - 15, plotTop + plotHeight + 22, labelPaint);
    }
}
