package com.iag.lightstick

import org.json.JSONObject
import kotlin.random.Random

/** The sole mapping between server color_type numbers and client behavior. */
enum class StickColorType(val wireValue: Int) {
    FLASH(1), BREATHE(2), RANDOM(3), SOLID(4), RAINBOW(5);

    companion object {
        private val byWire = entries.associateBy { it.wireValue }
        fun fromWire(value: Int): StickColorType = byWire[value] ?: error("未知灯效类型：$value")
    }
}

data class StickPreset(
    val name: String,
    val color: String,
    val colorType: StickColorType,
    val interval: Int? = null,
    val value: String? = null,
    val id: String? = null,
) {
    init {
        require(name.isNotBlank()) { "灯效名称不能为空" }
        StickProtocol.normalizeColor(color)
        value?.let(StickProtocol::normalizeColor)
        if (colorType == StickColorType.RAINBOW) require(interval == null || interval > 0) { "彩环周期必须大于零" }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("color", StickProtocol.normalizeColor(color))
        put("color_type", colorType.wireValue)
        interval?.let { put("interval", it) }
        value?.let { put("value", StickProtocol.normalizeColor(it)) }
        id?.let { put("id", it) }
    }

    companion object {
        fun fromJson(obj: JSONObject): StickPreset {
            fun integer(key: String): Int {
                val number = obj.get(key) as? Number ?: error("$key 必须为整数")
                val long = number.toLong()
                require(number.toDouble().isFinite() && number.toDouble() == long.toDouble() && long in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "$key 必须为整数" }
                return long.toInt()
            }
            val rawId = obj.opt("id")
            require(rawId == null || rawId == JSONObject.NULL || rawId is String || rawId is Number) { "id 格式错误" }
            return StickPreset(
                name = obj.getString("name"),
                color = StickProtocol.normalizeColor(obj.getString("color")),
                colorType = StickColorType.fromWire(integer("color_type")),
                interval = if (obj.has("interval") && !obj.isNull("interval")) integer("interval") else null,
                value = if (obj.has("value") && !obj.isNull("value")) StickProtocol.normalizeColor(obj.getString("value")) else null,
                id = if (rawId == null || rawId == JSONObject.NULL) null else rawId.toString(),
            )
        }

        fun parseResponse(json: String): List<StickPreset> = parseResponse(JSONObject(json))
        fun parseResponse(response: JSONObject): List<StickPreset> {
            require(response.getInt("code") == 200) { response.optString("message", "读取灯效预设失败") }
            val colors = response.getJSONObject("data").getJSONArray("colors")
            return List(colors.length()) { fromJson(colors.getJSONObject(it)) }
        }
    }
}

fun interface StickCancellation { fun cancel() }
fun interface StickScheduler { fun schedule(delayMs: Long, task: () -> Unit): StickCancellation }

