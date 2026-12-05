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

    private static double toDisplayRtRt(double rawRtRt) {
        if (Double.isNaN(rawRtRt) || Double.isInfinite(rawRtRt)) {
            return Double.NaN;
        }
        return Math.max(0.0, Math.min(100.0, 100.0 - rawRtRt));
    }

    private static String formatDisplayRtRt(double rawRtRt) {
        double displayValue = toDisplayRtRt(rawRtRt);
        if (Double.isNaN(displayValue) || Double.isInfinite(displayValue)) {
            return "--";
        }
        return String.format(Locale.US, "%.2f", displayValue);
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
            float profileFm,
            PdfExportCallback callback
    ) {
        generateHrvPdfReport(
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
                profileFm,
                new ArrayList<Float>(),
                "",
                new ArrayList<SessionExportManager.MayerTestRunEntry>(),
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
            float profileFm,
            String mayerConvergenceSummary,
            PdfExportCallback callback
    ) {
        generateHrvPdfReport(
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
                profileFm,
                new ArrayList<Float>(),
                mayerConvergenceSummary,
                new ArrayList<SessionExportManager.MayerTestRunEntry>(),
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
            float profileFm,
            List<Float> snapshotFmValues,
            String mayerConvergenceSummary,
            List<SessionExportManager.MayerTestRunEntry> mayerTestRuns,
            PdfExportCallback callback
    ) {
        generateHrvPdfReport(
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
                profileFm,
                snapshotFmValues,
                mayerConvergenceSummary,
                mayerTestRuns,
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
            float profileFm,
            List<Float> snapshotFmValues,
            String mayerConvergenceSummary,
            List<SessionExportManager.MayerTestRunEntry> mayerTestRuns,
            SessionFrequencyReevaluator.ReevaluationResult reevaluationResult,
            PdfExportCallback callback
    ) {
        final double pstiLfHfRatio = pstiRmssdRatio;
        PdfDocument document = new PdfDocument();
        SimpleDateFormat sdf = new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US);
        final float fallbackFm = (profileFm > 0f) ? profileFm : 0.1f;
        final long safeEndTime = (endTime > 0L) ? endTime : System.currentTimeMillis();
        final long safeStartTime = (startTime > 0L) ? startTime : Math.max(0L, safeEndTime - 60000L);
        final String safeMayerSummary = (mayerConvergenceSummary != null) ? mayerConvergenceSummary.trim() : "";
        final List<SessionExportManager.MayerTestRunEntry> safeMayerRuns = (mayerTestRuns != null)
                ? mayerTestRuns
                : new ArrayList<SessionExportManager.MayerTestRunEntry>();

        // Сортируем и группируем срезы по dumpIndex и времени без фильтрации по isMacroDump
        final List<HrvSnapshotEntity> orderedSlices = orderSlicesByDumpIndexAndTime(snapshots);

        double avgRmssd = 0, avgSdnn = 0, avgSi = 0, avgLfHf = 0, avgTp = 0, avgSampEn = 0, avgDfa = 0;
        int validCount = 0;
        if (!orderedSlices.isEmpty()) {
            for (HrvSnapshotEntity s : orderedSlices) {
                if (s.getBaevskySi() <= 0) continue;
                avgRmssd += s.getRmssd();
                avgSdnn += s.getSdnn();
                avgSi += s.getBaevskySi();

                double lf = s.getLfPower();
                double hf = s.getHfPower();
                double lfHfVal = (lf + hf > 0) ? (2.0 * lf / (lf + hf)) : s.getLfHfRatio();
                if (lfHfVal < 0) lfHfVal = 0;
                if (lfHfVal > 2.0) lfHfVal = 2.0;
                avgLfHf += lfHfVal;

                avgTp += s.getTotalPower();
                avgSampEn += s.getSampleEntropy();
                avgDfa += s.getDfaAlpha1();
                validCount++;
            }
            if (validCount > 0) {
                avgRmssd /= validCount;
                avgSdnn /= validCount;
                avgSi /= validCount;
                avgLfHf /= validCount;
                avgTp /= validCount;
                avgSampEn /= validCount;
                avgDfa /= validCount;
            }
        }

        // Сводный RtRt с инверсией (100.0 - rtRtFact, 0..100%) по макродампам:
        // сначала среднее EMA по микросрезам каждого dumpIndex, затем усреднение по макродампам
        final double summaryInvertedRtRtPct = computeSummaryInvertedRtRtPct(orderedSlices);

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

            double iaPercent = Math.max(0.0, Math.min(100.0, (avgLfHf - 1.0) * 100.0));
            String summaryRtRtDisplay = formatDisplayRtRt(100.0 - summaryInvertedRtRtPct);
            drawMetricRow(canvas1, 86, "Индекс Аттрактора (IA):", String.format(Locale.US, "%.1f%%", iaPercent), "Степень вовлечения в когерентность (0-100%)");
            drawMetricRow(canvas1, 99, "RtRt:", summaryRtRtDisplay, "Коэффициент Удержания когерентности (0 - 100%)");
            drawMetricRow(canvas1, 112, "Индекс PSTI (след):", String.format(Locale.US, "%.1f%%", pstiScore), "Средний индекс по дампам теста PSTI");
            drawMetricRow(canvas1, 125, "Индекс Баевского (SI):", String.format(Locale.US, "%.1f у.е.", avgSi), "Индекс напряжения регуляторных систем");
            drawMetricRow(canvas1, 138, "Энтропия (SampEn):", String.format(Locale.US, "%.2f", avgSampEn), "Хаотичность и сложность регуляции");
            drawMetricRow(canvas1, 151, "DFA alpha1:", String.format(Locale.US, "%.2f", avgDfa), "Фрактальная корреляция (самоподобие)");
            drawMetricRow(canvas1, 164, "RMSSD (мск):", String.format(Locale.US, "%.1f", avgRmssd), "Норма: 20-100 (Вагусный тонус)");
            drawMetricRow(canvas1, 177, "SDNN (мск):", String.format(Locale.US, "%.1f", avgSdnn), "Общая вариабельность ритма");
            drawMetricRow(canvas1, 190, "LF/HF (средний):", String.format(Locale.US, "%.2f", avgLfHf), "Баланс симпатической и вагусной активности");
            drawMetricRow(canvas1, 203, "Общая мощность (TP):", String.format(Locale.US, "%.0f ms²", avgTp), "Суммарный вегетативный резерв");

            textPaint.setTextSize(11f);
            textPaint.setFakeBoldText(true);
            textPaint.setColor(Color.parseColor("#0F172A"));
            canvas1.drawText("2. Клиническое заключение и статус", MARGIN, 218, textPaint);

            String statusTitle, statusDesc;
            int statusColor;
            boolean lowRmssd = (avgRmssd > 0.0 && avgRmssd < 20.0);
            boolean noModulation = (iaPercent < 5.0 && avgLfHf < 1.05);
            boolean machineOrLowVar = lowRmssd || (avgSdnn > 0.0 && avgSdnn < 25.0 && avgSi >= 500.0);

            if (machineOrLowVar && noModulation) {
                if (avgSi >= 1500.0) {
                    statusTitle = "ЖЁСТКАЯ МОБИЛИЗАЦИЯ (Ригидный ритм / «машинный» профиль)";
                    statusDesc = "Признаки жёсткой мобилизации и высокой ригидности ритма на фоне отсутствия модуляции. Указывает на выраженный стресс, переутомление или недомогание (вирусное недомогание/простуда, физическое утомление, сонливость); при включении модуляции ожидается переход в когерентность.";
                    statusColor = Color.parseColor("#991B1B");
                } else {
                    statusTitle = "ПОВЫШЕННОЕ НАПРЯЖЕНИЕ (Сниженная вариабельность / стресс или недомогание)";
                    statusDesc = "Состояние повышенного напряжения регуляторных систем при низком RMSSD и отсутствии модуляции. Может отражать стресс, переутомление или начальное недомогание; при включении модуляции возможен переход в когерентность.";
                    statusColor = Color.parseColor("#B45309");
                }
            } else if (avgSi < 50) {
                statusTitle = "ВАГОТОНИЯ (Парасимпатическое преобладание)";
                statusDesc = "Выраженное преобладание парасимпатического отдела. Организм находится в зоне глубокого восстановления, отдыха или спортивной брадикардии.";
                statusColor = Color.parseColor("#047857");
            } else if (avgSi <= 150) {
                statusTitle = "НОРМА (Сбалансированная вегетативная регуляция)";
                statusDesc = "Оптимальный уровень адаптационных резервов. Вегетативная нервная система сбалансирована, нагрузка переносится гармонично.";
                statusColor = Color.parseColor("#0284C7");
            } else if (avgSi <= 500) {
                statusTitle = "УМЕРЕННЫЙ СТРЕСС / СИМПАТИКОТОНИЯ";
                statusDesc = "Преобладание симпатического тонуса. Указывает на мобилизацию ресурсов, активную работу, умеренную нагрузку или начальную фазу утомления.";
                statusColor = Color.parseColor("#B45309");
            } else {
                statusTitle = "ВЫРАЖЕННОЕ ПЕРЕНАПРЯЖЕНИЕ / СТРЕСС";
                statusDesc = "Резкое снижение адаптационного потенциала, перенапряжение регуляторных систем. Рекомендован отдых, контроль нагрузки и пауза для восстановления.";
                statusColor = Color.parseColor("#B91C1C");
            }

            fillPaint.setColor(Color.parseColor("#F8FAFC"));
            canvas1.drawRect(MARGIN, 224, PAGE_WIDTH - MARGIN, 268, fillPaint);
            strokePaint.setColor(statusColor);
            strokePaint.setStrokeWidth(1f);
            canvas1.drawRect(MARGIN, 224, PAGE_WIDTH - MARGIN, 268, strokePaint);

            TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            titlePaint.setTextSize(10f);
            titlePaint.setFakeBoldText(true);
            titlePaint.setColor(statusColor);

            TextPaint descPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            descPaint.setTextSize(8.5f);
            descPaint.setColor(Color.parseColor("#1E293B"));

            canvas1.save();
            canvas1.translate(MARGIN + 10, 228);
            StaticLayout.Builder.obtain(statusTitle, 0, statusTitle.length(), titlePaint, PAGE_WIDTH - 2 * MARGIN - 20)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build().draw(canvas1);
            canvas1.restore();

            canvas1.save();
            canvas1.translate(MARGIN + 10, 242);
            StaticLayout.Builder.obtain(statusDesc, 0, statusDesc.length(), descPaint, PAGE_WIDTH - 2 * MARGIN - 20)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build().draw(canvas1);
            canvas1.restore();

            drawHistogram(canvas1, rawRrList, MARGIN, 276, PAGE_WIDTH - 2 * MARGIN, 58, Color.parseColor("#DC2626"), "Гистограмма RR-интервалов (мс) — распределение ритма");

            TextPaint histExpPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            histExpPaint.setTextSize(7.5f);
            histExpPaint.setColor(Color.parseColor("#334155"));
            String histLine = "Ширина и форма: Широкое основание («колокол») говорит о высокой вариабельности. Узкий, высокий пик — о ригидности ритма.";
            canvas1.save();
            canvas1.translate(MARGIN, 337);
            StaticLayout.Builder.obtain(histLine, 0, histLine.length(), histExpPaint, PAGE_WIDTH - 2 * MARGIN)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build().draw(canvas1);
            canvas1.restore();

            int currentY = 358;
            if (currentY + 25 > PAGE_HEIGHT - MARGIN) {
                document.finishPage(page1);
                PdfDocument.PageInfo pageInfoN = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
                page1 = document.startPage(pageInfoN);
                canvas1 = page1.getCanvas();
                canvas1.drawColor(Color.WHITE);
                currentY = 45;
            }

            textPaint.setColor(Color.parseColor("#0F172A"));
            textPaint.setTextSize(11f);
            textPaint.setFakeBoldText(true);
            canvas1.drawText("3. Динамика индекса PSTI по сессиям", MARGIN, currentY, textPaint);
            currentY += 20;

            if (pstiHistory == null || pstiHistory.isEmpty()) {
                textPaint.setTextSize(9.5f);
                textPaint.setFakeBoldText(false);
                textPaint.setColor(Color.parseColor("#64748B"));
                canvas1.drawText("Нет предшествующих сессий для отображения динамики PSTI.", MARGIN, currentY + 10, textPaint);
                currentY += 35;
            } else {
                int totalPsti = pstiHistory.size();
                int itemsPerRow = 15;
                int rowsCount = (int) Math.ceil((double) totalPsti / itemsPerRow);

                for (int r = 0; r < rowsCount; r++) {
                    int subStart = r * itemsPerRow;
                    int subEnd = Math.min(subStart + itemsPerRow, totalPsti);
                    List<Double> subHistory = pstiHistory.subList(subStart, subEnd);

                    String title = String.format(Locale.US, "Сессии %d - %d (рост=зеленый, равно=синий, спад=красный)", subStart + 1, subEnd);

                    if (currentY + 75 > PAGE_HEIGHT - MARGIN) {
                        document.finishPage(page1);
                        PdfDocument.PageInfo pageInfoN = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
                        page1 = document.startPage(pageInfoN);
                        canvas1 = page1.getCanvas();
                        canvas1.drawColor(Color.WHITE);
                        currentY = 45;
                    }

                    drawPstiGridRow(canvas1, subHistory, MARGIN, currentY, PAGE_WIDTH - 2 * MARGIN, 75, title);
                    currentY += 90;
                }
            }

            List<HrvSnapshotEntity> dumpSnapshots = new ArrayList<>();
            for (HrvSnapshotEntity s : orderedSlices) {
                if (s.isMacroDump()) {
                    dumpSnapshots.add(s);
                }
            }

            if (currentY + 30 > PAGE_HEIGHT - MARGIN) {
                document.finishPage(page1);
                PdfDocument.PageInfo pageInfoN = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
                page1 = document.startPage(pageInfoN);
                canvas1 = page1.getCanvas();
                canvas1.drawColor(Color.WHITE);
                currentY = 45;
            }

            textPaint.setColor(Color.parseColor("#0F172A"));
            textPaint.setTextSize(11f);
            textPaint.setFakeBoldText(true);
            canvas1.drawText("4. Динамика SpO2 и ЧСС по дампам сессии (макро-уровень)", MARGIN, currentY, textPaint);
            currentY += 15;

            List<DataPoint> allPoints = new ArrayList<>();
            if (trainingDataPoints != null) allPoints.addAll(trainingDataPoints);
            if (testDataPoints != null) allPoints.addAll(testDataPoints);

            for (int d = 0; d < dumpSnapshots.size(); d++) {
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
                long dumpStartTime;
                if (d > 0) {
                    dumpStartTime = dumpSnapshots.get(d - 1).getTimestamp();
                } else {
                    dumpStartTime = safeStartTime > 0 ? safeStartTime : (dumpEndTime - 300000L);
                }

                List<DataPoint> dumpPoints = new ArrayList<>();
                for (DataPoint dp : allPoints) {
                    long dpTime = dp.getTimestamp();
                    if (dpTime >= dumpStartTime && dpTime <= dumpEndTime) {
                        dumpPoints.add(dp);
                    }
                }

                String headerTitle;
                if (isPstiPhase) {
                    headerTitle = String.format(Locale.US, "Дамп #%d (Тест PSTI) | %s | Фаза: %s",
                            dumpIdx, workoutMode, phaseStr);
                } else {
                    headerTitle = String.format(Locale.US, "Дамп #%d (Тренировка) | Блок %d/%d | %s | Фаза: %s",
                            dumpIdx, blockNumber, trainingTargetX, workoutMode, phaseStr);
                }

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

            List<HrvSnapshotEntity> logSnapshots = new ArrayList<>();
            List<Float> logSnapshotFmValues = new ArrayList<>();
            if (!orderedSlices.isEmpty()) {
                Set<Integer> processedPstiDumps = new HashSet<>();
                for (int i = 0; i < orderedSlices.size(); i++) {
                    HrvSnapshotEntity s = orderedSlices.get(i);
                    float fmVal = resolveFmAtIndex(snapshotFmValues, i, fallbackFm);
                    if (!s.isPstiPhase()) {
                        if (!s.isMacroDump()) {
                            logSnapshots.add(s);
                            logSnapshotFmValues.add(fmVal);
                        }
                    } else {
                        if (s.isMacroDump()) {
                            if (!processedPstiDumps.contains(s.getDumpIndex())) {
                                processedPstiDumps.add(s.getDumpIndex());
                                logSnapshots.add(s);
                                logSnapshotFmValues.add(fmVal);
                            }
                        }
                    }
                }
                if (logSnapshots.isEmpty()) {
                    for (int i = 0; i < orderedSlices.size(); i++) {
                        HrvSnapshotEntity s = orderedSlices.get(i);
                        if (!s.isPstiPhase() || s.isMacroDump()) {
                            logSnapshots.add(s);
                            logSnapshotFmValues.add(resolveFmAtIndex(snapshotFmValues, i, fallbackFm));
                        }
                    }
                }
            }

            SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss", Locale.US);
            int rowsPerPage = 21;
            int totalLogSnapshots = logSnapshots.size();
            Set<Integer> printedMayerRunIndices = new HashSet<>();
            boolean printedGlobalMayerSummary = false;

            TextPaint mayerAnnotationPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            mayerAnnotationPaint.setTextSize(7.5f);
            mayerAnnotationPaint.setColor(Color.parseColor("#831843"));
            int annotationWidth = PAGE_WIDTH - 2 * MARGIN - 16;

            TextPaint logLegendPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            logLegendPaint.setTextSize(7.2f);
            logLegendPaint.setColor(Color.parseColor("#475569"));
            String logLegendText = "Легенда: серый фон — RMSSD < 10 мс (низкая вариабельность / без когерентности); голубой градиент — дыхание 1/2; розовый фон — тест частоты Майера и фаза PSTI.";

            List<Double> cumulativeEmaSeries = new ArrayList<>();
            int lastLogY = 76;
            int snapshotIdx = 0;
            while (snapshotIdx < totalLogSnapshots) {
                PdfDocument.PageInfo pageInfoN = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
                PdfDocument.Page pageN = document.startPage(pageInfoN);
                Canvas canvasN = pageN.getCanvas();
                canvasN.drawColor(Color.WHITE);

                textPaint.setColor(Color.parseColor("#0F172A"));
                textPaint.setTextSize(11f);
                textPaint.setFakeBoldText(true);
                canvasN.drawText("6. Хронологический лог сессии (Микро-срезы и макро-дампы)", MARGIN, 40, textPaint);

                canvasN.save();
                canvasN.translate(MARGIN, 45);
                StaticLayout.Builder.obtain(logLegendText, 0, logLegendText.length(), logLegendPaint, PAGE_WIDTH - 2 * MARGIN)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL).build().draw(canvasN);
                canvasN.restore();

                int startY = 72;
                textPaint.setTextSize(8.0f);
                textPaint.setFakeBoldText(true);
                textPaint.setColor(Color.parseColor("#0F172A"));

                canvasN.drawText("Время", MARGIN, startY, textPaint);
                canvasN.drawText("RMSSD", MARGIN + 40, startY, textPaint);
                canvasN.drawText("SDNN", MARGIN + 73, startY, textPaint);
                canvasN.drawText("SI", MARGIN + 105, startY, textPaint);
                canvasN.drawText("IA", MARGIN + 135, startY, textPaint);
                canvasN.drawText("PhM", MARGIN + 166, startY, textPaint);
                canvasN.drawText("FM", MARGIN + 198, startY, textPaint);
                canvasN.drawText("LF/HF", MARGIN + 230, startY, textPaint);
                canvasN.drawText("TP", MARGIN + 266, startY, textPaint);
                canvasN.drawText("CTp/CTd", MARGIN + 306, startY, textPaint);
                canvasN.drawText("RtRt", MARGIN + 376, startY, textPaint);
                canvasN.drawText("Модуляция", MARGIN + 422, startY, textPaint);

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
                    float rowFm = (snapshotIdx < logSnapshotFmValues.size() && logSnapshotFmValues.get(snapshotIdx) > 0f)
                            ? logSnapshotFmValues.get(snapshotIdx)
                            : fallbackFm;
                    boolean isPstiPhase = s.isPstiPhase();
                    boolean isTestModeCurrent = s.isMayerTestMode();

                    boolean isPhaseChanged = (snapshotIdx == 0) || (logSnapshots.get(snapshotIdx - 1).isPstiPhase() != isPstiPhase);
                    boolean isTestModeChanged = (snapshotIdx == 0) || (logSnapshots.get(snapshotIdx - 1).isMayerTestMode() != isTestModeCurrent);
                    boolean isNewPageStart = (rowsOnPage == 0);

                    if (isPhaseChanged || isTestModeChanged || isNewPageStart) {
                        if (currentYLog + 18 > PAGE_HEIGHT - MARGIN) {
                            break;
                        }
                        fillPaint.setColor(isTestModeCurrent ? Color.parseColor("#FCE7F3") : Color.parseColor("#E2E8F0"));
                        canvasN.drawRect(MARGIN, currentYLog - 10, PAGE_WIDTH - MARGIN, currentYLog + 4, fillPaint);

                        textPaint.setTextSize(8.0f);
                        textPaint.setFakeBoldText(true);
                        textPaint.setColor(Color.parseColor("#0F172A"));

                        String centerTitleText;
                        if (isTestModeCurrent) {
                            centerTitleText = "Режим тестирования частоты Майера (Открытый контур)";
                        } else {
                            centerTitleText = (isPstiPhase ? "Тест PSTI (Итоговый макро-дамп)" : "Тренировка (Микро-срезы)") + " — " + workoutMode;
                        }

                        float textWidth = textPaint.measureText(centerTitleText);
                        float centerX = MARGIN + (PAGE_WIDTH - 2 * MARGIN - textWidth) / 2f;
                        canvasN.drawText(centerTitleText, centerX, currentYLog, textPaint);

                        currentYLog += 16;
                        textPaint.setFakeBoldText(false);

                        if (isTestModeCurrent) {
                            int matchedRunIdx = findMatchingMayerRunIndex(
                                    logSnapshots, snapshotIdx, safeMayerRuns, printedMayerRunIndices
                            );
                            String matchedRunSummary = (matchedRunIdx != -1)
                                    ? safeMayerRuns.get(matchedRunIdx).getConvergenceSummary()
                                    : "";
                            String annotationSource = !matchedRunSummary.isEmpty()
                                    ? matchedRunSummary
                                    : (!printedGlobalMayerSummary ? safeMayerSummary : "");

                            if (!annotationSource.isEmpty()) {
                                String annotationText = "Сходимость ряда: " + annotationSource;
                                StaticLayout summaryLayout = StaticLayout.Builder
                                        .obtain(annotationText, 0, annotationText.length(), mayerAnnotationPaint, annotationWidth)
                                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                                        .build();
                                int boxHeight = summaryLayout.getHeight() + 6;
                                if (currentYLog + boxHeight + 18 <= PAGE_HEIGHT - MARGIN) {
                                    fillPaint.setColor(Color.parseColor("#FDF2F8"));
                                    canvasN.drawRect(MARGIN, currentYLog - 9, PAGE_WIDTH - MARGIN, currentYLog - 9 + boxHeight, fillPaint);

                                    canvasN.save();
                                    canvasN.translate(MARGIN + 8, currentYLog - 6);
                                    summaryLayout.draw(canvasN);
                                    canvasN.restore();

                                    if (matchedRunIdx != -1) {
                                        printedMayerRunIndices.add(matchedRunIdx);
                                    } else {
                                        printedGlobalMayerSummary = true;
                                    }
                                    currentYLog += boxHeight + 4;
                                }
                            }
                        }
                    }

                    if (currentYLog + 18 > PAGE_HEIGHT - MARGIN) {
                        break;
                    }

                    float modSec = s.getModulationSec() > 0 ? s.getModulationSec() : 10.0f;
                    String ratioLabel = isPstiPhase ? "--" : ("1/2".equals(s.getBreathRatio()) ? "1/2" : "1/1");
                    float rowTop = currentYLog - 8f;
                    float rowBottom = currentYLog + 6f;

                    // Приоритеты заливки строки:
                    // 1) Серый фон при RMSSD < 10 мс (высший приоритет, перекрывает розовый и голубой градиент)
                    // 2) Голубой градиент при дыхании 1/2 (вне PSTI и теста Майера)
                    // 3) Розовый фон при тесте частоты Майера или фазе PSTI (ниже приоритета серого фона)
                    if (s.getRmssd() < 10.0) {
                        fillPaint.setColor(Color.parseColor("#E5E7EB"));
                        canvasN.drawRect(MARGIN, rowTop, PAGE_WIDTH - MARGIN, rowBottom, fillPaint);
                    } else {
                        if (!isPstiPhase && !isTestModeCurrent && "1/2".equals(ratioLabel)) {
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

                        if (isTestModeCurrent || isPstiPhase) {
                            fillPaint.setColor(Color.parseColor("#FDF2F8"));
                            canvasN.drawRect(MARGIN, rowTop, PAGE_WIDTH - MARGIN, rowBottom, fillPaint);
                        }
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
                    String rtRtText;
                    if (isPstiPhase) {
                        ctPairText = "--/--";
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

                        if (cumulativeEmaSeries.isEmpty()) {
                            rtRtText = "--";
                        } else {
                            double rawRtRt = HrvCalculator.calculateRetentionRatePct(
                                    cumulativeEmaSeries,
                                    HrvCalculator.DEFAULT_RETENTION_THRESHOLD
                            );
                            rtRtText = formatDisplayRtRt(rawRtRt);
                        }
                    }

                    canvasN.drawText(timeFormat.format(new Date(s.getTimestamp())), MARGIN, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.1f", s.getRmssd()), MARGIN + 40, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.1f", s.getSdnn()), MARGIN + 73, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.1f", s.getBaevskySi()), MARGIN + 105, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.0f%%", iaPct), MARGIN + 135, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.2f", s.getPhim()), MARGIN + 166, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.2f", rowFm), MARGIN + 198, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.2f", s.getLfHfRatio()), MARGIN + 230, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.0f", s.getTotalPower()), MARGIN + 266, currentYLog, textPaint);
                    canvasN.drawText(ctPairText, MARGIN + 306, currentYLog, textPaint);
                    canvasN.drawText(rtRtText, MARGIN + 376, currentYLog, textPaint);
                    canvasN.drawText(String.format(Locale.US, "%.1f с (%s)", modSec, ratioLabel), MARGIN + 422, currentYLog, textPaint);

                    currentYLog += 18;
                    rowsOnPage++;
                    snapshotIdx++;
                }

                lastLogY = currentYLog;
                if (snapshotIdx < totalLogSnapshots) {
                    document.finishPage(pageN);
                } else {
                    drawFrequencyReevaluationConclusion(
                            document,
                            pageN,
                            currentPageNumber++,
                            lastLogY,
                            reevaluationResult,
                            fallbackFm,
                            textPaint,
                            strokePaint,
                            fillPaint
                    );
                }
            }

            if (totalLogSnapshots == 0) {
                PdfDocument.PageInfo pageInfoConclusion = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, currentPageNumber++).create();
                PdfDocument.Page pageConclusion = document.startPage(pageInfoConclusion);
                drawFrequencyReevaluationConclusion(
                        document,
                        pageConclusion,
                        currentPageNumber,
                        45,
                        reevaluationResult,
                        fallbackFm,
                        textPaint,
                        strokePaint,
                        fillPaint
                );
            }

            if (DEBUG) {
                Log.d(TAG, String.format(Locale.US, "[PDF_EXPORTER] Сформирован отчёт: срезов в логе=%d, запусков теста Майера=%d",
                        totalLogSnapshots, safeMayerRuns.size()));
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
            if (internalDir != null && !internalDir.exists()) internalDir.mkdirs();
            File internalFile = new File(internalDir, fileName);
            copyFile(pdfFile, internalFile);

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

    /**
     * Упорядочивает срезы сессии по dumpIndex и времени (getTimestamp()) без фильтрации по isMacroDump
     * и без использования первичного ключа id.
     */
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

    /**
     * Вычисляет сводный RtRt (%) с инверсией (100.0 - rtRtFact, 0..100%) по макродампам:
     * сначала среднее EMA по микросрезам каждого dumpIndex, затем усреднение по макродампам.
     */
    private static double computeSummaryInvertedRtRtPct(List<HrvSnapshotEntity> slices) {
        if (slices == null || slices.isEmpty()) {
            return 0.0;
        }
        Map<Integer, List<Double>> emaByDump = new LinkedHashMap<>();
        for (HrvSnapshotEntity slice : slices) {
            if (slice == null) continue;
            if (slice.isPstiPhase()) continue;
            if (slice.isMacroDump()) continue;

            double emaVal = slice.getEma();
            if (Double.isNaN(emaVal) || Double.isInfinite(emaVal)) continue;

            int dumpIdx = slice.getDumpIndex();
            List<Double> list = emaByDump.get(dumpIdx);
            if (list == null) {
                list = new ArrayList<>();
                emaByDump.put(dumpIdx, list);
            }
            list.add(emaVal);
        }

        List<Double> macroMeanEmas = new ArrayList<>();
        for (List<Double> dumpEmas : emaByDump.values()) {
            if (dumpEmas == null || dumpEmas.isEmpty()) continue;
            double sum = 0.0;
            int cnt = 0;
            for (Double v : dumpEmas) {
                if (v != null && !Double.isNaN(v) && !Double.isInfinite(v)) {
                    sum += v;
                    cnt++;
                }
            }
            if (cnt > 0) {
                macroMeanEmas.add(sum / cnt);
            }
        }

        if (macroMeanEmas.isEmpty()) {
            return 0.0;
        }
        double rtRtFact = HrvCalculator.calculateRetentionRatePct(
                macroMeanEmas,
                HrvCalculator.DEFAULT_RETENTION_THRESHOLD
        );
        if (Double.isNaN(rtRtFact) || Double.isInfinite(rtRtFact)) {
            return 0.0;
        }
        return toDisplayRtRt(rtRtFact);
    }

    /**
     * Отрисовывает раздел 7 ("Заключение по частоте сессии") после раздела 6 ("Хронологический лог сессии")
     * с переносом текста через StaticLayout и безопасным переносом на новую страницу при нехватке места.
     */
    private static void drawFrequencyReevaluationConclusion(
            PdfDocument document,
            PdfDocument.Page currentPage,
            int nextPageNumber,
            int startY,
            SessionFrequencyReevaluator.ReevaluationResult result,
            float fallbackFm,
            Paint textPaint,
            Paint strokePaint,
            Paint fillPaint
    ) {
        float finalFreqHz = (result != null && result.finalFrequencyHz > 0f)
                ? result.finalFrequencyHz
                : fallbackFm;
        float finalPeriodSec = (result != null && result.finalPeriodSec > 0f)
                ? result.finalPeriodSec
                : (1.0f / finalFreqHz);
        boolean isReevaluated = (result != null && result.reevaluatedFromTest);
        String comparisonLine = (result != null && result.comparisonLabel != null && !result.comparisonLabel.isEmpty())
                ? result.comparisonLabel
                : String.format(Locale.US, "по хронологии: %.2f Гц (%.1f с)", finalFreqHz, finalPeriodSec);
        String reasonText = (result != null && result.reasoningSummary != null && !result.reasoningSummary.isEmpty())
                ? result.reasoningSummary
                : String.format(Locale.US, "Итоговая частота сессии по хронологии: %.2f Гц (%.1f с).", finalFreqHz, finalPeriodSec);

        TextPaint headerPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        headerPaint.setTextSize(10.5f);
        headerPaint.setFakeBoldText(true);
        headerPaint.setColor(Color.parseColor("#0F172A"));

        TextPaint badgePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        badgePaint.setTextSize(9.0f);
        badgePaint.setFakeBoldText(true);
        badgePaint.setColor(isReevaluated ? Color.parseColor("#9D174D") : Color.parseColor("#0369A1"));

        TextPaint bodyPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        bodyPaint.setTextSize(8.5f);
        bodyPaint.setColor(Color.parseColor("#1E293B"));

        int contentWidth = PAGE_WIDTH - 2 * MARGIN - 16;
        String headline = isReevaluated
                ? String.format(Locale.US, "Итоговая (переоценённая) частота: %.2f Гц (период %.1f с)", finalFreqHz, finalPeriodSec)
                : String.format(Locale.US, "Итоговая частота по хронологии: %.2f Гц (период %.1f с)", finalFreqHz, finalPeriodSec);
        String reasonLabel = "Причина переоценки: " + reasonText;

        StaticLayout badgeLayout = StaticLayout.Builder
                .obtain(headline + "  |  " + comparisonLine, 0, (headline + "  |  " + comparisonLine).length(), badgePaint, contentWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .build();

        StaticLayout reasonLayout = StaticLayout.Builder
                .obtain(reasonLabel, 0, reasonLabel.length(), bodyPaint, contentWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .build();

        int boxHeight = 10 + badgeLayout.getHeight() + 6 + reasonLayout.getHeight() + 10;
        int sectionTitleHeight = 18;

        Canvas targetCanvas = currentPage.getCanvas();
        PdfDocument.Page targetPage = currentPage;
        int y = startY + 8;

        if (y + sectionTitleHeight + boxHeight > PAGE_HEIGHT - MARGIN) {
            document.finishPage(currentPage);
            PdfDocument.PageInfo newPageInfo = new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, nextPageNumber).create();
            targetPage = document.startPage(newPageInfo);
            targetCanvas = targetPage.getCanvas();
            targetCanvas.drawColor(Color.WHITE);
            y = 45;
        }

        textPaint.setColor(Color.parseColor("#0F172A"));
        textPaint.setTextSize(11f);
        textPaint.setFakeBoldText(true);
        targetCanvas.drawText("7. Заключение по частоте сессии", MARGIN, y, textPaint);
        y += 8;

        fillPaint.setColor(isReevaluated ? Color.parseColor("#FDF2F8") : Color.parseColor("#F8FAFC"));
        targetCanvas.drawRect(MARGIN, y, PAGE_WIDTH - MARGIN, y + boxHeight, fillPaint);

        strokePaint.setColor(isReevaluated ? Color.parseColor("#DB2777") : Color.parseColor("#0284C7"));
        strokePaint.setStrokeWidth(1f);
        targetCanvas.drawRect(MARGIN, y, PAGE_WIDTH - MARGIN, y + boxHeight, strokePaint);

        targetCanvas.save();
        targetCanvas.translate(MARGIN + 8, y + 8);
        badgeLayout.draw(targetCanvas);
        targetCanvas.restore();

        targetCanvas.save();
        targetCanvas.translate(MARGIN + 8, y + 14 + badgeLayout.getHeight());
        reasonLayout.draw(targetCanvas);
        targetCanvas.restore();

        document.finishPage(targetPage);
    }

    private static float resolveFmAtIndex(List<Float> snapshotFmValues, int index, float fallbackFm) {
        if (snapshotFmValues != null && index >= 0 && index < snapshotFmValues.size()) {
            Float val = snapshotFmValues.get(index);
            if (val != null && val > 0f) {
                return val;
            }
        }
        return fallbackFm;
    }

    /**
     * Подбирает индекс наиболее подходящего запуска теста Майера для текущего блока/фрагмента
     * тестирования в разделе 6 с учётом близости по времени.
     */
    private static int findMatchingMayerRunIndex(
            List<HrvSnapshotEntity> logSnapshots,
            int blockStartIndex,
            List<SessionExportManager.MayerTestRunEntry> mayerTestRuns,
            Set<Integer> printedRunIndices
    ) {
        if (mayerTestRuns == null || mayerTestRuns.isEmpty() || logSnapshots == null || blockStartIndex >= logSnapshots.size()) {
            return -1;
        }

        long blockStartTs = logSnapshots.get(blockStartIndex).getTimestamp();
        long blockEndTs = blockStartTs;
        int idx = blockStartIndex;
        while (idx < logSnapshots.size() && logSnapshots.get(idx).isMayerTestMode()) {
            blockEndTs = logSnapshots.get(idx).getTimestamp();
            idx++;
        }

        long marginMs = 15000L;
        int bestRunIdx = -1;
        long bestScore = Long.MAX_VALUE;

        for (int i = 0; i < mayerTestRuns.size(); i++) {
            if (printedRunIndices.contains(i)) continue;
            SessionExportManager.MayerTestRunEntry run = mayerTestRuns.get(i);
            if (run.getConvergenceSummary().isEmpty()) continue;

            boolean overlaps = (run.getEndTimeMs() + marginMs >= blockStartTs) && (run.getStartTimeMs() - marginMs <= blockEndTs);
            long centerDiff = Math.abs(((run.getStartTimeMs() + run.getEndTimeMs()) / 2L) - ((blockStartTs + blockEndTs) / 2L));
            long score = overlaps ? centerDiff : (centerDiff + 1_000_000_000L);

            if (score < bestScore) {
                bestScore = score;
                bestRunIdx = i;
            }
        }

        return bestRunIdx;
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

    private static void drawPstiGridRow(Canvas canvas, List<Double> history, int left, int top, int width, int height, String title) {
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
        canvas.drawText(title, left + 8, top + 12, textPaint);

        if (history == null || history.isEmpty()) return;

        int plotLeft = left + 12;
        int plotTop = top + 18;
        int plotWidth = width - 24;
        int plotHeight = height - 32;

        int count = history.size();
        float barW = (float) plotWidth / 15f;
        double maxVal = 100.0;

        Paint valPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        valPaint.setTextSize(6.5f);
        valPaint.setColor(Color.parseColor("#334155"));

        for (int i = 0; i < count; i++) {
            double val = history.get(i);
            float barH = (float) Math.min(plotHeight, (val / maxVal) * plotHeight);

            int barColor;
            if (i == 0) {
                barColor = Color.parseColor("#0284C7");
            } else {
                double prevVal = history.get(i - 1);
                if (val > prevVal) {
                    barColor = Color.parseColor("#047857");
                } else if (val == prevVal) {
                    barColor = Color.parseColor("#0284C7");
                } else {
                    barColor = Color.parseColor("#DC2626");
                }
            }

            fillPaint.setColor(barColor);
            float x1 = plotLeft + i * barW + 2;
            float x2 = plotLeft + (i + 1) * barW - 2;
            float y1 = plotTop + plotHeight - barH;
            float y2 = plotTop + plotHeight;

            canvas.drawRect(x1, y1, x2, y2, fillPaint);

            String valStr = String.format(Locale.US, "%.0f", val);
            float textWidth = valPaint.measureText(valStr);
            float columnCenterX = x1 + (x2 - x1) / 2f;
            canvas.drawText(valStr, columnCenterX - (textWidth / 2f), top + height - 3, valPaint);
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
