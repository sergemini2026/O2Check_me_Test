package com.local.o2test;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Единый строитель строки маркера сессии (блок 1) и итогового клинического
 * заключения (блок 7) для отчётов ВСР.
 * <p>
 * Базовый режим — детерминированный rule-engine, полностью повторяющий
 * текущие сценарии оценки. Опциональный {@link LocalAiConclusionProvider}
 * позволяет подключить локальную офлайн-модель с безопасным откатом к
 * rule-engine при недоступности или некорректном ответе AI.
 */
public final class ClinicalConclusionBuilder {

    public enum Source {
        RULE_ENGINE,
        LOCAL_AI
    }

    /**
     * Сводные агрегаты сессии, вычисленные в едином порядке по срезам.
     */
    public static final class SessionSummaryMetrics {
        public final double avgRmssd;
        public final double avgSdnn;
        public final double avgSi;
        public final double avgLfHf;
        public final double iaPercent;
        public final double avgTp;
        public final double avgSampEn;
        public final double avgDfa;
        public final double pstiScore;
        public final int validSnapshotCount;

        public SessionSummaryMetrics(
                double avgRmssd,
                double avgSdnn,
                double avgSi,
                double avgLfHf,
                double iaPercent,
                double avgTp,
                double avgSampEn,
                double avgDfa,
                double pstiScore,
                int validSnapshotCount
        ) {
            this.avgRmssd = sanitizeNonNegative(avgRmssd);
            this.avgSdnn = sanitizeNonNegative(avgSdnn);
            this.avgSi = sanitizeNonNegative(avgSi);
            this.avgLfHf = sanitizeNonNegative(avgLfHf);
            this.iaPercent = clamp(sanitizeNonNegative(iaPercent), 0.0, 100.0);
            this.avgTp = sanitizeNonNegative(avgTp);
            this.avgSampEn = sanitizeNonNegative(avgSampEn);
            this.avgDfa = sanitizeNonNegative(avgDfa);
            this.pstiScore = sanitizeNonNegative(pstiScore);
            this.validSnapshotCount = Math.max(0, validSnapshotCount);
        }
    }

    /**
     * Результат формирования маркера блока 1 и заключения блока 7.
     */
    public static final class ConclusionResult {
        @NonNull
        public final String title;
        @NonNull
        public final String description;
        @NonNull
        public final String colorHex;
        @NonNull
        public final Source source;

        public ConclusionResult(
                @NonNull String title,
                @NonNull String description,
                @NonNull String colorHex,
                @NonNull Source source
        ) {
            this.title = title;
            this.description = description;
            this.colorHex = normalizeHexColor(colorHex);
            this.source = source;
        }
    }

    /**
     * Контракт для будущей интеграции локального офлайн-движка анализа.
     */
    public interface LocalAiConclusionProvider {
        @Nullable
        ConclusionResult generateConclusion(@NonNull SessionSummaryMetrics metrics);
    }

    private static final String COLOR_RIGID_MOBILIZATION = "#991B1B";
    private static final String COLOR_WARN_AMBER = "#B45309";
    private static final String COLOR_VAGOTONIA = "#047857";
    private static final String COLOR_NORM = "#0284C7";
    private static final String COLOR_OVERSTRAIN = "#B91C1C";

    private ClinicalConclusionBuilder() {
    }

    /**
     * Формирует итоговое заключение по готовым агрегатам сессии.
     * Если задан {@code aiProvider} и возвращает валидный результат, используется он;
     * в противном случае применяется детерминированный rule-engine.
     */
    @NonNull
    public static ConclusionResult build(
            @NonNull SessionSummaryMetrics metrics,
            @Nullable LocalAiConclusionProvider aiProvider
    ) {
        if (aiProvider != null) {
            try {
                ConclusionResult aiResult = aiProvider.generateConclusion(metrics);
                if (isValidResult(aiResult)) {
                    return new ConclusionResult(
                            aiResult.title.trim(),
                            aiResult.description.trim(),
                            aiResult.colorHex,
                            Source.LOCAL_AI
                    );
                }
            } catch (Exception ignored) {
                // Безопасный откат к детерминированному rule-engine без прерывания экспорта.
            }
        }
        return buildByRules(metrics);
    }