/** Single-stick manual effects only. No venue-wide synchronization or speculative firmware frames. */
class StickEffects(
    private val scheduler: StickScheduler,
    private val send: (ByteArray) -> Unit,
    initialColor: String = StickProtocol.CONNECT_COLOR,
    initialBrightness: Int = 100,
    private val onPresetChanged: (StickPreset) -> Unit = {},
    private val onManualOperation: () -> Unit = {},
    private val chooseIndex: (Int) -> Int = { Random.nextInt(it) },
) {
    var currentColor: String = StickProtocol.normalizeColor(initialColor)
        private set
    var brightness: Int = initialBrightness.also { require(it in 0..100) }
        private set
    var activePreset: StickPreset? = null
        private set
    var dragging: Boolean = false
        private set

    private var generation = 0L
    private var rainbowTask: StickCancellation? = null
    private var previewTask: StickCancellation? = null

    fun restore(color: String, brightness: Int) {
        val normalized = StickProtocol.normalizeColor(color)
        require(brightness in 0..100) { "亮度必须在 0..100" }
        stop()
        currentColor = normalized
        this.brightness = brightness
    }

    fun select(preset: StickPreset, presets: List<StickPreset> = listOf(preset), wheelColor: String? = null) {
        val resolved = if (preset.colorType == StickColorType.RANDOM) {
            val candidates = presets.filter { it.colorType != StickColorType.RANDOM && it != preset &&
                (preset.id == null || it.id == null || it.id != preset.id) }
            require(candidates.isNotEmpty()) { "没有可随机选择的其他灯效" }
            val index = chooseIndex(candidates.size)
            require(index in candidates.indices) { "随机选择越界" }
            candidates[index]
        } else preset
        val picked = wheelColor?.let(StickProtocol::normalizeColor)
        val selected = if (picked == null) resolved else resolved.copy(
            color = picked,
            value = if (resolved.colorType == StickColorType.SOLID) picked else resolved.value,
        )
        manualOperation()
        if (picked != null) currentColor = picked
        activePreset = selected
        onPresetChanged(selected)
        when (selected.colorType) {
            StickColorType.SOLID -> send(StickProtocol.color(selected.value ?: currentColor, brightness))
            StickColorType.FLASH -> send(StickProtocol.flash(selected.color, selected.interval ?: 0))
            StickColorType.BREATHE -> send(StickProtocol.breathe(selected.color, selected.interval ?: 0))
            StickColorType.RAINBOW -> startRainbow(selected.interval?.toLong() ?: DEFAULT_RAINBOW_INTERVAL_MS, picked)
            StickColorType.RANDOM -> error("随机结果不能再次指向随机项")
        }
    }

    fun setColor(hex: String) {
        val normalized = StickProtocol.normalizeColor(hex)
        manualOperation()
        currentColor = normalized
        sendCurrentColor()
    }

    /** Slider changes only update state; the release callback emits exactly one fixed-color frame. */
    fun setBrightness(value: Int, finished: Boolean = true) {
        require(value in 0..100) { "亮度必须在 0..100" }
        manualOperation()
        brightness = value
        if (finished) sendCurrentColor()
    }

    fun startColorDrag(hex: String = currentColor) {
        val normalized = StickProtocol.normalizeColor(hex)
        manualOperation()
        currentColor = normalized
        dragging = true
        schedulePreview(generation)
    }

    fun updateColorDrag(hex: String) {
        val normalized = StickProtocol.normalizeColor(hex)
        if (!dragging) startColorDrag(normalized) else currentColor = normalized
    }

    fun endColorDrag(hex: String = currentColor) {
        val normalized = StickProtocol.normalizeColor(hex)
        manualOperation()
        currentColor = normalized
        sendCurrentColor()
    }

    fun stop() {
        generation++
        rainbowTask?.cancel()
        previewTask?.cancel()
        rainbowTask = null
        previewTask = null
        dragging = false
        activePreset = null
    }

    fun disconnect() = stop()

    private fun manualOperation() {
        stop()
        onManualOperation()
    }

    private fun sendCurrentColor() = send(StickProtocol.color(currentColor, brightness))

    private fun schedulePreview(token: Long) {
        previewTask = scheduler.schedule(COLOR_DRAG_INTERVAL_MS) {
            if (token != generation || !dragging) return@schedule
            sendCurrentColor()
            if (token == generation && dragging) schedulePreview(token)
        }
    }

    private fun startRainbow(interval: Long, firstColor: String?) {
        val token = generation
        val palette = firstColor?.let(::paletteStartingWith) ?: RAINBOW_COLORS
        var index = 0
        if (firstColor != null) {
            send(StickProtocol.color(firstColor))
            index = 1
        }
        fun scheduleNext() {
            rainbowTask = scheduler.schedule(interval) {
                if (token != generation) return@schedule
                send(StickProtocol.color(palette[index]))
                index = (index + 1) % palette.size
                if (token == generation) scheduleNext()
            }
        }
        scheduleNext()
    }

    companion object {
        const val DEFAULT_RAINBOW_INTERVAL_MS = 500L
        const val COLOR_DRAG_INTERVAL_MS = 100L
        val RAINBOW_COLORS = listOf("#FF0000", "#FF7F00", "#FFFF00", "#00FF00", "#00BFFF", "#0000FF", "#8B00FF")

        internal fun paletteStartingWith(color: String): List<String> =
            listOf(color) + RAINBOW_COLORS.filterNot { it == color }.take(RAINBOW_COLORS.size - 1)
    }
}
