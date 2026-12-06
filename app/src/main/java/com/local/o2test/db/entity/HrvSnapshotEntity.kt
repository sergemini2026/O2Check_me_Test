package com.local.o2test.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.local.o2test.HrvCalculator

@Entity(tableName = "hrv_snapshots")
data class HrvSnapshotEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val timestamp: Long,
    val rmssd: Double,
    val sdnn: Double,
    val pnn50: Double,
    val lfPower: Double,
    val hfPower: Double,
    val totalPower: Double,
    val lfHfRatio: Double,
    val sd1: Double,
    val sd2: Double,
    val sd1sd2Ratio: Double,
    val baevskySi: Double,
    val sampleEntropy: Double = 0.0,
    val dfaAlpha1: Double = 1.0,
    val modulationSec: Float = 10.0f,
    val artifactsDetected: Int,
    val artifactPct: Double,
    val isPstiPhase: Boolean = false,
    val isMacroDump: Boolean = false,        // false — микро-срез, true — макро-дамп
    val isWithoutModulation: Boolean = false, // true — интервал/срез собран в отсутствие модуляции (режим «Тест» или «Тест PSTI»)
    val sliceIndex: Int = 0,                // Порядковый номер микро-среза
    val dumpIndex: Int = 0,                 // Порядковый номер макро-дампа
    val blockNumber: Int = 1,
    val phim: Float,                        // Мгновенная фаза Майера
    val breathRatio: String = "1/1",        // Соотношение вдох/выдох ("1/1", "1/2" или "--" для PSTI)
    val ctp: Double = 0.0,                  // Общий тренд (CTp)
    val ctd: Double = 0.0,                  // Текущий темп (CTd)
    val ema: Double = 0.0                   // Сглаженное отклонение k_n - 1.0 (EMA)
) {
    constructor(
        timestamp: Long,
        m: HrvCalculator.Metrics,
        modulationSec: Float,
        isPstiPhase: Boolean,
        isMacroDump: Boolean,
        isWithoutModulation: Boolean,
        sliceIndex: Int,
        dumpIndex: Int,
        blockNumber: Int,
        phim: Float
    ) : this(
        timestamp = timestamp,
        m = m,
        modulationSec = modulationSec,
        isPstiPhase = isPstiPhase,
        isMacroDump = isMacroDump,
        isWithoutModulation = isWithoutModulation,
        sliceIndex = sliceIndex,
        dumpIndex = dumpIndex,
        blockNumber = blockNumber,
        phim = phim,
        breathRatio = "1/1",
        ctp = 0.0,
        ctd = 0.0,
        ema = 0.0
    )

    constructor(
        timestamp: Long,
        m: HrvCalculator.Metrics,
        modulationSec: Float,
        isPstiPhase: Boolean,
        isMacroDump: Boolean,
        isWithoutModulation: Boolean,
        sliceIndex: Int,
        dumpIndex: Int,
        blockNumber: Int,
        phim: Float,
        breathRatio: String
    ) : this(
        timestamp = timestamp,
        m = m,
        modulationSec = modulationSec,
        isPstiPhase = isPstiPhase,
        isMacroDump = isMacroDump,
        isWithoutModulation = isWithoutModulation,
        sliceIndex = sliceIndex,
        dumpIndex = dumpIndex,
        blockNumber = blockNumber,
        phim = phim,
        breathRatio = breathRatio,
        ctp = 0.0,
        ctd = 0.0,
        ema = 0.0
    )

    constructor(
        timestamp: Long,
        m: HrvCalculator.Metrics,
        modulationSec: Float,
        isPstiPhase: Boolean,
        isMacroDump: Boolean,
        isWithoutModulation: Boolean,
        sliceIndex: Int,
        dumpIndex: Int,
        blockNumber: Int,
        phim: Float,
        breathRatio: String,
        ctp: Double,
        ctd: Double
    ) : this(
        timestamp = timestamp,
        m = m,
        modulationSec = modulationSec,
        isPstiPhase = isPstiPhase,
        isMacroDump = isMacroDump,
        isWithoutModulation = isWithoutModulation,
        sliceIndex = sliceIndex,
        dumpIndex = dumpIndex,
        blockNumber = blockNumber,
        phim = phim,
        breathRatio = breathRatio,
        ctp = ctp,
        ctd = ctd,
        ema = 0.0
    )

    constructor(
        timestamp: Long,
        m: HrvCalculator.Metrics,
        modulationSec: Float,
        isPstiPhase: Boolean,
        isMacroDump: Boolean,
        isWithoutModulation: Boolean,
        sliceIndex: Int,
        dumpIndex: Int,
        blockNumber: Int,
        phim: Float,
        breathRatio: String,
        ctp: Double,
        ctd: Double,
        ema: Double
    ) : this(
        timestamp = timestamp,
        rmssd = m.rmssd,
        sdnn = m.sdnn,
        pnn50 = m.pnn50,
        lfPower = m.lfPower,
        hfPower = m.hfPower,
        totalPower = m.totalPower,
        lfHfRatio = m.lfHfRatio,
        sd1 = m.sd1,
        sd2 = m.sd2,
        sd1sd2Ratio = m.sd1sd2Ratio,
        baevskySi = m.baevskySi,
        sampleEntropy = m.sampleEntropy,
        dfaAlpha1 = m.dfaAlpha1,
        modulationSec = modulationSec,
        artifactsDetected = m.artifactsDetected,
        artifactPct = m.artifactPct,
        isPstiPhase = isPstiPhase,
        isMacroDump = isMacroDump,
        isWithoutModulation = isWithoutModulation,
        sliceIndex = sliceIndex,
        dumpIndex = dumpIndex,
        blockNumber = blockNumber,
        phim = phim,
        breathRatio = normalizeBreathRatio(breathRatio, isPstiPhase),
        ctp = ctp,
        ctd = ctd,
        ema = ema
    )

    companion object {
        @JvmStatic
        fun normalizeBreathRatio(
            rawRatio: String?,
            isPstiPhase: Boolean
        ): String {
            if (isPstiPhase) {
                return "--"
            }
            if (rawRatio == null) {
                return "1/1"
            }
            val trimmed = rawRatio.trim()
            return if (trimmed == "1/2") "1/2" else "1/1"
        }
    }
}
