package com.local.o2test;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.Executors;

public class AudioPacerEngine {
    private static final String TAG = "AudioPacerEngine";
    private static final int SAMPLE_RATE = 48000; // Повышенная частота для высокого качества
    private static final int PHASE_ALIGN_RAMP_SAMPLES = 2400; // 50 мс при 48000 Гц для бескликовой фазовой привязки
    private static final double TWO_PI = 2.0 * Math.PI;

    // Вариант А: сетка 53-EDO для медленного дрейфа несущей (около ±22.64 цента) при сохранении 7.83 Гц
    private static final double EDO53_BASE_FREQ = 150.0;
    private static final int EDO53_STEPS_PER_OCTAVE = 53;
    private static final int EDO53_MAX_STEP_OFFSET = 1;

    private AudioTrack audioTrack;
    private volatile boolean isRunning = false;
    private volatile boolean isPrepared = false;
    private Thread audioThread;

    private volatile float currentPhase = 0f;
    // Шаг Б.4: текущее соотношение фаз дыхательного цикла ("1/1" — 50/50 или "1/2" — 1/3 вдох / 2/3 выдох)
    private volatile String breathRatio = "1/1";

    private final Context context;
    private final int audioResId; // Поддерживаемый ресурс выбранной аудиодорожки
    private short[] decodedPcmSamples;

    // Параметры для плавного изменения громкости (Fade-in / Fade-out) исключающие акустический шок
    private volatile float currentVolumeGain = 0.0f;
    private static final float VOLUME_STEP = 0.002f; // Скорость изменения громкости за один цикл буфера

    public AudioPacerEngine(Context context, int audioResId) {
        this.context = context;
        this.audioResId = audioResId;
    }

    /**
     * Шаг Б.4: установка соотношения фаз ("1/1" или "1/2") для синхронизации звуковой огибающей.
     */
    public void setBreathRatio(String ratio) {
        this.breathRatio = ("1/2".equals(ratio != null ? ratio.trim() : "")) ? "1/2" : "1/1";
    }

    public String getBreathRatio() {
        return breathRatio;
    }

    /**
     * Шаг Б.1 / Б.4: маппинг сырой фазы [0.0..1.0) в отображаемую фазу [0.0..1.0)
     * с учётом выбранного соотношения вдох/выдох ("1/1" — 50/50, "1/2" — 1/3 вдох, 2/3 выдох).
     */
    private static float mapPhaseForRatio(float rawPhase, String ratio) {
        float p = rawPhase % 1.0f;
        if (p < 0f) {
            p += 1.0f;
        }
        if ("1/2".equals(ratio)) {
            float inhaleSplit = 1.0f / 3.0f;
            if (p < inhaleSplit) {
                return 0.5f * (p / inhaleSplit);
            } else {
                return 0.5f + 0.5f * ((p - inhaleSplit) / (1.0f - inhaleSplit));
            }
        }
        return p;
    }

    /**
     * Единая фазовая огибающая [0.0..1.0] на цикле mappedPhase, согласованная с BreatheAnimationView:
     * минимум в начале/конце цикла и максимум в середине отображаемого цикла.
     */
    private static float computeBreathingEnvelope(float mappedPhase) {
        float p = Math.max(0.0f, Math.min(1.0f, mappedPhase));
        if (p <= 0.5f) {
            float t = p * 2.0f;
            return (float) (0.5 * (1.0 - Math.cos(t * Math.PI)));
        } else {
            float t = (p - 0.5f) * 2.0f;
            return (float) (0.5 * (1.0 + Math.cos(t * Math.PI)));
        }
    }

    /**
     * Нормализация угла в радианах к диапазону [-PI, +PI] для кратчайшей бескликовой подтяжки фазы.
     */
    private static double wrapAngleSigned(double radians) {
        double wrapped = (radians + Math.PI) % TWO_PI;
        if (wrapped < 0.0) {
            wrapped += TWO_PI;
        }
        return wrapped - Math.PI;
    }

