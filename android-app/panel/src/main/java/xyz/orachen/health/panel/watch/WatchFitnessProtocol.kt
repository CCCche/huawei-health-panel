package xyz.orachen.health.panel.watch

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer

internal data class WatchFitnessSample(
    val startMs: Long,
    val steps: Int?,
    val calories: Int?,
    val distanceM: Int?,
    val heartRate: Int?,
    val oxygen: Int?,
    val restingHeartRate: Int? = null,
    val exerciseIntensity: Int? = null,
)

internal data class WatchSleepSegment(
    val startMs: Long,
    val endMs: Long,
    val stage: String,
)

internal data class WatchDailyTotals(
    val startMs: Long,
    val endMs: Long,
    val steps: Int,
    val distanceM: Int,
    val calories: Int,
)

internal data class WatchFitnessData(
    val samples: List<WatchFitnessSample>,
    val sleepSegments: List<WatchSleepSegment>,
    val dailyTotals: WatchDailyTotals?,
    val trueSleepNights: List<WatchTrueSleepNight> = emptyList(),
    val stressSamples: List<WatchStressSample> = emptyList(),
    val emotionSamples: List<WatchEmotionSample> = emptyList(),
    val dictionarySamples: List<WatchDictionarySample> = emptyList(),
    val glanceReports: List<WatchGlanceRecord> = emptyList(),
    val workouts: List<WatchWorkoutSummary> = emptyList(),
    val ecgRecords: List<WatchEcgRecord> = emptyList(),
    val pulseArrhythmiaRecords: List<WatchPulseArrhythmiaRecord> = emptyList(),
    val pulseArrhythmiaCapability: WatchPulseArrhythmiaCapability? = null,
    val pulseArrhythmiaProgress: WatchPulseArrhythmiaProgress? = null,
    val historyCheckpoints: Map<WatchHealthStream, Long> = emptyMap(),
    val workoutBacklog: List<WatchWorkoutBacklog> = emptyList(),
) {
    val isEmpty: Boolean
        get() = samples.isEmpty() &&
            sleepSegments.isEmpty() &&
            dailyTotals == null &&
            trueSleepNights.isEmpty() &&
            stressSamples.isEmpty() &&
            emotionSamples.isEmpty() &&
            dictionarySamples.isEmpty() &&
            glanceReports.isEmpty() &&
            workouts.isEmpty() &&
            ecgRecords.isEmpty() &&
            pulseArrhythmiaRecords.isEmpty() &&
            pulseArrhythmiaCapability == null &&
            pulseArrhythmiaProgress == null &&
            workoutBacklog.isEmpty()

    fun toPayloadJson(capturedAtMs: Long = System.currentTimeMillis()): String {
        val root = JSONObject()
            .put("source", "watch_independent_v1")
            .put("captured_at_ms", capturedAtMs)
        if (workoutBacklog.isNotEmpty()) {
            root.put("watch_workout_backlog", JSONArray().also { out ->
                workoutBacklog.forEach { out.put(it.toJson()) }
            })
        }
        root.put(
            "activity_samples",
            JSONArray().also { array ->
                for (sample in samples) {
                    val item = JSONObject().put("start_ms", sample.startMs)
                    sample.steps?.let { item.put("steps", it) }
                    sample.calories?.let { item.put("calories_mcal", it) }
                    sample.distanceM?.let { item.put("distance_m", it) }
                    sample.heartRate?.let { item.put("heart_rate", it) }
                    sample.exerciseIntensity?.let { item.put("exercise_intensity", it) }
                    sample.restingHeartRate?.let { item.put("resting_hr", it) }
                    sample.oxygen?.let { item.put("spo2", it) }
                    array.put(item)
                }
            },
        )
        root.put(
            "sleep_segments",
            JSONArray().also { array ->
                for (segment in sleepSegments) {
                    array.put(
                        JSONObject()
                            .put("start_ms", segment.startMs)
                            .put("end_ms", segment.endMs)
                            .put("stage", segment.stage),
                    )
                }
            },
        )
        dailyTotals?.let { totals ->
            root.put(
                "daily_totals",
                JSONObject()
                    .put("start_ms", totals.startMs)
                    .put("end_ms", totals.endMs)
                    .put("steps", totals.steps)
                    .put("distance_m", totals.distanceM)
                    .put("calories_kcal", totals.calories),
            )
        }
        root.put(
            "true_sleep_nights",
            JSONArray().also { nights ->
                for (night in trueSleepNights) {
                    val item = JSONObject()
                        .put("start_ms", night.startMs)
                        .put("end_ms", night.endMs)
                    night.sleepScore?.let { item.put("sleep_score", it) }
                    night.avgHeartRate?.let { item.put("avg_heart_rate", it) }
                    night.avgOxygen?.let { item.put("avg_spo2", it) }
                    night.avgHrv?.let { item.put("avg_hrv", it) }
                    night.avgBreathRate?.let { item.put("avg_breath_rate", it) }
                    if (night.details.isNotEmpty()) item.put("details", JSONObject(night.details))
                    item.put(
                        "stages",
                        JSONArray().also { stages ->
                            for (stage in night.stages) {
                                stages.put(
                                    JSONObject()
                                        .put("start_ms", stage.startMs)
                                        .put("end_ms", stage.endMs)
                                        .put("stage", stage.stage),
                                )
                            }
                        },
                    )
                    nights.put(item)
                }
            },
        )
        root.put(
            "stress_samples",
            JSONArray().also { samples ->
                for (sample in stressSamples) {
                    samples.put(
                        JSONObject()
                            .put("start_ms", sample.startMs)
                            .put("end_ms", sample.endMs)
                            .put("score", sample.score),
                    )
                }
            },
        )
        root.put(
            "dictionary_samples",
            JSONArray().also { samples ->
                for (sample in dictionarySamples) {
                    samples.put(
                        JSONObject()
                            .put("metric", sample.metric)
                            .put("start_ms", sample.startMs)
                            .put("value", sample.value),
                    )
                }
            },
        )
        root.put(
            "emotion_samples",
            JSONArray().also { samples ->
                for (sample in emotionSamples) {
                    val item = JSONObject()
                        .put("start_ms", sample.startMs)
                        .put("end_ms", sample.endMs)
                    sample.status?.let { item.put("status", it) }
                    sample.valence?.let { item.put("valence", it) }
                    sample.arousal?.let { item.put("arousal", it) }
                    samples.put(item)
                }
            },
        )
        root.put(
            "glance_reports",
            JSONArray().also { reports ->
                for (report in glanceReports) {
                    reports.put(
                        JSONObject()
                            .put("start_ms", report.startMs)
                            .put("fields", JSONObject(report.fields))
                            .put("timestamps", JSONObject(report.timestamps)),
                    )
                }
            },
        )
        root.put(
            "workouts",
            JSONArray().also { items ->
                for (workout in workouts) {
                    val item = JSONObject()
                        .put("start_ms", workout.startMs)
                        .put("end_ms", workout.endMs)
                        .put("sport_type_id", workout.sportTypeId)
                        .put("duration_s", workout.durationSeconds)
                        .put("distance_m", workout.distanceM)
                        .put("calories_kcal", workout.caloriesKcal)
                        .put("steps", workout.steps)
                    workout.minAltitude?.let { item.put("min_alti_m", it) }
                    workout.maxAltitude?.let { item.put("max_alti_m", it) }
                    workout.elevationGain?.let { item.put("elevation_gain_m", it) }
                    workout.elevationLoss?.let { item.put("elevation_loss_m", it) }
                    if (workout.splits.isNotEmpty()) {
                        item.put("splits", JSONArray().also { array ->
                            for (split in workout.splits) {
                                array.put(
                                    JSONObject()
                                        .put("sp", split.paceSeconds)
                                        .put("sd", split.distanceCm)
                                        .put("sw", split.correctionWeight),
                                )
                            }
                        })
                    }
                    if (workout.cadenceComplete) item.put("cadence_complete", true)
                    workout.cadenceAvgSpm?.let { item.put("cadence_avg_spm", it) }
                    workout.cadenceBestSpm?.let { item.put("cadence_best_spm", it) }
                    workout.maxSkippingTimes?.let { item.put("max_skipping_times", it) }
                    workout.stumblingRope?.let { item.put("stumbling_rope", it) }
                    workout.trainingLoad?.let { item.put("training_load", it) }
                    workout.aerobicTe?.let { item.put("aerobic_te", it) }
                    workout.anaerobicTe?.let { item.put("anaerobic_te", it) }
                    workout.recoveryTimeMin?.let { item.put("recovery_time_min", it) }
                    workout.vo2max?.let { item.put("vo2max", it) }
                    if (workout.recoveryHeartRates.isNotEmpty()) {
                        item.put(
                            "recovery_heart_rates",
                            JSONArray().also { rec ->
                                for (sample in workout.recoveryHeartRates) {
                                    rec.put(
                                        JSONArray()
                                            .put(sample.startMs)
                                            .put(sample.bpm),
                                    )
                                }
                            },
                        )
                    }
                    if (workout.heartRatesComplete) item.put("heart_rate_complete", true)
                    if (workout.heartRates.isNotEmpty()) {
                        item.put(
                            "heart_rate_samples",
                            JSONArray().also { heartRates ->
                                for (sample in workout.heartRates) {
                                    heartRates.put(
                                        JSONObject()
                                            .put("start_ms", sample.startMs)
                                            .put("bpm", sample.bpm),
                                    )
                                }
                            },
                        )
                    }
                    if (workout.cadences.isNotEmpty()) {
                        item.put(
                            "cadence_samples",
                            JSONArray().also { cadences ->
                                for (sample in workout.cadences) {
                                    cadences.put(
                                        JSONObject()
                                            .put("start_ms", sample.startMs)
                                            .put("spm", sample.spm),
                                    )
                                }
                            },
                        )
                    }
                    if (workout.gpsPoints.isNotEmpty()) {
                        item.put(
                            "gps_points",
                            JSONArray().also { points ->
                                for (point in workout.gpsPoints) {
                                    points.put(
                                        JSONArray()
                                            .put(point.startMs)
                                            .put(point.latitude)
                                            .put(point.longitude)
                                            .apply { point.altitudeM?.let { put(it) } },
                                    )
                                }
                            },
                        )
                    }
                    items.put(item)
                }
            },
        )
        root.put(
            "ecg_records",
            JSONArray().also { records ->
                for (record in ecgRecords) {
                    records.put(
                        JSONObject()
                            .put("start_ms", record.startMs)
                            .put("end_ms", record.endMs)
                            .put("avg_hr", record.averageHeartRate)
                            .put("sample_rate_hz", WatchEcgFileParser.SAMPLE_RATE_HZ)
                            .put("duration_s", WatchEcgFileParser.DURATION_SECONDS)
                            .put("classification_code", record.sourceResult)
                            .put("source_version", record.sourceVersion)
                            .put(
                                "waveform_gz_b64",
                                WatchEcgFileParser.waveformGzipBase64(
                                    record.waveformMicrovolts,
                                ),
                            ),
                    )
                }
            },
        )
        pulseArrhythmiaCapability?.let {
            root.put("pulse_arrhythmia_capability", it.toJson())
        }
        pulseArrhythmiaProgress?.let {
            root.put("pulse_arrhythmia_progress", it.toJson())
        }
        root.put(
            "pulse_arrhythmia_records",
            JSONArray().also { records ->
                for (record in pulseArrhythmiaRecords) records.put(record.toJson())
            },
        )
        return root.toString()
    }
}