    /**
     * Детерминированный расчёт маркера блока 1 и заключения блока 7
     * по согласованным правилам ВСР.
     */
    @NonNull
    public static ConclusionResult buildByRules(@NonNull SessionSummaryMetrics metrics) {
        double avgRmssd = metrics.avgRmssd;
        double avgSdnn = metrics.avgSdnn;
        double avgSi = metrics.avgSi;
        double avgLfHf = metrics.avgLfHf;
        double iaPercent = metrics.iaPercent;

        boolean lowRmssd = (avgRmssd > 0.0 && avgRmssd < 20.0);
        boolean noModulation = (iaPercent < 5.0 && avgLfHf < 1.05);
        boolean machineOrLowVar = lowRmssd || (avgSdnn > 0.0 && avgSdnn < 25.0 && avgSi >= 500.0);

        String title;
        String description;
        String colorHex;

        if (machineOrLowVar && noModulation) {
            if (avgSi >= 1500.0) {
                title = "ЖЁСТКАЯ МОБИЛИЗАЦИЯ (Ригидный ритм / «машинный» профиль)";
                description = "Признаки жёсткой мобилизации и высокой ригидности ритма на фоне отсутствия модуляции. "
                        + "Указывает на выраженный стресс, переутомление или недомогание "
                        + "(вирусное недомогание/простуда, физическое утомление, сонливость); "
                        + "при включении модуляции ожидается переход в когерентность.";
                colorHex = COLOR_RIGID_MOBILIZATION;
            } else {
                title = "ПОВЫШЕННОЕ НАПРЯЖЕНИЕ (Сниженная вариабельность / стресс или недомогание)";
                description = "Состояние повышенного напряжения регуляторных систем при низком RMSSD и отсутствии модуляции. "
                        + "Может отражать стресс, переутомление или начальное недомогание; "
                        + "при включении модуляции возможен переход в когерентность.";
                colorHex = COLOR_WARN_AMBER;
            }
        } else if (avgSi < 50.0) {
            title = "ВАГОТОНИЯ (Парасимпатическое преобладание)";
            description = "Выраженное преобладание парасимпатического отдела. "
                    + "Организм находится в зоне глубокого восстановления, отдыха или спортивной брадикардии.";
            colorHex = COLOR_VAGOTONIA;
        } else if (avgSi <= 150.0) {
            title = "НОРМА (Сбалансированная вегетативная регуляция)";
            description = "Оптимальный уровень адаптационных резервов. "
                    + "Вегетативная нервная система сбалансирована, нагрузка переносится гармонично.";
            colorHex = COLOR_NORM;
        } else if (avgSi <= 500.0) {
            title = "УМЕРЕННЫЙ СТРЕСС / СИМПАТИКОТОНИЯ";
            description = "Преобладание симпатического тонуса. "
                    + "Указывает на мобилизацию ресурсов, активную работу, умеренную нагрузку или начальную фазу утомления.";
            colorHex = COLOR_WARN_AMBER;
        } else {
            title = "ВЫРАЖЕННОЕ ПЕРЕНАПРЯЖЕНИЕ / СТРЕСС";
            description = "Резкое снижение адаптационного потенциала, перенапряжение регуляторных систем. "
                    + "Рекомендован отдых, контроль нагрузки и пауза для восстановления.";
            colorHex = COLOR_OVERSTRAIN;
        }

        return new ConclusionResult(title, description, colorHex, Source.RULE_ENGINE);
    }

    /**
     * Формирует компактный текстовый контекст метрик для передачи в локальный AI-движок.
     */
    @NonNull
    public static String toAiPromptContext(@NonNull SessionSummaryMetrics metrics) {
        return String.format(
                Locale.US,
                "IA=%.1f%%, PSTI=%.1f%%, SI=%.1f, SampEn=%.2f, DFA=%.2f, RMSSD=%.1f, SDNN=%.1f, LF/HF=%.2f, TP=%.0f, validSlices=%d",
                metrics.iaPercent,
                metrics.pstiScore,
                metrics.avgSi,
                metrics.avgSampEn,
                metrics.avgDfa,
                metrics.avgRmssd,
                metrics.avgSdnn,
                metrics.avgLfHf,
                metrics.avgTp,
                metrics.validSnapshotCount
        );
    }

    private static boolean isValidResult(@Nullable ConclusionResult result) {
        if (result == null) return false;
        return !result.title.trim().isEmpty() && !result.description.trim().isEmpty();
    }

    @NonNull
    private static String normalizeHexColor(@Nullable String hex) {
        if (hex == null) return COLOR_NORM;
        String trimmed = hex.trim();
        if (trimmed.matches("^#[0-9A-Fa-f]{6}$") || trimmed.matches("^#[0-9A-Fa-f]{8}$")) {
            return trimmed;
        }
        return COLOR_NORM;
    }

    private static double sanitizeNonNegative(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0.0) {
            return 0.0;
        }
        return value;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