    /**
     * Расчёт несущей частоты в сетке 53-EDO с ограничением смещения по шагам.
     */
    private static double computeEdo53CarrierFreq(int stepOffset) {
        int clamped = Math.max(-EDO53_MAX_STEP_OFFSET, Math.min(EDO53_MAX_STEP_OFFSET, stepOffset));
        return EDO53_BASE_FREQ * Math.pow(2.0, (double) clamped / EDO53_STEPS_PER_OCTAVE);
    }

    /**
     * Асинхронная предзагрузка и декодирование аудио в фоновом потоке
     */
    public void prepareAsync(Runnable onReadyCallback) {
        Executors.newSingleThreadExecutor().execute(() -> {
            Log.d(TAG, "Старт фоновой декодировки MP3 (resId: " + audioResId + ")...");
            short[] rawPcm = loadPcmFromRaw(context, audioResId);

            // Применяем кроссфейд для бесшовной кольцевой закольцовки (окна по 2048 семплов на стерео-канал)
            decodedPcmSamples = applyLoopCrossfade(rawPcm, 2048);

            isPrepared = true;
            Log.d(TAG, "Декодирование и кроссфейд завершены. Семплов в памяти: " + decodedPcmSamples.length);
            if (onReadyCallback != null) {
                onReadyCallback.run();
            }
        });
    }

    /**
     * Utility-метод для устранения щелчков: плавный кроссфейд на стыке начала и конца PCM-массива
     */
    private short[] applyLoopCrossfade(short[] input, int crossfadeSamples) {
        if (input == null || input.length < crossfadeSamples * 4) {
            return input; // Слишком короткий массив для кроссфейда
        }

        int totalSamples = input.length;
        // Работаем со стереопарами, поэтому кроссфейд должен быть кратен 2
        int cf = (crossfadeSamples / 2) * 2;
        short[] output = new short[totalSamples - cf]; // Слегка подрезаем хвост на длину зоны перекрытия

        // Копируем основную часть без изменений
        System.arraycopy(input, 0, output, 0, totalSamples - cf);

        // Накладываем кроссфейд: плавно смешиваем конец оригинального трека с его началом
        for (int i = 0; i < cf; i += 2) {
            float progress = (float) (i / 2) / (cf / 2); // от 0.0 до 1.0

            int tailIndex = totalSamples - cf + i;
            int headIndex = i;

            if (tailIndex + 1 < input.length && headIndex + 1 < output.length) {
                short tailL = input[tailIndex];
                short tailR = input[tailIndex + 1];

                short headL = input[headIndex];
                short headR = input[headIndex + 1];

                // Кросс-модуляция: конец затухает (1.0 -> 0.0), начало нарастает (0.0 -> 1.0)
                output[headIndex]     = (short) (tailL * (1.0f - progress) + headL * progress);
                output[headIndex + 1] = (short) (tailR * (1.0f - progress) + headR * progress);
            }
        }

        return output;
    }

    public void start() {
        if (isRunning) return;

        currentVolumeGain = 0.0f; // Всегда начинаем с нуля для реализации плавного Fade-in

        // Если предзагрузка не успела или не была вызвана, подгружаем синхронно с кроссфейдом
        if (decodedPcmSamples == null || decodedPcmSamples.length == 0) {
            short[] rawPcm = loadPcmFromRaw(context, audioResId);
            decodedPcmSamples = applyLoopCrossfade(rawPcm, 2048);
        }

        if (decodedPcmSamples.length == 0) {
            Log.e(TAG, "Ошибка: буфер PCM пуст!");
            return;
        }

        isRunning = true;

        int bufferSize = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
        );

        if (bufferSize == AudioTrack.ERROR || bufferSize == AudioTrack.ERROR_BAD_VALUE) {
            bufferSize = SAMPLE_RATE * 2;
        }

        final int finalBufferSize = bufferSize;

        AudioAttributes audioAttributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();

        AudioFormat audioFormat = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();

        audioTrack = new AudioTrack(
                audioAttributes,
                audioFormat,
                finalBufferSize * 2,
                AudioTrack.MODE_STREAM,
                0
        );

        audioTrack.play();