internal object WatchFitnessProtocol {
    const val SERVICE = 0x07
    const val STEP_COUNT = 0x0a
    const val STEP_DATA = 0x0b
    const val SLEEP_COUNT = 0x0c
    const val SLEEP_DATA = 0x0d
    const val TOTALS = 0x03

    private data class StepSample(
        val steps: Int,
        val calories: Int,
        val distance: Int,
        val heartRate: Int,
        val oxygen: Int,
        val restingHeartRate: Int,
    )

    fun pageCount(response: WatchFields): Int {
        if (response.has(127)) return 0
        return WatchFields.parse(response.requireBytes(0x81)).unsigned(2, 0)
    }

    /**
     * Huawei Fitness returns pages from oldest to newest. When a range has more pages than the
     * per-sync budget, reading from zero would repeatedly return only the oldest hours and could
     * never deliver current minute heart-rate samples. Prefer the newest bounded tail instead.
     */
    fun latestPageIndexes(pageCount: Int, limit: Int): List<Int> {
        if (pageCount <= 0 || limit <= 0) return emptyList()
        val count = minOf(pageCount, limit)
        return (pageCount - count until pageCount).toList()
    }

    fun stepPage(response: WatchFields): List<WatchFitnessSample> {
        if (response.has(127)) return emptyList()
        val outer = WatchWire.records(response.requireBytes(0x81))
        var baseSeconds = 0
        val rows = ArrayList<ByteArray>()
        for (record in outer) {
            when (record.tag) {
                0x03 -> {
                    if (record.value.size != 4) {
                        throw WatchProtocolException("步数数据时间戳长度异常")
                    }
                    baseSeconds = ByteBuffer.wrap(record.value).int
                }
                0x84 -> rows += record.value
            }
        }
        if (baseSeconds <= 0) throw WatchProtocolException("步数数据缺少时间戳")
        val result = ArrayList<WatchFitnessSample>(rows.size)
        for (row in rows) {
            val fields = WatchFields.parse(row)
            val offsetMinutes = fields.unsigned(5, -1)
            if (offsetMinutes !in 0..1440) continue
            val sample = parseStepData(fields.requireBytes(6))
            val seconds = baseSeconds.toLong() + offsetMinutes.toLong() * 60L
            val start = Math.floorDiv(seconds, 60L) * 60_000L
            if (start <= 0) continue
            val activityValid = sample.steps in 0..1000 &&
                sample.distance in 0..10_000 &&
                sample.calories in 0..100_000
            val heart = sample.heartRate.takeIf { it in 1..250 }
            val oxygen = sample.oxygen.takeIf { it in 1..100 }
            val restingHeart = sample.restingHeartRate.takeIf { it in 25..220 }
            // Daily fitness minute TLV 9: absent is unknown; 0 is low/unspecified, 1 moderate/high.
            val intensity = fields.bytesOrEmpty(9).takeIf { it.size in 1..4 }
                ?.let(WatchDictionaryWire::integerValue)?.takeIf { it in 0..1 }
            if (!activityValid && heart == null && oxygen == null &&
                restingHeart == null && intensity == null
            ) continue
            result += WatchFitnessSample(
                startMs = start,
                steps = sample.steps.takeIf { activityValid },
                calories = sample.calories.takeIf { activityValid },
                distanceM = sample.distance.takeIf { activityValid },
                heartRate = heart,
                oxygen = oxygen,
                restingHeartRate = restingHeart,
                exerciseIntensity = intensity,
            )
        }
        return result
    }

