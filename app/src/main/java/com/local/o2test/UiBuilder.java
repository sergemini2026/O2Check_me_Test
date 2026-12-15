package com.local.o2test;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import com.local.o2test.db.entity.ProfileEntity;
import com.local.o2test.db.entity.SessionEntity;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class UiBuilder {

    private static final int PACER_RIM_ORANGE_COLOR = 0xFFFF6D00;
    private static final int PRESET_BUTTON_TEXT_COLOR = 0xFF0F172A;
    private static final int TOP_METRICS_TEXT_SIZE_SP = 13;

    public interface ProfileCallback {
        void onProfileSelected(ProfileEntity profile);
    }

    /**
     * Контейнер кнопки ТЕСТ с надежным управлением видимостью подложек (FrameLayout).
     */
    public static class TestButtonContainer extends FrameLayout {
        private View bgGradient;
        private View bgChevron;
        private TextView tvLabel;

        public TestButtonContainer(Context context) {
            super(context);

            // Слой 1: Кнопка с заливкой (розовый градиент)
            bgGradient = new View(context);
            bgGradient.setBackgroundResource(R.drawable.bg_test_button_pink_gradient);
            addView(bgGradient, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

            // Слой 2: Кнопка без заливки (шеврон)
            bgChevron = new View(context);
            bgChevron.setBackgroundResource(R.drawable.bg_test_button_chevron);
            addView(bgChevron, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

            // Слой 3: Текстовая метка «ТЕСТ» всегда поверх подложек
            tvLabel = new TextView(context);
            tvLabel.setText("ТЕСТ");
            tvLabel.setTextSize(11);
            tvLabel.setTextColor(Color.WHITE);
            tvLabel.setGravity(Gravity.CENTER);

            FrameLayout.LayoutParams textParams = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
            // Добавляем отступ сверху 13 dp
            int topMarginPx = (int) (13 * context.getResources().getDisplayMetrics().density);
            textParams.topMargin = topMarginPx;
            addView(tvLabel, textParams);

            // Инициализация по умолчанию: режим теста не активирован (шеврон виден, градиент скрыт)
            setTestActive(false);
        }

        public void setTestActive(boolean active) {
            if (active) {
                // Режим теста активирован: показываем градиент, скрываем шеврон
                bgGradient.setVisibility(View.VISIBLE);
                bgChevron.setVisibility(View.GONE);
            } else {
                // Режим теста не активирован: показываем шеврон, скрываем градиент
                bgGradient.setVisibility(View.GONE);
                bgChevron.setVisibility(View.VISIBLE);
            }
            // Гарантируем, что текст всегда поверх активной подложки
            tvLabel.bringToFront();
        }

        @Override
        public void setBackgroundResource(int resid) {
            if (resid == R.drawable.bg_test_button_pink_gradient) {
                setTestActive(true);
            } else if (resid == R.drawable.bg_test_button_chevron) {
                setTestActive(false);
            } else {
                super.setBackgroundResource(resid);
            }
        }
    }

    public static class Views {
        public LinearLayout mainLayout;
        public TextView tvLiveMetrics;
        public TrendChartView chartView;
        public TextView tvHrvMetrics;           // Первая строка под графиком: RMSSD  pNN50  LF/HF  TP
        public TextView tvCycleMetrics;         // Вторая строка под графиком: CTp/CTd  RtRt  IA
        public TextView tvStatusValue;
        public TextView tvPhimIndex;            // Индекс PhM над пейсером
        public TextView tvAttractorIndex;       // Индекс Аттрактора (IA)
        public Button btnPreset1of1;          // Кнопка «1/1» над пейсером в его контейнере
        public Button btnPreset1of2;          // Кнопка «1/2» над пейсером в его контейнере
        public TestButtonContainer btnTest;     // Контейнер кнопки ТЕСТ внутри пейсера
        public TextView tvLog;
        public ScrollView logScrollView;
        public ImageButton btnHeart;
        public Button btnReconnect;
        public Button btnSave;
        public Button btnSettings;
        public Button btnExit;

        // Кнопки функциональной панели
        public ImageButton btnWorkout;
        public ImageButton btnSessions;
        public ImageButton btnProfiles;

        // Правая половина нижней части экрана с фрактальным пейсером
        public FrameLayout rightPanel;
        public BreatheAnimationView pacerView;
    }

    public static Views buildUi(Context context) {
        Views v = new Views();

        v.mainLayout = new LinearLayout(context);
        v.mainLayout.setOrientation(LinearLayout.VERTICAL);
        v.mainLayout.setPadding(20, 20, 20, 20);

        v.tvLiveMetrics = new TextView(context);
        v.tvLiveMetrics.setTextSize(TOP_METRICS_TEXT_SIZE_SP);
        v.tvLiveMetrics.setGravity(Gravity.CENTER);
        v.mainLayout.addView(v.tvLiveMetrics);

        // --- ВЕРХНЯЯ ПАНЕЛЬ КНОПОК ---
        LinearLayout btnBar = new LinearLayout(context);
        btnBar.setOrientation(LinearLayout.HORIZONTAL);
        btnBar.setPadding(0, 2, 0, 2);

        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        boolean isLandscape = dm.widthPixels > dm.heightPixels;

        // =========================================================================
        // [ДВУХОКОННЫЙ РЕЖИМ / SPLIT-SCREEN] Определение признака двухоконного окна
        // При работе двух приложений в split-screen сохраняется isLandscape = true,
        // но соотношение сторон окна становится более сжатым по высоте (<= 1.35).
        // =========================================================================
        float aspectRatio = (float) dm.widthPixels / Math.max(1, dm.heightPixels);
        boolean isSplitWindow = isLandscape && aspectRatio <= 1.35f;

        int btnBarHeightPx = (int) (52 * dm.density);
        btnBar.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, btnBarHeightPx));

        v.btnReconnect = createButton(context, "Связь", android.R.drawable.ic_popup_sync);
        v.btnSave = createButton(context, "Сохранить", android.R.drawable.ic_menu_save);
        v.btnSettings = createButton(context, "Настройки", android.R.drawable.ic_menu_preferences);
        v.btnExit = createButton(context, "Выход", android.R.drawable.ic_menu_close_clear_cancel);

        btnBar.addView(v.btnReconnect);
        btnBar.addView(v.btnSave);
        btnBar.addView(v.btnSettings);
        btnBar.addView(v.btnExit);
        v.mainLayout.addView(btnBar);

        // --- БЛОК ГРАФИКОВ ---
        v.chartView = new TrendChartView(context);
        LinearLayout.LayoutParams chartParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, isLandscape ? 1.0f : 1.4f);
        v.chartView.setLayoutParams(chartParams);
        v.mainLayout.addView(v.chartView);

        // --- ДВУХСТРОЧНАЯ ПАНЕЛЬ МЕТРИК ПОД ГРАФИКОМ ---
        LinearLayout metricsPanel = new LinearLayout(context);
        metricsPanel.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams metricsPanelParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        metricsPanelParams.topMargin = (int) (4 * dm.density);
        metricsPanel.setLayoutParams(metricsPanelParams);

        // Строка 1: RMSSD  pNN50  LF/HF  TP
        v.tvHrvMetrics = new TextView(context);
        v.tvHrvMetrics.setTextSize(12f);
        v.tvHrvMetrics.setTextColor(Color.WHITE);
        v.tvHrvMetrics.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hrvLine1Params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hrvLine1Params.setMargins(0, 2, 0, 1);
        v.tvHrvMetrics.setLayoutParams(hrvLine1Params);
        v.tvHrvMetrics.setText("RMSSD: --  |  pNN50: --  |  LF/HF: --  |  TP: --");
        metricsPanel.addView(v.tvHrvMetrics);

        // Строка 2: CTp/CTd  RtRt  IA
        v.tvCycleMetrics = new TextView(context);
        v.tvCycleMetrics.setTextSize(12f);
        v.tvCycleMetrics.setTextColor(Color.WHITE);
        v.tvCycleMetrics.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hrvLine2Params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hrvLine2Params.setMargins(0, 1, 0, 2);
        v.tvCycleMetrics.setLayoutParams(hrvLine2Params);
        v.tvCycleMetrics.setText("CTp/CTd: --/--  |  RtRt: --  |  IA: --");
        metricsPanel.addView(v.tvCycleMetrics);

        v.mainLayout.addView(metricsPanel);

        // --- ОБЩИЙ НИЖНИЙ КОНТЕЙНЕР ---
        LinearLayout bottomRootLayout = new LinearLayout(context);
        bottomRootLayout.setOrientation(isLandscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout.LayoutParams bottomRootParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f);
        bottomRootParams.topMargin = (int) (6 * dm.density);
        bottomRootLayout.setLayoutParams(bottomRootParams);

        // --- БЛОК 1: ВЕРХНЯЯ ЧАСТЬ (Статус, Меню) ---
        LinearLayout topControlBlock = new LinearLayout(context);
        topControlBlock.setOrientation(LinearLayout.VERTICAL);
        topControlBlock.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // СТРОКА СТАТУСА
        v.tvStatusValue = new TextView(context);
        v.tvStatusValue.setText("");
        v.tvStatusValue.setTextSize(12);
        v.tvStatusValue.setTextColor(PACER_RIM_ORANGE_COLOR);
        v.tvStatusValue.setGravity(Gravity.CENTER);

        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        statusParams.setMargins(0, 0, 0, 2);
        v.tvStatusValue.setLayoutParams(statusParams);
        topControlBlock.addView(v.tvStatusValue);

        // БЛОК УПРАВЛЕНИЯ МОНИТОРИНГОМ И ТРЕНИРОВКАМИ
        LinearLayout actionPanel = new LinearLayout(context);
        actionPanel.setOrientation(LinearLayout.HORIZONTAL);
        actionPanel.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionPanelParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actionPanelParams.setMargins(0, 2, 0, 4);
        actionPanel.setLayoutParams(actionPanelParams);

        int iconSizePx = (int) (48 * dm.density);

        v.btnWorkout = new ImageButton(context);
        v.btnWorkout.setBackgroundColor(Color.TRANSPARENT);
        v.btnWorkout.setImageResource(R.drawable.ic_workout);
        v.btnWorkout.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.btnWorkout.setLayoutParams(new LinearLayout.LayoutParams(iconSizePx, iconSizePx));
        actionPanel.addView(createActionItem(context, v.btnWorkout, "Тренировки"));

        v.btnSessions = new ImageButton(context);
        v.btnSessions.setBackgroundColor(Color.TRANSPARENT);
        v.btnSessions.setImageResource(R.drawable.ic_sessions);
        v.btnSessions.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.btnSessions.setLayoutParams(new LinearLayout.LayoutParams(iconSizePx, iconSizePx));
        actionPanel.addView(createActionItem(context, v.btnSessions, "Сессии"));

        v.btnProfiles = new ImageButton(context);
        v.btnProfiles.setBackgroundColor(Color.TRANSPARENT);
        v.btnProfiles.setImageResource(R.drawable.ic_profile);
        v.btnProfiles.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.btnProfiles.setLayoutParams(new LinearLayout.LayoutParams(iconSizePx, iconSizePx));
        actionPanel.addView(createActionItem(context, v.btnProfiles, "Профили"));

        v.btnHeart = new ImageButton(context);
        v.btnHeart.setBackgroundColor(Color.TRANSPARENT);
        v.btnHeart.setImageResource(R.drawable.ic_heart_pulse);
        v.btnHeart.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.btnHeart.setAlpha(0.5f);
        v.btnHeart.setLayoutParams(new LinearLayout.LayoutParams(iconSizePx, iconSizePx));
        actionPanel.addView(createActionItem(context, v.btnHeart, "Монитор"));

        topControlBlock.addView(actionPanel);

        // --- ЛОГ И ПЕЙСЕР ---
        v.tvLog = new TextView(context);
        v.tvLog.setTextSize(11);

        v.logScrollView = new ScrollView(context);
        ScrollView.LayoutParams tvLogParams = new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT
        );
        v.tvLog.setLayoutParams(tvLogParams);
        v.logScrollView.addView(v.tvLog);

        // Заголовки над пейсером
        LinearLayout pacerHeaderLayout = new LinearLayout(context);
        pacerHeaderLayout.setOrientation(LinearLayout.HORIZONTAL);
        pacerHeaderLayout.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams headerParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        headerParams.topMargin = (int) (16 * dm.density);
        headerParams.bottomMargin = (int) (6 * dm.density);
        pacerHeaderLayout.setLayoutParams(headerParams);

        v.tvPhimIndex = new TextView(context);
        v.tvPhimIndex.setText("PhM:[--]");
        v.tvPhimIndex.setTextSize(15);
        v.tvPhimIndex.setTextColor(PACER_RIM_ORANGE_COLOR);
        pacerHeaderLayout.addView(v.tvPhimIndex);

        // Правая панель (контейнер пейсера)
        v.rightPanel = new FrameLayout(context);
        LinearLayout.LayoutParams rightPanelParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f);
        v.rightPanel.setLayoutParams(rightPanelParams);

        v.pacerView = new BreatheAnimationView(context);
        FrameLayout.LayoutParams pacerParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
        );
        pacerParams.gravity = Gravity.CENTER;
        v.pacerView.setLayoutParams(pacerParams);
        v.rightPanel.addView(v.pacerView);

        // Верхний ряд кнопок «1/1» и «1/2» внутри rightPanel над циферблатом пейсера.
        // Прижат к верху (TOP) и растянут по ширине контейнера, чтобы расположение остальных
        // элементов и поведение при повороте экрана не менялись.
        LinearLayout pacerTopButtonsRow = new LinearLayout(context);
        pacerTopButtonsRow.setOrientation(LinearLayout.HORIZONTAL);
        pacerTopButtonsRow.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams topRowParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        topRowParams.gravity = Gravity.TOP;
        topRowParams.topMargin = (int) ((isLandscape ? 2 : 4) * dm.density);
        topRowParams.leftMargin = (int) (4 * dm.density);
        topRowParams.rightMargin = (int) (4 * dm.density);
        pacerTopButtonsRow.setLayoutParams(topRowParams);

        int rimBtnSizeDp = isLandscape ? 32 : 36;
        v.btnPreset1of1 = createPacerTopRimButton(context, "1/1", rimBtnSizeDp);
        v.btnPreset1of2 = createPacerTopRimButton(context, "1/2", rimBtnSizeDp);

        View spacerBetweenTopButtons = new View(context);
        spacerBetweenTopButtons.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1.0f));

        pacerTopButtonsRow.addView(v.btnPreset1of1);
        pacerTopButtonsRow.addView(spacerBetweenTopButtons);
        pacerTopButtonsRow.addView(v.btnPreset1of2);
        v.rightPanel.addView(pacerTopButtonsRow);

        // Интеграция TestButtonContainer вместо обычной кнопки
        v.btnTest = new TestButtonContainer(context);

        // =========================================================================
        // [ДВУХОКОННЫЙ РЕЖИМ / SPLIT-SCREEN] Корректирующая смещение переменная для btnTest
        // Базовый отступ в альбомном режиме = 6 dp; в двухоконном режиме уменьшаем на 10 dp.
        // Меняйте splitWindowTestBtnOffsetDp при подборе точного положения кнопки «ТЕСТ».
        // =========================================================================
        int landscapeTestBtnMarginDp = -2;
        int portraitTestBtnMarginDp = 32;
        int splitWindowTestBtnOffsetDp = 6;
        int effectiveTestBtnMarginDp = !isLandscape
                ? portraitTestBtnMarginDp
                : (isSplitWindow ? (landscapeTestBtnMarginDp + splitWindowTestBtnOffsetDp) : landscapeTestBtnMarginDp);

        int btnWidthPx = (int) (64 * dm.density);
        int btnHeightPx = (int) (64 * dm.density);
        FrameLayout.LayoutParams testBtnParams = new FrameLayout.LayoutParams(btnWidthPx, btnHeightPx);
        testBtnParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        testBtnParams.bottomMargin = (int) (effectiveTestBtnMarginDp * dm.density);

        v.btnTest.setLayoutParams(testBtnParams);
        v.rightPanel.addView(v.btnTest);

        LinearLayout rightVerticalLayout = new LinearLayout(context);
        rightVerticalLayout.setOrientation(LinearLayout.VERTICAL);
        rightVerticalLayout.setGravity(Gravity.CENTER_HORIZONTAL);
        rightVerticalLayout.addView(pacerHeaderLayout);
        rightVerticalLayout.addView(v.rightPanel);

        // --- СБОРКА В ЗАВИСИМОСТИ ОТ ОРИЕНТАЦИИ ---
        if (!isLandscape) {
            bottomRootLayout.addView(topControlBlock);

            LinearLayout bottomSplitLayout = new LinearLayout(context);
            bottomSplitLayout.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams splitParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f);
            bottomSplitLayout.setLayoutParams(splitParams);

            LinearLayout.LayoutParams leftParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 3.0f);
            v.logScrollView.setLayoutParams(leftParams);

            LinearLayout.LayoutParams rightParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 2.0f);
            rightParams.leftMargin = (int) (8 * dm.density);
            rightVerticalLayout.setLayoutParams(rightParams);

            bottomSplitLayout.addView(v.logScrollView);
            bottomSplitLayout.addView(rightVerticalLayout);
            bottomRootLayout.addView(bottomSplitLayout);

        } else {
            LinearLayout leftColumnLayout = new LinearLayout(context);
            leftColumnLayout.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams leftColParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 3.0f);
            leftColumnLayout.setLayoutParams(leftColParams);

            leftColumnLayout.addView(topControlBlock);

            LinearLayout.LayoutParams logParamsLandscape = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f);
            logParamsLandscape.topMargin = (int) (4 * dm.density);
            v.logScrollView.setLayoutParams(logParamsLandscape);
            leftColumnLayout.addView(v.logScrollView);

            LinearLayout.LayoutParams rightColParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
            rightColParams.leftMargin = (int) (8 * dm.density);
            rightVerticalLayout.setLayoutParams(rightColParams);

            bottomRootLayout.addView(leftColumnLayout);
            bottomRootLayout.addView(rightVerticalLayout);
        }

        v.mainLayout.addView(bottomRootLayout);

        return v;
    }

    /**
     * Создает круглую кнопку с белой заливкой и ровным оранжевым ободом,
     * согласованным по цвету с ободом циферблата пейсера, а также приглушенное
     * состояние при state_enabled = false.
     */
    private static Button createPacerTopRimButton(Context context, String label, int sizeDp) {
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int sizePx = (int) (sizeDp * dm.density);
        int strokePx = Math.max(2, (int) (2.5f * dm.density));

        GradientDrawable enabledBg = new GradientDrawable();
        enabledBg.setShape(GradientDrawable.OVAL);
        enabledBg.setColor(Color.WHITE);
        enabledBg.setStroke(strokePx, PACER_RIM_ORANGE_COLOR);

        GradientDrawable disabledBg = new GradientDrawable();
        disabledBg.setShape(GradientDrawable.OVAL);
        disabledBg.setColor(0x66FFFFFF);
        disabledBg.setStroke(strokePx, 0x88FF6D00);

        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{-android.R.attr.state_enabled}, disabledBg);
        background.addState(new int[]{}, enabledBg);

        Button btn = new Button(context);
        btn.setText(label);
        btn.setTextSize(11);
        btn.setTextColor(PRESET_BUTTON_TEXT_COLOR);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(0, 0, 0, 0);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setMinHeight(0);
        btn.setMinimumHeight(0);
        btn.setBackground(background);
        btn.setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
        return btn;
    }

    public static void updateHrvDisplay(TextView tvHrvMetrics, String profileName, String rmssd, String pnn50, String lfHfStr, String tp) {
        updateHrvDisplay(tvHrvMetrics, profileName, rmssd, pnn50, "--", lfHfStr, tp);
    }

    public static void updateHrvDisplay(TextView tvHrvMetrics, String profileName, String rmssd, String pnn50, String iaStr, String lfHfStr, String tp) {
        if (tvHrvMetrics != null) {
            tvHrvMetrics.setTextColor(Color.WHITE);
            String displayStr = String.format(Locale.US,
                    "RMSSD: %s  |  pNN50: %s  |  LF/HF: %s  |  TP: %s",
                    rmssd, pnn50, lfHfStr, tp);
            tvHrvMetrics.setText(displayStr);
        }
    }

    public static void updateTwoLineMetrics(TextView tvLine1, TextView tvLine2,
                                            String rmssd, String pnn50, String lfHf, String tp,
                                            String ctPair, String rtRt, String ia) {
        if (tvLine1 != null) {
            tvLine1.setTextColor(Color.WHITE);
            tvLine1.setText(String.format(Locale.US,
                    "RMSSD: %s  |  pNN50: %s  |  LF/HF: %s  |  TP: %s",
                    rmssd, pnn50, lfHf, tp));
        }
        if (tvLine2 != null) {
            tvLine2.setTextColor(Color.WHITE);
            tvLine2.setText(String.format(Locale.US,
                    "CTp/CTd: %s  |  RtRt: %s  |  IA: %s",
                    ctPair, rtRt, ia));
        }
    }

    public static void showSessionsDialog(Context context, ProfileEntity profile, List<SessionEntity> sessions) {
        AlertDialog.Builder builder = new AlertDialog.Builder(context);

        TextView title = new TextView(context);
        String fullName = profile.getFirstName() + (TextUtils.isEmpty(profile.getLastName()) ? "" : " " + profile.getLastName());
        title.setText("Сессии: " + fullName);
        title.setTextSize(18);
        title.setPadding(30, 30, 30, 10);
        title.setTextColor(0xFFFFFFFF);
        builder.setCustomTitle(title);

        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(20, 10, 20, 10);

        if (sessions == null || sessions.isEmpty()) {
            TextView emptyText = new TextView(context);
            emptyText.setText("Сохраненных сессий не найдено.");
            emptyText.setTextColor(0xFFA0A0A0);
            emptyText.setPadding(10, 20, 10, 20);
            layout.addView(emptyText);
        } else {
            List<SessionEntity> sortedSessions = new ArrayList<>(sessions);
            sortedSessions.sort((s1, s2) -> Long.compare(s1.getStartTime(), s2.getStartTime()));

            ListView listView = new ListView(context);
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);

            List<String> sessionStrings = new ArrayList<>();
            for (int position = 0; position < sortedSessions.size(); position++) {
                int dataIndex = sortedSessions.size() - 1 - position;
                SessionEntity s = sortedSessions.get(dataIndex);
                int sessionNumber = dataIndex + 1;

                sessionStrings.add("Сессия #" + sessionNumber + " | " + sdf.format(new Date(s.getStartTime())) +
                                  " | " + s.getWorkoutMode() + " | SpO2: " + s.getAvgSpo2() + "%");
            }

            ArrayAdapter<String> adapter = new ArrayAdapter<>(context, android.R.layout.simple_list_item_1, sessionStrings);
            listView.setAdapter(adapter);

            listView.setOnItemClickListener((parent, view, position, id) -> {
                int dataIndex = sortedSessions.size() - 1 - position;
                SessionEntity session = sortedSessions.get(dataIndex);
                if (!TextUtils.isEmpty(session.getPdfPath())) {
                    File file = new File(session.getPdfPath());
                    if (file.exists()) {
                        try {
                            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".provider", file);
                            Intent intent = new Intent(Intent.ACTION_VIEW);
                            intent.setDataAndType(uri, "application/pdf");
                            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            context.startActivity(intent);
                        } catch (Exception e) {
                            Toast.makeText(context, "Ошибка открытия PDF: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    } else {
                        Toast.makeText(context, "Файл отчета не найден: " + session.getPdfPath(), Toast.LENGTH_SHORT).show();
                    }
                } else {
                    Toast.makeText(context, "Для данной сессии нет сохраненного PDF", Toast.LENGTH_SHORT).show();
                }
            });

            layout.addView(listView);
        }

        builder.setView(layout);
        builder.setNegativeButton("ЗАКРЫТЬ", (dialog, which) -> dialog.dismiss());

        AlertDialog dialog = builder.create();
        dialog.show();

        if (dialog.getWindow() != null) {
            int width = (int) (context.getResources().getDisplayMetrics().widthPixels * 0.85);
            int height = (int) (context.getResources().getDisplayMetrics().heightPixels * 0.70);
            dialog.getWindow().setLayout(width, height);
        }
    }

    private static LinearLayout createActionItem(Context context, ImageButton btn, String labelText) {
        LinearLayout itemLayout = new LinearLayout(context);
        itemLayout.setOrientation(LinearLayout.VERTICAL);
        itemLayout.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        itemLayout.setLayoutParams(itemParams);

        itemLayout.addView(btn);

        TextView tvLabel = new TextView(context);
        tvLabel.setText(labelText);
        tvLabel.setTextSize(11);
        tvLabel.setTextColor(Color.WHITE);
        tvLabel.setGravity(Gravity.CENTER);
        tvLabel.setSingleLine(true);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        labelParams.setMargins(0, 2, 0, 0);
        tvLabel.setLayoutParams(labelParams);

        itemLayout.addView(tvLabel);

        return itemLayout;
    }

    private static Button createButton(Context context, String text, int iconRes) {
        Button btn = new Button(context);
        btn.setText(text);
        btn.setGravity(Gravity.CENTER);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(11);
        btn.setSingleLine(true);

        int iconPaddingPx = (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_MM, 3, context.getResources().getDisplayMetrics());

        if (iconRes != 0) {
            Drawable scaledIcon = getScaledDrawable(context, iconRes, 18);
            btn.setCompoundDrawablesWithIntrinsicBounds(scaledIcon, null, null, null);
            btn.setCompoundDrawablePadding(iconPaddingPx);
        }

        int paddingHorizPx = (int) (1 * context.getResources().getDisplayMetrics().density);
        int paddingVertPx = (int) (2 * context.getResources().getDisplayMetrics().density);
        btn.setPadding(paddingHorizPx, paddingVertPx, paddingHorizPx, paddingVertPx);

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
        params.setMargins(2, 0, 2, 0);
        btn.setLayoutParams(params);

        if (iconRes != 0) {
            btn.post(() -> {
                boolean materialSuccess = false;
                try {
                    java.lang.reflect.Method setIconResourceMethod = btn.getClass().getMethod("setIconResource", int.class);
                    java.lang.reflect.Method setIconGravityMethod = btn.getClass().getMethod("setIconGravity", int.class);
                    java.lang.reflect.Method setIconPaddingMethod = btn.getClass().getMethod("setIconPadding", int.class);

                    setIconResourceMethod.invoke(btn, iconRes);
                    setIconGravityMethod.invoke(btn, 0x03);
                    setIconPaddingMethod.invoke(btn, iconPaddingPx);
                    materialSuccess = true;
                } catch (Exception ignored) {
                }

                if (!materialSuccess) {
                    int w = btn.getWidth();
                    if (w > 0) {
                        Drawable[] drawables = btn.getCompoundDrawables();
                        int iconWidth = (drawables[0] != null) ? drawables[0].getIntrinsicWidth() : 0;
                        float textWidth = btn.getPaint().measureText(text);

                        float contentWidth = iconWidth + iconPaddingPx + textWidth;
                        int pad = Math.max(0, (int) ((w - contentWidth) / 2f));
                        btn.setPadding(pad, paddingVertPx, pad, paddingVertPx);
                    }
                }
            });
        }

        return btn;
    }

    private static Drawable getScaledDrawable(Context context, int resId, int sizeDp) {
        Drawable d = context.getResources().getDrawable(resId, context.getTheme());
        int sizePx = (int) (sizeDp * context.getResources().getDisplayMetrics().density);

        if (d instanceof BitmapDrawable) {
            Bitmap bitmap = ((BitmapDrawable) d).getBitmap();
            return new BitmapDrawable(context.getResources(),
                    Bitmap.createScaledBitmap(bitmap, sizePx, sizePx, true));
        }

        Bitmap bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        d.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
        d.draw(canvas);

        return new BitmapDrawable(context.getResources(), bitmap);
    }

    private static void appendColoredSegment(SpannableStringBuilder builder, String text, int color) {
        int start = builder.length();
        builder.append(text);
        int end = builder.length();
        builder.setSpan(new ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        builder.setSpan(new AbsoluteSizeSpan(TOP_METRICS_TEXT_SIZE_SP, true), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    public static void updateStatusHeader(TextView tvLiveMetrics, int spo2, int hr, float pi, int battery) {
        updateStatusHeader(tvLiveMetrics, spo2, hr, pi, battery, 0, 0.0f, 0.0f, 0.0f);
    }

    public static void updateStatusHeader(TextView tvLiveMetrics, int spo2, int hr, float pi, int batteryO2, int batteryH10) {
        updateStatusHeader(tvLiveMetrics, spo2, hr, pi, batteryO2, batteryH10, 0.0f, 0.0f, 0.0f);
    }

    public static void updateStatusHeader(TextView tvLiveMetrics, int spo2, int hr, float pi,
                                            int batteryO2, int batteryH10,
                                            float po2Mix, float po2Hipo, float po2Hiper) {
        if (tvLiveMetrics == null) return;

        tvLiveMetrics.setTextSize(TypedValue.COMPLEX_UNIT_SP, TOP_METRICS_TEXT_SIZE_SP);

        String partGas = String.format(Locale.US, "PO2Mix [%.1f]  |  PO2Hipo [%.1f]  |  PO2Hiper [%.1f]",
                po2Mix, po2Hipo, po2Hiper);
        String partO2 = String.format(Locale.US, "  |  SpO2: %d%%", spo2);
        String partHR = String.format(Locale.US, "  |  HR: %d bpm", hr);
        String partPI = String.format(Locale.US, "  |  PI: %.1f%%", pi);
        String partPower = String.format(Locale.US, "  |  Power O2 %d%% / H10 %d%%", batteryO2, batteryH10);

        SpannableStringBuilder builder = new SpannableStringBuilder();
        appendColoredSegment(builder, partGas, Color.WHITE);
        appendColoredSegment(builder, partO2, Color.CYAN);
        appendColoredSegment(builder, partHR, Color.GREEN);
        appendColoredSegment(builder, partPI, Color.YELLOW);
        appendColoredSegment(builder, partPower, Color.RED);

        tvLiveMetrics.setText(builder);
    }
}