        audioThread = new Thread(() -> {
            short[] outBuffer = new short[finalBufferSize / 2];
            int pcmIndex = 0;

            double binauralDelta = 7.83;
            int edo53Step = 0;
            int edo53Dir = 1; // +1 при подъёме к +1, -1 при возврате/спуске к -1
            double activeBaseFreq = computeEdo53CarrierFreq(edo53Step);
            double phaseLeft = 0.0;
            double phaseRight = 0.0;

            boolean hasPrevMappedPhase = false;
            float prevMappedPhase = 0.0f;

            // Состояние плавной фазовой коррекции на границе цикла без скачков амплитуды и щелчков
            int alignSamplesRemaining = 0;
            double alignStepLeft = 0.0;
            double alignStepRight = 0.0;

            // Цикл работает пока идет сессия ИЛИ пока не завершился плавный Fade-out звука
            while (isRunning || currentVolumeGain > 0.0f) {
                float phase = currentPhase;
                String activeRatio = breathRatio;

                // Плавное регулирование коэффициента громкости (Fade-in / Fade-out)
                if (isRunning) {
                    if (currentVolumeGain < 1.0f) {
                        currentVolumeGain = Math.min(1.0f, currentVolumeGain + VOLUME_STEP);
                    }
                } else {
                    if (currentVolumeGain > 0.0f) {
                        currentVolumeGain = Math.max(0.0f, currentVolumeGain - VOLUME_STEP);
                    }
                }

                // Отображаем фазу с учётом соотношения вдох/выдох ("1/1" или "1/2")
                float mappedPhase = mapPhaseForRatio(phase, activeRatio);

                // Фиксируем переход через границу цикла mappedPhase и запускаем плавную фазовую подтяжку
                if (hasPrevMappedPhase) {
                    float deltaPhase = mappedPhase - prevMappedPhase;
                    boolean wrappedForward = (deltaPhase < -0.5f);
                    boolean jumpedBackward = (deltaPhase > 0.5f);
                    if (wrappedForward || jumpedBackward) {
                        if (edo53Step >= EDO53_MAX_STEP_OFFSET) {
                            edo53Dir = -1;
                        } else if (edo53Step <= -EDO53_MAX_STEP_OFFSET) {
                            edo53Dir = 1;
                        }
                        edo53Step += edo53Dir;
                        activeBaseFreq = computeEdo53CarrierFreq(edo53Step);

                        double errLeft = wrapAngleSigned(-phaseLeft);
                        double errRight = wrapAngleSigned(-phaseRight);
                        alignSamplesRemaining = PHASE_ALIGN_RAMP_SAMPLES;
                        alignStepLeft = errLeft / PHASE_ALIGN_RAMP_SAMPLES;
                        alignStepRight = errRight / PHASE_ALIGN_RAMP_SAMPLES;
                    }
                }
                prevMappedPhase = mappedPhase;
                hasPrevMappedPhase = true;

                // Единая косинусоидальная амплитудная огибающая (согласована с BreatheAnimationView)
                float cycleShape = computeBreathingEnvelope(mappedPhase);
                float volumeEnvelope = (0.4f + 0.6f * cycleShape) * currentVolumeGain;

                for (int i = 0; i < outBuffer.length; i += 2) {
                    short ambientL = 0;
                    short ambientR = 0;

                    if (decodedPcmSamples.length > 0) {
                        ambientL = decodedPcmSamples[pcmIndex];
                        if (pcmIndex + 1 < decodedPcmSamples.length) {
                            ambientR = decodedPcmSamples[pcmIndex + 1];
                        }

                        pcmIndex += 2;
                        if (pcmIndex >= decodedPcmSamples.length) {
                            pcmIndex = 0; // Абсолютно бесшовное кольцо без щелчков
                        }
                    }

                    // Модуляция основного аудиосигнала единой амплитудной огибающей
                    short modAmbientL = (short) (ambientL * volumeEnvelope);
                    short modAmbientR = (short) (ambientR * volumeEnvelope);

                    double stepLeft = TWO_PI * activeBaseFreq / SAMPLE_RATE;
                    double stepRight = TWO_PI * (activeBaseFreq + binauralDelta) / SAMPLE_RATE;

                    if (alignSamplesRemaining > 0) {
                        stepLeft += alignStepLeft;
                        stepRight += alignStepRight;
                        alignSamplesRemaining--;
                    }

                    phaseLeft += stepLeft;
                    phaseRight += stepRight;

                    if (phaseLeft >= TWO_PI) phaseLeft -= TWO_PI;
                    else if (phaseLeft < 0.0) phaseLeft += TWO_PI;

                    if (phaseRight >= TWO_PI) phaseRight -= TWO_PI;
                    else if (phaseRight < 0.0) phaseRight += TWO_PI;

                    // Модуляция бинаурального сигнала (7.83 Гц) той же амплитудной огибающей
                    short binauralL = (short) (Math.sin(phaseLeft) * 1500 * volumeEnvelope);
                    short binauralR = (short) (Math.sin(phaseRight) * 1500 * volumeEnvelope);

                    outBuffer[i]     = (short) clamp(modAmbientL + binauralL);
                    outBuffer[i + 1] = (short) clamp(modAmbientR + binauralR);
                }

                if (audioTrack != null && audioTrack.getState() == AudioTrack.STATE_INITIALIZED) {
                    audioTrack.write(outBuffer, 0, outBuffer.length);
                }
            }

            // Безопасное освобождение AudioTrack после полного затухания звука
            if (audioTrack != null) {
                try {
                    audioTrack.stop();
                    audioTrack.release();
                } catch (Exception e) {
                    e.printStackTrace();
                }
                audioTrack = null;
            }
        });

