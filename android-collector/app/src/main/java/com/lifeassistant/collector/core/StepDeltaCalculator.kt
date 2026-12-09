package com.lifeassistant.collector.core

import kotlin.math.abs
import kotlin.math.max

/**
 * 每日步数增量纯逻辑计算器（零 Android 依赖，便于全场景单元测试）。
 *
 * 解决高通/小米澎湃 OS Sensor Hub 批处理回调的两大真机坑：
 * 1. 协程/批处理乱序时，后到达的旧值可能略小于已记录基线（如 118672 < 118673），
 *    旧版误判为“设备重启归零”而把开机至今累计总步数（11 万+）整坨加进当天步数；
 * 2. 通过比对设备开机时间戳 bootEpochMs（nowMs - elapsedRealtimeMs）精确区分真重启与传感器乱序，
 *    并对单次跳变做生理步行极限熔断，彻底杜绝异常大数污染。
 */
object StepDeltaCalculator {

    data class Input(
        val currentValue: Float,
        val lastBaseline: Float,
        val lastBootEpochMs: Long,
        val currentBootEpochMs: Long,
        val lastSampleMs: Long,
        val nowMs: Long,
        val lastBootCount: Int = -1,
        val currentBootCount: Int = -1
    )

    data class Output(
        val delta: Int,
        val nextBaseline: Float,
        val nextBootEpochMs: Long,
        val anomalyCalibrated: Boolean
    )

    /** 判断是否为同一开机周期的容差（2 分钟，兼容 NTP 轻微校时）。 */
    private const val BOOT_EPOCH_TOLERANCE_MS = 120_000L

    /** 人类快跑/高频步行生理上限：260 步/分钟。 */
    private const val MAX_STEPS_PER_MINUTE = 260

    /** 单次正常上报最少允许的突发步数（覆盖锁屏批处理或短时高步频）。 */
    private const val MIN_BURST_CAP_STEPS = 4_000

    /** 刚检测到首次基线或重启后首采时的最大可信增量（避免开机很久后首采把旧步数全计入）。 */
    private const val MAX_REBOOT_FIRST_DELTA = 5_000

    /** 无论时间间隔多长，单次传感器事件增量绝对封顶（防跨多天离谱跳变）。 */
    private const val ABS_SINGLE_DELTA_CAP = 30_000

    fun compute(input: Input): Output {
        val current = input.currentValue
        if (!current.isFinite() || current < 0f) {
            return Output(
                delta = 0,
                nextBaseline = input.lastBaseline,
                nextBootEpochMs = input.lastBootEpochMs,
                anomalyCalibrated = true
            )
        }

        // 首次采样（尚无基线）：lastBaseline < 0f 或（历史默认 0f 且无开机记录）视为未初始化；
        // 重启后若已有 lastBootEpochMs > 0 且 lastBaseline == 0f，属于合法 0f 基线，不可吞掉重启后的第一批步数！
        val hasBootRecord = input.lastBootEpochMs > 0L
        val noBaselineYet = input.lastBaseline < 0f || (input.lastBaseline == 0f && !hasBootRecord)
        if (noBaselineYet) {
            return Output(
                delta = 0,
                nextBaseline = current,
                nextBootEpochMs = input.currentBootEpochMs,
                anomalyCalibrated = false
            )
        }

        // 优先用系统硬件 BOOT_COUNT 判定重启（彻底免疫系统时间/NTP 回拨）；无 BOOT_COUNT 时仅单向增大才判重启
        val rebooted = when {
            input.lastBootCount >= 0 && input.currentBootCount >= 0 ->
                input.currentBootCount > input.lastBootCount
            hasBootRecord ->
                (input.currentBootEpochMs - input.lastBootEpochMs) > BOOT_EPOCH_TOLERANCE_MS
            else -> false
        }

        // 核心防呆：未重启时，任何 current <= lastBaseline 都是传感器批处理乱序或回放，绝对不加步数也不倒退基线
        if (current <= input.lastBaseline) {
            if (!rebooted) {
                return Output(
                    delta = 0,
                    nextBaseline = input.lastBaseline,
                    nextBootEpochMs = if (hasBootRecord) input.lastBootEpochMs else input.currentBootEpochMs,
                    anomalyCalibrated = current < input.lastBaseline
                )
            }
            // 确认为真正重启归零：仅当开机后的新步数在合理范围内才计入，否则只重校基线
            val rebootSteps = current.toInt()
            return if (rebootSteps in 1..MAX_REBOOT_FIRST_DELTA) {
                Output(
                    delta = rebootSteps,
                    nextBaseline = current,
                    nextBootEpochMs = input.currentBootEpochMs,
                    anomalyCalibrated = false
                )
            } else {
                Output(
                    delta = 0,
                    nextBaseline = current,
                    nextBootEpochMs = input.currentBootEpochMs,
                    anomalyCalibrated = rebootSteps > MAX_REBOOT_FIRST_DELTA
                )
            }
        }

        // 正常递增分支（若确实重启过且开机后步数竟然已大于旧基线，则不能做差，直接校准基线）
        if (rebooted) {
            val rebootSteps = current.toInt()
            return if (rebootSteps in 1..MAX_REBOOT_FIRST_DELTA) {
                Output(
                    delta = rebootSteps,
                    nextBaseline = current,
                    nextBootEpochMs = input.currentBootEpochMs,
                    anomalyCalibrated = false
                )
            } else {
                Output(
                    delta = 0,
                    nextBaseline = current,
                    nextBootEpochMs = input.currentBootEpochMs,
                    anomalyCalibrated = true
                )
            }
        }

        val rawDelta = (current - input.lastBaseline).toInt()
        val elapsedMin = if (input.lastSampleMs > 0L && input.nowMs > input.lastSampleMs) {
            ((input.nowMs - input.lastSampleMs) / 60_000L).toInt().coerceAtLeast(1)
        } else {
            15
        }
        val dynamicCap = max(MIN_BURST_CAP_STEPS, elapsedMin * MAX_STEPS_PER_MINUTE)
            .coerceAtMost(ABS_SINGLE_DELTA_CAP)

        if (rawDelta > dynamicCap) {
            // 超过人类步行生理极限的离谱跳变（传感器重置/损坏旧基线）：仅重校基线，绝不污染当天步数
            return Output(
                delta = 0,
                nextBaseline = current,
                nextBootEpochMs = input.currentBootEpochMs,
                anomalyCalibrated = true
            )
        }

        return Output(
            delta = rawDelta,
            nextBaseline = current,
            nextBootEpochMs = input.currentBootEpochMs,
            anomalyCalibrated = false
        )
    }
}