    class IntervalStats {
        var entries = 0
        var invalid = 0
        var unknown = 0
        var clipped = 0
    }

    // Service 7/32 carries intervals, not a score. Expand [start, end) only for
    // recognized exercise types. Different intervals can cover the same minute.
    fun intensityMinutes(response: WatchFields, from: Int, until: Int, stats: IntervalStats): Set<Long> {
        val minutes = linkedSetOf<Long>()
        for (block in WatchWire.records(response.requireBytes(0x82))) {
            if (block.tag != 0x83) continue
            stats.entries++
            val entry = WatchFields.parse(block.value)
            val start = entry.intValue(4, -1)
            val end = entry.intValue(5, -1)
            if (entry.unsigned(6, -1) !in setOf(0, 1, 2, 3, 4, 9)) {
                stats.unknown++
                continue
            }
            if (start <= 0 || end <= start || end - start > 86_400) {
                stats.invalid++
                continue
            }
            val first = maxOf(start, from) / 60
            val last = minOf(end, until) / 60
            if (last <= first) stats.clipped++
            for (minute in first until last) minutes.add(minute * 60_000L)
        }
        return minutes
    }

    fun sleepPage(response: WatchFields): List<WatchSleepSegment> {
        if (response.has(127)) return emptyList()
        val result = ArrayList<WatchSleepSegment>()
        for (record in WatchWire.records(response.requireBytes(0x81))) {
            if (record.tag != 0x83) continue
            val fields = WatchFields.parse(record.value)
            val rawStage = fields.unsigned(4, -1)
            val stage = when (rawStage) {
                6 -> "light"
                7 -> "deep"
                else -> continue
            }
            val stamp = fields.bytesOrEmpty(5)
            if (stamp.size != 6) continue
            val seconds = ((stamp[0].toInt() and 0xff) shl 24) or
                ((stamp[1].toInt() and 0xff) shl 16) or
                ((stamp[2].toInt() and 0xff) shl 8) or
                (stamp[3].toInt() and 0xff)
            val minutes = ((stamp[4].toInt() and 0xff) shl 8) or
                (stamp[5].toInt() and 0xff)
            if (seconds <= 0 || minutes !in 1..2880) continue
            val start = seconds.toLong() * 1000L
            result += WatchSleepSegment(
                startMs = start,
                endMs = start + minutes.toLong() * 60_000L,
                stage = stage,
            )
        }
        return result
    }