        audioThread.start();
        Log.d(TAG, "Аудиодвижок запущен: трек + бинауральный ритм Шумана (7.83 Гц) с единой амплитудной огибающей.");
    }

    private short[] loadPcmFromRaw(Context context, int resId) {
        ByteArrayOutputStream outStream = new ByteArrayOutputStream();
        MediaExtractor extractor = new MediaExtractor();
        try {
            AssetFileDescriptor afd = context.getResources().openRawResourceFd(resId);
            extractor.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();

            int audioTrackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrackIndex = i;
                    break;
                }
            }

            if (audioTrackIndex < 0) return new short[0];
            extractor.selectTrack(audioTrackIndex);

            String mime = format.getString(MediaFormat.KEY_MIME);
            MediaCodec codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone) {
                if (!inputDone) {
                    int inputBufIndex = codec.dequeueInputBuffer(10000);
                    if (inputBufIndex >= 0) {
                        ByteBuffer inputBuffer = codec.getInputBuffer(inputBufIndex);
                        int sampleSize = extractor.readSampleData(inputBuffer, 0);
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inputBufIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long presentationTimeUs = extractor.getSampleTime();
                            codec.queueInputBuffer(inputBufIndex, 0, sampleSize, presentationTimeUs, 0);
                            extractor.advance();
                        }
                    }
                }

                int res = codec.dequeueOutputBuffer(info, 10000);
                if (res >= 0) {
                    ByteBuffer outputBuffer = codec.getOutputBuffer(res);
                    if (outputBuffer != null && info.size > 0) {
                        byte[] chunk = new byte[info.size];
                        outputBuffer.get(chunk);
                        outputBuffer.clear();
                        outStream.write(chunk);
                    }
                    codec.releaseOutputBuffer(res, false);

                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }

            codec.stop();
            codec.release();
            extractor.release();

        } catch (Exception e) {
            Log.e(TAG, "Ошибка декодирования аудио: " + e.getMessage());
        }

        byte[] pcmBytes = outStream.toByteArray();
        short[] pcmShorts = new short[pcmBytes.length / 2];
        ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcmShorts);
        return pcmShorts;
    }

    private int clamp(int value) {
        if (value > 32767) return 32767;
        if (value < -32768) return -32768;
        return value;
    }

    public void updatePhase(float progress) {
        this.currentPhase = progress;
    }

    public void stop() {
        isRunning = false; // Сигнализирует потоку о необходимости плавного затухания (Fade-out)

        // Предотвращаем блокировку главного потока UI через join, если вызов происходит изнутри аудиопотока
        if (audioThread != null && Thread.currentThread() != audioThread) {
            try {
                audioThread.join(300);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
            audioThread = null;
        }
        Log.d(TAG, "Запрос плавной остановки аудиодвижка (Fade-out).");
    }
}
