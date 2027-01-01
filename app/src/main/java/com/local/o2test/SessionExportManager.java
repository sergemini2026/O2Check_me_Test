package com.local.o2test;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.Handler;
import android.text.Layout;
import android.text.SpannableString;
import android.text.style.AlignmentSpan;
import android.util.Log;
import android.widget.Toast;

import com.local.o2test.db.AppDatabase;
import com.local.o2test.db.entity.HrvSnapshotEntity;
import com.local.o2test.db.entity.SessionEntity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public class SessionExportManager {

    private static final boolean DEBUG = true;
    private static final String TAG = "SessionExportManager";
    private static final String PREF_NAME = "O2AppPrefs";

    public interface ExportCallback {
        void onLog(String message);

        // Опциональный колбэк завершения экспорта (CSV + БД + PDF);
        // default-реализация сохраняет обратную совместимость с остальными вызывающими классами.
        default void onExportFinished(boolean success) {
        }
    }

    /**
     * Единый контейнер предвычисленных сводных метрик и разметки лога для PDF-отчёта.
     * Позволяет выполнить все расчёты в фоновом потоке БД до вызова отрисовки.
     */
    public static final class PdfReportComputedData {
        public final ClinicalConclusionBuilder.SessionSummaryMetrics summaryMetrics;
        public final double zeroModLfHf;
        public final double maxLfHf;
        public final String spo2Summary;
        public final List<HrvSnapshotEntity> logSnapshots;
        public final boolean[] phaseSlipRows;

        public PdfReportComputedData(
                ClinicalConclusionBuilder.SessionSummaryMetrics summaryMetrics,
                double zeroModLfHf,
                double maxLfHf,
                String spo2Summary,
                List<HrvSnapshotEntity> logSnapshots,
                boolean[] phaseSlipRows
        ) {
            this.summaryMetrics = summaryMetrics;
            this.zeroModLfHf = zeroModLfHf;
            this.maxLfHf = maxLfHf;
            this.spo2Summary = spo2Summary;
            this.logSnapshots = logSnapshots != null ? logSnapshots : new ArrayList<>();
            this.phaseSlipRows = phaseSlipRows != null ? phaseSlipRows : new boolean[0];
        }
    }

    // Возвращает прямое значение RtRt в диапазоне [0.0..100.0]
    private static double toDirectRtRt(double rawRtRt) {
        return SessionDerivedMetricsEngine.toDirectRtRt(rawRtRt);
    }

    // Форматирует прямое значение RtRt в строку
    private static String formatDirectRtRt(double rawRtRt) {
        double directValue = toDirectRtRt(rawRtRt);
        if (Double.isNaN(directValue) || Double.isInfinite(directValue)) {
            return "--";
        }
        return String.format(Locale.US, "%.2f", directValue);
    }

    private static int resolveCtPolarity(double ctp, double ctd) {
        return SessionDerivedMetricsEngine.resolveCtPolarity(ctp, ctd);
    }

    private static double computeSessionRtQlFromSnapshots(List<HrvSnapshotEntity> snapshots) {
        return SessionDerivedMetricsEngine.computeSessionRtQlFromSnapshots(snapshots);
    }

    private static SpannableString getCenteredTitle(String title) {
        SpannableString s = new SpannableString(title);
        s.setSpan(new AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER), 0, s.length(), 0);
        return s;
    }

    public static void cleanLegacyO2TestDirectory(Context context) {
        try {
            File baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
            File o2TestDir = new File(baseDir, "O2Test");
            if (!o2TestDir.exists()) {
                o2TestDir.mkdirs();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static void saveSessionAutomatically(final Context context,
                                                final SharedPreferences prefs,
                                                final List<DataPoint> sessionData,
                                                final long activeProfileId,
                                                final String activeProfileName,
                                                final String workoutMode,
                                                final int trainingTargetX,
                                                final long sessionStartTime,
                                                final int currentPolarHr,
                                                final int currentSpo2,
                                                final double lastPstiScore,
                                                final double lastPstiRmssdRatio,
                                                final double baselineLfHf,
                                                final String cycleLfHfValues,
                                                final ExecutorService dbExecutor,
                                                final HrvForegroundService hrvService,
                                                final boolean isBound,
                                                final ExportCallback callback) {
        final double lastPstiLfHfRatio = lastPstiRmssdRatio;

        if (callback != null) {
            callback.onLog("Сохранение сессии в папку профиля " + activeProfileName + "...");
        }

        List<DataPoint> allPoints = new ArrayList<>();
        List<DataPoint> trainingPoints = null;
        List<DataPoint> testPoints = null;
        if (isBound && hrvService != null) {
            trainingPoints = hrvService.getTrainingDataPoints();
            testPoints = hrvService.getTestDataPoints();
            if (trainingPoints != null) allPoints.addAll(trainingPoints);
            if (testPoints != null) allPoints.addAll(testPoints);
        } else {
            if (sessionData != null) allPoints.addAll(sessionData);
            trainingPoints = (sessionData != null) ? new ArrayList<>(sessionData) : new ArrayList<>();
            testPoints = new ArrayList<>();
        }
        if (trainingPoints == null) trainingPoints = new ArrayList<>();
        if (testPoints == null) testPoints = new ArrayList<>();

        final List<DataPoint> finalAllPoints = allPoints;
        final List<DataPoint> finalTrainingPoints = trainingPoints;
        final List<DataPoint> finalTestPoints = testPoints;
        final String finalWorkoutMode = (workoutMode != null && !workoutMode.isEmpty()) ? workoutMode : "Базовый мониторинг";

        File baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
        File o2TestDir = new File(baseDir, "O2Test");
        File profileDir = new File(o2TestDir, activeProfileName);
        if (!profileDir.exists()) {
            profileDir.mkdirs();
        }
        final String customPath = profileDir.getAbsolutePath();

        CsvExporter.saveSessionToCsv(context, finalAllPoints, customPath, "", new CsvExporter.ExportCallback() {
            @Override
            public void onSuccess(final String csvFilePath, String csvFileName) {
                if (callback != null) {
                    callback.onLog("Единый CSV-файл сессии успешно сохранен: " + csvFileName);
                }
                proceedWithDatabaseAndPdf(context, prefs, finalTrainingPoints, finalTestPoints, csvFilePath,
                        activeProfileId, activeProfileName, finalWorkoutMode, trainingTargetX, sessionStartTime, currentPolarHr, currentSpo2,
                        lastPstiScore, lastPstiLfHfRatio, baselineLfHf, cycleLfHfValues,
                        dbExecutor, hrvService, isBound, callback);
            }

            @Override
            public void onError(String errorMessage) {
                if (callback != null) {
                    callback.onLog("Ошибка сохранения CSV: " + errorMessage);
                }
                proceedWithDatabaseAndPdf(context, prefs, finalTrainingPoints, finalTestPoints, "",
                        activeProfileId, activeProfileName, finalWorkoutMode, trainingTargetX, sessionStartTime, currentPolarHr, currentSpo2,
                        lastPstiScore, lastPstiLfHfRatio, baselineLfHf, cycleLfHfValues,
                        dbExecutor, hrvService, isBound, callback);
            }
        });
    }

    private static void proceedWithDatabaseAndPdf(final Context context,
                                                  final SharedPreferences prefs,
                                                  final List<DataPoint> trainingPoints,
                                                  final List<DataPoint> testPoints,
                                                  final String csvPath,
                                                  final long activeProfileId,
                                                  final String activeProfileName,
                                                  final String workoutMode,
                                                  final int trainingTargetX,
                                                  final long sessionStartTime,
                                                  final int currentPolarHr,
                                                  final int currentSpo2,
                                                  final double lastPstiScore,
                                                  final double lastPstiRmssdRatio,
                                                  final double baselineLfHf,
                                                  final String cycleLfHfValues,
                                                  final ExecutorService dbExecutor,
                                                  final HrvForegroundService hrvService,
                                                  final boolean isBound,
                                                  final ExportCallback callback) {
        final double lastPstiLfHfRatio = lastPstiRmssdRatio;
        if (activeProfileId == -1L) {
            if (callback != null) {
                Handler mainHandler = new Handler(context.getMainLooper());
                mainHandler.post(() -> callback.onExportFinished(false));
            }
            return;
        }

        final SessionDerivedMetricsEngine derivedEngine =
                (isBound && hrvService != null) ? hrvService.getDerivedMetricsEngine() : null;

        final List<SessionSnapshot> capturedSnapshots;
        final List<Double> serviceEmaSeries;
        final double serviceAvgEma;
        final double serviceRtQl;
        final int serviceTrainingMacroDumpCount;
        final int serviceSegmentRtQlTransitions;
        final int serviceSessionTotalTransitions;
        final double serviceFinalizedTrainingDumps;
        if (isBound && hrvService != null) {
            capturedSnapshots = hrvService.flushSnapshotBuffer();
            serviceEmaSeries = hrvService.getSessionEmaSeries();
            serviceAvgEma = hrvService.getCurrentSessionAvgEma();
            serviceRtQl = hrvService.getCurrentSessionRtQl();
            serviceTrainingMacroDumpCount = hrvService.getTrainingMacroDumpCount();
            serviceSegmentRtQlTransitions = hrvService.getCurrentSegmentRtQlTransitions();
            serviceSessionTotalTransitions = hrvService.getRtQlSessionTotalTransitions();
            serviceFinalizedTrainingDumps = hrvService.getFinalizedTrainingDumps();
        } else {
            capturedSnapshots = new ArrayList<>();
            serviceEmaSeries = new ArrayList<>();
            serviceAvgEma = 0.0;
            serviceRtQl = 0.0;
            serviceTrainingMacroDumpCount = 0;
            serviceSegmentRtQlTransitions = 0;
            serviceSessionTotalTransitions = 0;
            serviceFinalizedTrainingDumps = 0.0;
        }

        File baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
        File o2TestDir = new File(baseDir, "O2Test");
        File profileDir = new File(o2TestDir, activeProfileName);
        if (!profileDir.exists()) {
            profileDir.mkdirs();
        }
        final String customPath = profileDir.getAbsolutePath();

        dbExecutor.execute(() -> {
            Handler mainHandler = new Handler(context.getMainLooper());
            try {
                AppDatabase db = AppDatabase.getInstance(context.getApplicationContext());
                long rawEndTime = System.currentTimeMillis();
                long safeStartTime = Math.max(0L, sessionStartTime);
                final long endTime = Math.max(rawEndTime, safeStartTime);

                List<HrvSnapshotEntity> entityList = new ArrayList<>();
                List<Double> collectedEmaValues = new ArrayList<>();
                int dumpSnapshotsCount = 0;

                if (!capturedSnapshots.isEmpty()) {
                    for (SessionSnapshot snapshot : capturedSnapshots) {
                        String normalizedRatio = HrvSnapshotEntity.normalizeBreathRatio(
                                snapshot.getBreathRatio(),
                                snapshot.isPstiPhase()
                        );
                        boolean isWithoutModulation = snapshot.isWithoutModulation() || snapshot.isPstiPhase();
                        HrvSnapshotEntity entity = new HrvSnapshotEntity(
                                snapshot.getTimestamp(),
                                snapshot.getMetrics(),
                                snapshot.getModulationSec(),
                                snapshot.isPstiPhase(),
                                snapshot.isMacroDump(),
                                isWithoutModulation,
                                snapshot.getSliceIndex(),
                                snapshot.getDumpIndex(),
                                snapshot.getBlockNumber(),
                                snapshot.getPhim(),
                                normalizedRatio,
                                snapshot.getCtp(),
                                snapshot.getCtd(),
                                snapshot.getEma()
                        );
                        boolean hasValidMetrics = snapshot.getMetrics() != null && snapshot.getMetrics().isValid;
                        if (hasValidMetrics) {
                            entityList.add(entity);
                            if (!snapshot.isMacroDump() && !snapshot.isPstiPhase()) {
                                double emaVal = snapshot.getEma();
                                if (!Double.isNaN(emaVal) && !Double.isInfinite(emaVal)) {
                                    collectedEmaValues.add(emaVal);
                                }
                            }
                            if (snapshot.isMacroDump()) {
                                dumpSnapshotsCount++;
                            }
                        } else if (DEBUG) {
                            Log.d(TAG, String.format(Locale.US,
                                    "[EXPORT_MANAGER] Пропущен снимок без валидных метрик (slice=%d, dump=%d, baevskySi=%.2f)",
                                    snapshot.getSliceIndex(), snapshot.getDumpIndex(), entity.getBaevskySi()));
                        }
                    }

                    if (DEBUG) {
                        Log.d(TAG, String.format(Locale.US,
                                "[EXPORT_MANAGER] Буфер выгружен: всего снимков = %d, валидных в БД = %d, из них макро-дампов (isMacroDump=true) = %d",
                                capturedSnapshots.size(), entityList.size(), dumpSnapshotsCount));
                    }

                    if (!entityList.isEmpty()) {
                        db.hrvSnapshotDao().insertAll(entityList);
                        if (DEBUG) {
                            Log.d(TAG, "[EXPORT_MANAGER] Пачка размеченных снимков успешно записана в базу данных.");
                        }
                    }
                }

                List<HrvSnapshotEntity> rawReportSnapshots = db.hrvSnapshotDao().getOrderedSnapshotsForReport(safeStartTime, endTime);
                if (rawReportSnapshots == null || rawReportSnapshots.isEmpty()) {
                    rawReportSnapshots = entityList;
                }

                final List<HrvSnapshotEntity> reportSnapshots = groupAndSortSlicesByDumpIndexAndTime(rawReportSnapshots);

                if (derivedEngine != null) {
                    derivedEngine.syncNRtQlFromEntitySnapshots(reportSnapshots);
                }

                // Единый расчёт сводных агрегатов, данных отчёта и клинического заключения в фоновом потоке БД
                final PdfReportComputedData computedReportData = computePdfReportData(
                        reportSnapshots,
                        trainingPoints,
                        testPoints,
                        lastPstiScore,
                        baselineLfHf
                );
                final ClinicalConclusionBuilder.SessionSummaryMetrics summaryMetrics =
                        computedReportData.summaryMetrics;
                final ClinicalConclusionBuilder.ConclusionResult conclusionResult =
                        ClinicalConclusionBuilder.build(summaryMetrics, null);

                if (DEBUG) {
                    Log.d(TAG, String.format(Locale.US,
                            "[EXPORT_MANAGER] Заключение (%s): %s",
                            conclusionResult.source.name(), conclusionResult.title));
                }

                double fallbackDirectRtRt = computeDirectMacroDumpRtRtPct(reportSnapshots);
                double fallbackAvgEma = calculateMeanEma(
                        (!serviceEmaSeries.isEmpty()) ? serviceEmaSeries : collectedEmaValues
                );

                final double finalRtRt;
                final double finalAvgEma;
                final double finalRtQl;

                if (derivedEngine != null) {
                    SessionDerivedMetricsEngine.ReportExportMetrics exportMetrics =
                            derivedEngine.exportForReport(
                                    serviceEmaSeries,
                                    serviceAvgEma,
                                    reportSnapshots,
                                    fallbackDirectRtRt
                            );
                    finalRtRt = toDirectRtRt(
                            Double.isNaN(exportMetrics.finalRtRt) ? fallbackDirectRtRt : exportMetrics.finalRtRt
                    );
                    finalAvgEma = (!serviceEmaSeries.isEmpty())
                            ? serviceAvgEma
                            : (Double.isNaN(exportMetrics.finalAvgEma) ? fallbackAvgEma : exportMetrics.finalAvgEma);
                    finalRtQl = exportMetrics.snapshotRtQl;

                    if (DEBUG) {
                        Log.d(TAG, String.format(Locale.US,
                                "[EXPORT_MANAGER] Сверка с Engine: snapshotRtQl=%.2f, engineRtQl=%.2f, snapshotNRtQl=%d, engineNRtQl=%d",
                                exportMetrics.snapshotRtQl,
                                exportMetrics.engineRtQl,
                                exportMetrics.snapshotNRtQl,
                                exportMetrics.engineNRtQl));
                    }
                } else {
                    List<Double> effectiveEmaSeries = (!serviceEmaSeries.isEmpty()) ? serviceEmaSeries : collectedEmaValues;
                    double computedRawRtRt = Double.NaN;
                    if (!effectiveEmaSeries.isEmpty()) {
                        computedRawRtRt = HrvCalculator.calculateRetentionRatePct(
                                effectiveEmaSeries,
                                HrvCalculator.DEFAULT_RETENTION_THRESHOLD
                        );
                    }
                    if (Double.isNaN(computedRawRtRt) || Double.isInfinite(computedRawRtRt)) {
                        computedRawRtRt = Double.isNaN(fallbackDirectRtRt) ? 0.0 : fallbackDirectRtRt;
                    }
                    finalRtRt = toDirectRtRt(computedRawRtRt);
                    finalAvgEma = (!serviceEmaSeries.isEmpty()) ? serviceAvgEma : fallbackAvgEma;
                    finalRtQl = computeSessionRtQlFromSnapshots(reportSnapshots);
                }

                if (DEBUG) {
                    Log.d(TAG, String.format(Locale.US,
                            "[EXPORT_MANAGER] Итоговый RtRt (единый источник): %s",
                            formatDirectRtRt(finalRtRt)));
                }

                String finalRetentionSign = resolveRetentionSign(finalAvgEma);

                if (DEBUG) {
                    Log.d(TAG, String.format(Locale.US,
                            "[EXPORT_MANAGER] Итоговый RtQl (по микросрезам): %.2f | serviceRtQl: %.2f (тренировочных дампов: %d, финализировано: %.2f, переходов сегмент/сессия: %d/%d)",
                            finalRtQl,
                            serviceRtQl,
                            serviceTrainingMacroDumpCount,
                            serviceFinalizedTrainingDumps,
                            serviceSegmentRtQlTransitions,
                            serviceSessionTotalTransitions));
                }

                SessionEntity session = new SessionEntity(
                        0L,
                        activeProfileId,
                        workoutMode,
                        sessionStartTime,
                        endTime,
                        currentPolarHr > 0 ? currentPolarHr : 75,
                        currentSpo2 > 0 ? currentSpo2 : 98,
                        45.0,
                        50.0,
                        1.2,
                        35.0,
                        "",
                        csvPath,
                        lastPstiScore,
                        lastPstiLfHfRatio,
                        baselineLfHf,
                        cycleLfHfValues,
                        finalRtRt,
                        finalAvgEma,
                        finalRetentionSign,
                        finalRtQl
                );
                long sessionId = db.sessionDao().insertSessionSync(session);

                List<Integer> sessionRrList = new ArrayList<>();
                for (DataPoint dp : trainingPoints) {
                    if (dp.rrMs > 0) {
                        sessionRrList.add(dp.rrMs);
                    }
                }
                for (DataPoint dp : testPoints) {
                    if (dp.rrMs > 0) {
                        sessionRrList.add(dp.rrMs);
                    }
                }

                List<SessionEntity> profileSessions = db.sessionDao().getSessionsByProfileSync(activeProfileId);
                int calculatedSessionNumber = profileSessions.size();

                double persistedRtQlValue = finalRtQl;
                for (SessionEntity storedSession : profileSessions) {
                    if (storedSession != null && storedSession.getId() == sessionId) {
                        double dbRtQl = storedSession.getRtQl();
                        if (!Double.isNaN(dbRtQl) && !Double.isInfinite(dbRtQl)) {
                            persistedRtQlValue = Math.max(0.0, dbRtQl);
                        }
                        break;
                    }
                }
                final double persistedSessionRtQl = persistedRtQlValue;

                if (callback != null) {
                    callback.onLog("Сессия #" + calculatedSessionNumber + " зарегистрирована в БД. Индекс PSTI: " +
                            String.format(Locale.US, "%.1f%%", lastPstiScore) + String.format(Locale.US, " [Дампов в БД: %d]", dumpSnapshotsCount));
                }

                List<Double> pstiHistory = new ArrayList<>();
                List<Double> rtQlHistory = new ArrayList<>();
                for (int i = profileSessions.size() - 1; i >= 0; i--) {
                    SessionEntity histSession = profileSessions.get(i);
                    pstiHistory.add(histSession.getPstiScore());
                    double histRtQl = histSession.getRtQl();
                    rtQlHistory.add((!Double.isNaN(histRtQl) && !Double.isInfinite(histRtQl))
                            ? Math.max(0.0, histRtQl)
                            : 0.0);
                }
                if (pstiHistory.isEmpty() || pstiHistory.get(pstiHistory.size() - 1) != lastPstiScore) {
                    pstiHistory.add(lastPstiScore);
                    rtQlHistory.add(persistedSessionRtQl);
                }

                mainHandler.post(() -> PdfExporter.generateHrvPdfReport(
                        context,
                        activeProfileName,
                        workoutMode,
                        trainingTargetX,
                        sessionStartTime,
                        endTime,
                        reportSnapshots,
                        sessionRrList,
                        trainingPoints,
                        testPoints,
                        customPath,
                        lastPstiScore,
                        lastPstiLfHfRatio,
                        pstiHistory,
                        rtQlHistory,
                        finalRtRt,
                        persistedSessionRtQl,
                        baselineLfHf,
                        conclusionResult,
                        computedReportData,
                        new PdfExporter.PdfExportCallback() {
                            @Override
                            public void onSuccess(String pdfFilePath, String fileNamePdf) {
                                dbExecutor.execute(() -> {
                                    db.sessionDao().updatePathsSync(sessionId, pdfFilePath, csvPath);
                                    mainHandler.post(() -> {
                                        if (callback != null) {
                                            callback.onLog("PDF успешно создан в папке профиля: " + fileNamePdf);
                                            callback.onExportFinished(true);
                                        }
                                        Toast.makeText(context, "Сессия и отчеты сохранены в папку профиля", Toast.LENGTH_LONG).show();
                                    });
                                });
                            }

                            @Override
                            public void onError(String errorMessage) {
                                if (callback != null) {
                                    callback.onLog("Ошибка создания PDF: " + errorMessage);
                                    callback.onExportFinished(false);
                                }
                            }
                        }
                ));

            } catch (Exception e) {
                if (callback != null) {
                    callback.onLog("Ошибка записи сессии в БД: " + e.getMessage());
                    mainHandler.post(() -> callback.onExportFinished(false));
                }
            }
        });
    }

    private static PdfReportComputedData computePdfReportData(
            List<HrvSnapshotEntity> orderedSlices,
            List<DataPoint> trainingPoints,
            List<DataPoint> testPoints,
            double pstiScore,
            double baselineLfHf
    ) {
        ClinicalConclusionBuilder.SessionSummaryMetrics summaryMetrics =
                computeSessionSummaryMetrics(orderedSlices, pstiScore);
        List<HrvSnapshotEntity> logSnapshots = buildReportLogSnapshots(orderedSlices);
        boolean[] phaseSlipRows = computePhaseSlipRows(logSnapshots);
        double zeroModLfHf = computeZeroModLfHf(orderedSlices, baselineLfHf);
        double maxLfHf = computeMaxLfHf(logSnapshots, phaseSlipRows);
        String spo2Summary = formatSpo2Summary(trainingPoints, testPoints);

        return new PdfReportComputedData(
                summaryMetrics,
                zeroModLfHf,
                maxLfHf,
                spo2Summary,
                logSnapshots,
                phaseSlipRows
        );
    }

    private static List<HrvSnapshotEntity> buildReportLogSnapshots(List<HrvSnapshotEntity> orderedSlices) {
        List<HrvSnapshotEntity> logSnapshots = new ArrayList<>();
        if (orderedSlices == null || orderedSlices.isEmpty()) {
            return logSnapshots;
        }
        Set<Integer> processedPstiDumps = new HashSet<>();
        for (int i = 0; i < orderedSlices.size(); i++) {
            HrvSnapshotEntity s = orderedSlices.get(i);
            if (s == null) continue;
            if (!s.isPstiPhase()) {
                if (!s.isMacroDump()) {
                    logSnapshots.add(s);
                }
            } else {
                if (s.isMacroDump()) {
                    if (!processedPstiDumps.contains(s.getDumpIndex())) {
                        processedPstiDumps.add(s.getDumpIndex());
                        logSnapshots.add(s);
                    }
                }
            }
        }
        return logSnapshots;
    }

    private static boolean[] computePhaseSlipRows(List<HrvSnapshotEntity> logSnapshots) {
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

    private static double computeZeroModLfHf(List<HrvSnapshotEntity> slices, double baselineLfHf) {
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
            if (Double.isNaN(val) || Double.isInfinite(val) || val <= 0.0) continue;

            if (s.isPstiPhase() && hasBaseline && val > baselineLfHf) {
                val = baselineLfHf;
            }
            sum += val;
            count++;
        }
        return count > 0 ? (sum / count) : (hasBaseline ? baselineLfHf : 0.0);
    }

    private static double computeMaxLfHf(List<HrvSnapshotEntity> logSnapshots, boolean[] phaseSlipRows) {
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

    private static String formatSpo2Summary(List<DataPoint> trainingPoints, List<DataPoint> testPoints) {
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

    private static ClinicalConclusionBuilder.SessionSummaryMetrics computeSessionSummaryMetrics(
            List<HrvSnapshotEntity> orderedSlices,
            double pstiScore
    ) {
        double avgRmssd = 0.0;
        double avgSdnn = 0.0;
        double avgSi = 0.0;
        double avgLfHf = 0.0;
        double avgTp = 0.0;
        double avgSampEn = 0.0;
        double avgDfa = 0.0;
        int validCount = 0;

        if (orderedSlices != null && !orderedSlices.isEmpty()) {
            for (HrvSnapshotEntity s : orderedSlices) {
                if (s == null || s.getBaevskySi() <= 0) continue;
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

        double iaPercent = Math.max(0.0, Math.min(100.0, (avgLfHf - 1.0) * 100.0));
        return new ClinicalConclusionBuilder.SessionSummaryMetrics(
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
    }

    private static List<HrvSnapshotEntity> groupAndSortSlicesByDumpIndexAndTime(List<HrvSnapshotEntity> source) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }

        List<HrvSnapshotEntity> sortedCopy = new ArrayList<>(source);
        Collections.sort(sortedCopy, new Comparator<HrvSnapshotEntity>() {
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

        Map<Integer, List<HrvSnapshotEntity>> groupedByDump = new LinkedHashMap<>();
        for (HrvSnapshotEntity item : sortedCopy) {
            if (item == null) continue;
            int idx = item.getDumpIndex();
            List<HrvSnapshotEntity> group = groupedByDump.get(idx);
            if (group == null) {
                group = new ArrayList<>();
                groupedByDump.put(idx, group);
            }
            group.add(item);
        }

        List<HrvSnapshotEntity> result = new ArrayList<>(sortedCopy.size());
        for (List<HrvSnapshotEntity> group : groupedByDump.values()) {
            result.addAll(group);
        }
        return result;
    }

    private static double computeDirectMacroDumpRtRtPct(List<HrvSnapshotEntity> slices) {
        if (slices == null || slices.isEmpty()) {
            return 0.0;
        }

        Map<Integer, List<Double>> microEmaByDump = new LinkedHashMap<>();
        for (HrvSnapshotEntity slice : slices) {
            if (slice == null) continue;
            if (slice.isPstiPhase()) continue;

            double emaVal = slice.getEma();
            if (Double.isNaN(emaVal) || Double.isInfinite(emaVal)) continue;

            int dumpIdx = slice.getDumpIndex();
            List<Double> list = microEmaByDump.get(dumpIdx);
            if (list == null) {
                list = new ArrayList<>();
                microEmaByDump.put(dumpIdx, list);
            }
            list.add(emaVal);
        }

        List<Double> macroDumpMeanEmas = new ArrayList<>();
        for (List<Double> dumpMicroEmas : microEmaByDump.values()) {
            double meanEma = calculateMeanEma(dumpMicroEmas);
            if (!Double.isNaN(meanEma) && !Double.isInfinite(meanEma)) {
                macroDumpMeanEmas.add(meanEma);
            }
        }

        if (macroDumpMeanEmas.isEmpty()) {
            return 0.0;
        }

        double rtRtFact = HrvCalculator.calculateRetentionRatePct(
                macroDumpMeanEmas,
                HrvCalculator.DEFAULT_RETENTION_THRESHOLD
        );
        if (Double.isNaN(rtRtFact) || Double.isInfinite(rtRtFact)) {
            return 0.0;
        }
        return toDirectRtRt(rtRtFact);
    }

    private static double calculateMeanEma(List<Double> values) {
        if (values == null || values.isEmpty()) return 0.0;
        double sum = 0.0;
        int count = 0;
        for (Double v : values) {
            if (v != null && !Double.isNaN(v) && !Double.isInfinite(v)) {
                sum += v;
                count++;
            }
        }
        return count > 0 ? sum / count : 0.0;
    }

    private static String resolveRetentionSign(double avgEma) {
        if (Double.isNaN(avgEma) || Double.isInfinite(avgEma) || Math.abs(avgEma) < 1e-6) {
            return "";
        }
        return avgEma > 0.0 ? "+" : "-";
    }

    public static void exportDatabaseBackup(Context context, File backupFile, ExecutorService dbExecutor, ExportCallback callback) {
        Runnable exportRunnable = () -> {
            dbExecutor.execute(() -> {
                try {
                    File dbFile = context.getDatabasePath("synergy_database");
                    if (!dbFile.exists()) {
                        Handler mainHandler = new Handler(context.getMainLooper());
                        mainHandler.post(() -> Toast.makeText(context, "Файл базы данных не найден!", Toast.LENGTH_SHORT).show());
                        return;
                    }

                    File exportDir = backupFile.getParentFile();
                    if (exportDir != null && !exportDir.exists()) {
                        exportDir.mkdirs();
                    }

                    File tempZip = new File(exportDir, "temp_backup.zip");
                    if (tempZip.exists()) tempZip.delete();

                    try (FileOutputStream fos = new FileOutputStream(tempZip);
                         ZipOutputStream zos = new ZipOutputStream(fos)) {

                        addFileToZip(dbFile, "o2test_backup.db", zos);

                        File walFile = new File(dbFile.getParentFile(), "synergy_database-wal");
                        if (walFile.exists()) {
                            addFileToZip(walFile, "o2test_backup.db-wal", zos);
                        }

                        File shmFile = new File(dbFile.getParentFile(), "synergy_database-shm");
                        if (shmFile.exists()) {
                            addFileToZip(shmFile, "o2test_backup.db-shm", zos);
                        }

                        File[] children = exportDir.listFiles();
                        if (children != null) {
                            for (File child : children) {
                                if (child.equals(backupFile) || child.equals(tempZip)) {
                                    continue;
                                }
                                addRecursiveToZip(exportDir, child, zos);
                            }
                        }
                    }

                    if (backupFile.exists()) {
                        backupFile.delete();
                    }
                    if (!tempZip.renameTo(backupFile)) {
                        copyFile(tempZip, backupFile);
                        tempZip.delete();
                    }

                    File oldDb = new File(exportDir, "o2test_backup.db");
                    if (oldDb.exists()) oldDb.delete();
                    File oldWal = new File(exportDir, "o2test_backup.db-wal");
                    if (oldWal.exists()) oldWal.delete();
                    File oldShm = new File(exportDir, "o2test_backup.db-shm");
                    if (oldShm.exists()) oldShm.delete();

                    Handler mainHandler = new Handler(context.getMainLooper());
                    mainHandler.post(() -> {
                        if (callback != null) {
                            callback.onLog("[БЭКАП] Полный архив успешно создан: " + backupFile.getAbsolutePath());
                        }
                        Toast.makeText(context, "Экспорт бэкапа выполнен успешно", Toast.LENGTH_LONG).show();
                    });
                } catch (Exception e) {
                    e.printStackTrace();
                    Handler mainHandler = new Handler(context.getMainLooper());
                    mainHandler.post(() -> Toast.makeText(context, "Ошибка экспорта: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
        };

        if (backupFile.exists()) {
            new AlertDialog.Builder(context)
                .setTitle(getCenteredTitle("⚠️ [ВНИМАНИЕ!]"))
                .setMessage("Файл бэкапа уже существует. Перезаписать ранее созданную версию?")
                .setPositiveButton("Да", (d, w) -> exportRunnable.run())
                .setNegativeButton("Отмена", null)
                .show();
        } else {
            exportRunnable.run();
        }
    }

    public static void importDatabaseBackup(Context context, File backupFile, ExecutorService dbExecutor, ExportCallback callback) {
        new AlertDialog.Builder(context)
            .setTitle(getCenteredTitle("⚠️ [ВНИМАНИЕ!]"))
            .setMessage("Импорт бэкапа перезапишет текущие профили и сессии. Продолжить?")
            .setPositiveButton("Да", (d, w) -> {
                dbExecutor.execute(() -> {
                    try {
                        File exportDir = backupFile.getParentFile();
                        if (exportDir == null || !exportDir.exists()) {
                            return;
                        }

                        unzipFolder(backupFile, exportDir);

                        File extractedDb = new File(exportDir, "o2test_backup.db");
                        if (!extractedDb.exists()) {
                            Handler mainHandler = new Handler(context.getMainLooper());
                            mainHandler.post(() -> Toast.makeText(context, "В архиве не найден файл базы данных!", Toast.LENGTH_LONG).show());
                            return;
                        }

                        try {
                            AppDatabase.getInstance(context.getApplicationContext()).close();
                        } catch (Exception ignored) {}

                        try {
                            java.lang.reflect.Field instanceField = AppDatabase.class.getDeclaredField("INSTANCE");
                            instanceField.setAccessible(true);
                            instanceField.set(null, null);
                        } catch (Exception ignored) {
                            try {
                                java.lang.reflect.Method resetMethod = AppDatabase.class.getMethod("resetInstance");
                                resetMethod.invoke(null);
                            } catch (Exception ignored2) {}
                        }

                        File dbFile = context.getDatabasePath("synergy_database");
                        try (FileChannel src = new FileInputStream(extractedDb).getChannel();
                             FileChannel dst = new FileOutputStream(dbFile).getChannel()) {
                            dst.transferFrom(src, 0, src.size());
                        }

                        File extractedWal = new File(exportDir, "o2test_backup.db-wal");
                        File walFile = new File(dbFile.getParentFile(), "synergy_database-wal");
                        if (extractedWal.exists()) {
                            try (FileChannel src = new FileInputStream(extractedWal).getChannel();
                                 FileChannel dst = new FileOutputStream(walFile).getChannel()) {
                                dst.transferFrom(src, 0, src.size());
                            }
                            extractedWal.delete();
                        } else if (walFile.exists()) {
                            walFile.delete();
                        }

                        File extractedShm = new File(exportDir, "o2test_backup.db-shm");
                        File shmFile = new File(dbFile.getParentFile(), "synergy_database-shm");
                        if (extractedShm.exists()) {
                            try (FileChannel src = new FileInputStream(extractedShm).getChannel();
                                 FileChannel dst = new FileOutputStream(shmFile).getChannel()) {
                                dst.transferFrom(src, 0, src.size());
                            }
                            extractedShm.delete();
                        } else if (shmFile.exists()) {
                            shmFile.delete();
                        }

                        extractedDb.delete();

                        Handler mainHandler = new Handler(context.getMainLooper());
                        mainHandler.post(() -> {
                            if (callback != null) {
                                callback.onLog("[БЭКАП] База данных и отчеты сессий успешно восстановлены из архива.");
                            }
                            Toast.makeText(context, "Импорт выполнен успешно!", Toast.LENGTH_LONG).show();
                        });
                    } catch (IOException e) {
                        if (callback != null) {
                            callback.onLog("[БЭКАП] Ошибка импорта базы данных: " + e.getMessage());
                        }
                        e.printStackTrace();
                        Handler mainHandler = new Handler(context.getMainLooper());
                        mainHandler.post(() -> Toast.makeText(context, "Ошибка импорта: " + e.getMessage(), Toast.LENGTH_LONG).show());
                    }
                });
            })
            .setNegativeButton("Отмена", null)
            .show();
    }

    private static void addFileToZip(File file, String entryName, ZipOutputStream zos) throws IOException {
        zos.putNextEntry(new ZipEntry(entryName));
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buffer = new byte[1024];
            int length;
            while ((length = fis.read(buffer)) >= 0) {
                zos.write(buffer, 0, length);
            }
        }
        zos.closeEntry();
    }

    private static void addRecursiveToZip(File rootFolder, File file, ZipOutputStream zos) throws IOException {
        String filePath = file.getAbsolutePath();
        String rootPath = rootFolder.getAbsolutePath();
        String zipEntryName = filePath.substring(rootPath.length() + 1);

        if (file.isDirectory()) {
            zos.putNextEntry(new ZipEntry(zipEntryName + "/"));
            zos.closeEntry();
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    addRecursiveToZip(rootFolder, child, zos);
                }
            }
        } else {
            addFileToZip(file, zipEntryName, zos);
        }
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    private static void copyFile(File src, File dst) throws IOException {
        try (FileChannel in = new FileInputStream(src).getChannel();
             FileChannel out = new FileOutputStream(dst).getChannel()) {
            out.transferFrom(in, 0, in.size());
        }
    }

    private static void unzipFolder(File zipFile, File targetFolder) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zipFile))) {
            ZipEntry zipEntry = zis.getNextEntry();
            while (zipEntry != null) {
                File newFile = new File(targetFolder, zipEntry.getName());
                if (zipEntry.isDirectory()) {
                    if (!newFile.isDirectory() && !newFile.mkdirs()) {
                        throw new IOException("Failed to create directory " + newFile);
                    }
                } else {
                    File parent = newFile.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                        throw new IOException("Failed to create directory " + parent);
                    }
                    try (FileOutputStream fos = new FileOutputStream(newFile)) {
                        byte[] bytes = new byte[1024];
                        int length;
                        while ((length = zis.read(bytes)) >= 0) {
                            fos.write(bytes, 0, length);
                        }
                    }
                }
                zipEntry = zis.getNextEntry();
            }
            zis.closeEntry();
        }
    }
}