    fun totals(response: WatchFields): WatchDailyTotals {
        if (response.has(127)) throw WatchProtocolException("今日活动汇总未确认")
        var steps = 0L
        var distance = 0L
        var calories = 0L
        for (record in WatchWire.records(response.requireBytes(0x81))) {
            if (record.tag != 0x83) continue
            val item = WatchFields.parse(record.value)
            steps += number(item, 5, 4)
            calories += number(item, 6, 2)
            distance += number(item, 7, 4)
            if (steps > 200_000 || distance > 1_000_000 || calories > 100_000_000) {
                throw WatchProtocolException("今日活动汇总超出范围")
            }
        }
        val now = System.currentTimeMillis()
        val zone = java.time.ZoneId.systemDefault()
        val start = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .atStartOfDay(zone).toInstant().toEpochMilli()
        val next = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = maxOf(start + 1, minOf(now, next))
        return WatchDailyTotals(
            startMs = start,
            endMs = end,
            steps = steps.toInt(),
            distanceM = distance.toInt(),
            calories = calories.toInt(),
        )
    }

    private fun parseStepData(data: ByteArray): StepSample {
        if (data.isEmpty()) throw WatchProtocolException("步数子记录为空")
        var cursor = 0
        val first = data[cursor++].toInt() and 0xff
        val second = if (first and 0x80 != 0) {
            if (cursor >= data.size) throw WatchProtocolException("步数子记录缺少第二特征位图")
            data[cursor++].toInt() and 0xff
        } else {
            0
        }
        var steps = -1
        var calories = -1
        var distance = -1
        var heart = -1
        var oxygen = -1
        var restingHeart = -1
        var bit = 1
        while (bit <= 0x40) {
            if (first and bit != 0) {
                if (bit == 0x20 || bit == 0x40) {
                    if (cursor >= data.size) throw WatchProtocolException("步数单字节特征越界")
                    val value = data[cursor++].toInt() and 0xff
                    if (bit == 0x40) heart = value
                } else {
                    if (cursor + 1 >= data.size) throw WatchProtocolException("步数双字节特征越界")
                    val value = ((data[cursor].toInt() and 0xff) shl 8) or
                        (data[cursor + 1].toInt() and 0xff)
                    cursor += 2
                    when (bit) {
                        0x02 -> steps = if (value == 0xffff) 0 else value
                        0x04 -> calories = if (value == 0xffff) 0 else value
                        0x08 -> distance = if (value == 0xffff) 0 else value
                    }
                }
            }
            bit = bit shl 1
        }
        bit = 1
        while (bit <= 0x80) {
            if (second and bit != 0) {
                if (cursor >= data.size) throw WatchProtocolException("步数第二特征越界")
                val value = data[cursor++].toInt() and 0xff
                if (bit == 0x01) oxygen = value
                if (bit == 0x02) restingHeart = value
            }
            bit = bit shl 1
        }
        return StepSample(steps, calories, distance, heart, oxygen, restingHeart)
    }

    private fun number(fields: WatchFields, tag: Int, length: Int): Long {
        val value = fields.bytesOrEmpty(tag)
        if (value.isEmpty() || value.size != length) return 0
        var result = 0L
        for (byte in value) result = (result shl 8) or (byte.toLong() and 0xff)
        return result
    }
}
