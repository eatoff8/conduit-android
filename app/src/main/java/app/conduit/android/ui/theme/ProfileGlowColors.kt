package app.conduit.android.ui.theme

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.core.graphics.scale
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One profile glow color in sRGB `0.0..1.0`. */
@Immutable
data class ProfileGlowRgb(
    val red: Double,
    val green: Double,
    val blue: Double,
) {
    val hex: String
        get() = String.format(
            Locale.US,
            "#%02x%02x%02x",
            (red.coerceIn(0.0, 1.0) * 255.0).roundToInt(),
            (green.coerceIn(0.0, 1.0) * 255.0).roundToInt(),
            (blue.coerceIn(0.0, 1.0) * 255.0).roundToInt(),
        )

    fun toColor(): Color = Color(
        red = red.coerceIn(0.0, 1.0).toFloat(),
        green = green.coerceIn(0.0, 1.0).toFloat(),
        blue = blue.coerceIn(0.0, 1.0).toFloat(),
        alpha = 1f,
    )

    /** Hue in degrees `0..<360`, saturation and brightness (value) in `0..1`. */
    fun toHsb(): Triple<Double, Double, Double> {
        val high = max(red, max(green, blue))
        val low = min(red, min(green, blue))
        val delta = high - low
        if (delta <= 0.0) return Triple(0.0, 0.0, high)
        var hue = when (high) {
            red -> (green - blue) / delta
            green -> (blue - red) / delta + 2.0
            else -> (red - green) / delta + 4.0
        } * 60.0
        if (hue < 0.0) hue += 360.0
        return Triple(hue, delta / high, high)
    }

    /** Hue in degrees `0..<360`, saturation and lightness in `0..1`. */
    fun toHsl(): Triple<Double, Double, Double> =
        CustomAccentColor.hsl(CustomAccentColor.RGB(red, green, blue))

    /** Whether two glows read as the same color (< 30° hue apart, or two similar greys). */
    fun looksLike(other: ProfileGlowRgb): Boolean {
        val (h1, s1, v1) = toHsb()
        val (h2, s2, v2) = other.toHsb()
        val grey1 = s1 < 0.15
        val grey2 = s2 < 0.15
        if (grey1 || grey2) {
            return grey1 && grey2 && abs(v1 - v2) < 0.2
        }
        val distance = abs(h1 - h2)
        return min(distance, 360.0 - distance) < ProfileGlowColors.DISTINCT_HUE_DEGREES
    }

    companion object {
        fun fromHex(hex: String): ProfileGlowRgb? {
            val parsed = CustomAccentColor.fromHex(hex.trim()) ?: return null
            val rgb = parsed.picked
            return ProfileGlowRgb(rgb.red, rgb.green, rgb.blue)
        }

        fun fromHsb(hue: Double, saturation: Double, brightness: Double): ProfileGlowRgb {
            val s = saturation.coerceIn(0.0, 1.0)
            val v = brightness.coerceIn(0.0, 1.0)
            val h = (((hue % 360.0) + 360.0) % 360.0) / 60.0
            val chroma = v * s
            val x = chroma * (1.0 - abs((h % 2.0) - 1.0))
            val (r, g, b) = when {
                h < 1.0 -> Triple(chroma, x, 0.0)
                h < 2.0 -> Triple(x, chroma, 0.0)
                h < 3.0 -> Triple(0.0, chroma, x)
                h < 4.0 -> Triple(0.0, x, chroma)
                h < 5.0 -> Triple(x, 0.0, chroma)
                else -> Triple(chroma, 0.0, x)
            }
            val m = v - chroma
            return ProfileGlowRgb(
                red = (r + m).coerceIn(0.0, 1.0),
                green = (g + m).coerceIn(0.0, 1.0),
                blue = (b + m).coerceIn(0.0, 1.0),
            )
        }

        fun fromHsl(hue: Double, saturation: Double, lightness: Double): ProfileGlowRgb {
            val normalizedHue = ((hue % 360.0) + 360.0) % 360.0
            val rgb = CustomAccentColor.rgb(
                hue = normalizedHue,
                saturation = saturation.coerceIn(0.0, 1.0),
                lightness = lightness.coerceIn(0.0, 1.0),
            )
            return ProfileGlowRgb(rgb.red, rgb.green, rgb.blue)
        }
    }
}

/**
 * 32×32 sRGB 24-bucket hue extractor matching iOS `ProfileGlowPalette`, plus pure-Kotlin
 * RGB->HSL clamping for pleasant Living Canvas tinting in [ConduitBackdrop].
 */
object ProfileGlowColors {
    const val SAMPLE_SIDE: Int = 32
    const val BUCKET_COUNT: Int = 24
    const val MAX_COLORS: Int = 3
    const val DISTINCT_HUE_DEGREES: Double = 30.0
    const val MIN_SATURATION: Double = 0.2
    const val MIN_BRIGHTNESS: Double = 0.2
    const val MIN_SHARE: Double = 0.04
    const val GLOW_MIN_SATURATION: Double = 0.45
    const val GLOW_MIN_BRIGHTNESS: Double = 0.75
    const val HSL_MIN_SATURATION: Double = 0.45
    const val HSL_MAX_SATURATION: Double = 0.85
    const val HSL_MIN_LIGHTNESS: Double = 0.48
    const val HSL_MAX_LIGHTNESS: Double = 0.68

    /** Extracts up to [MAX_COLORS] distinct lifted glow hues from a bot avatar [Bitmap]. */
    fun extractPalette(bitmap: Bitmap): List<ProfileGlowRgb> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return emptyList()
        // Coil 3 decodes HARDWARE bitmaps on API 26+, which do not support getPixels().
        val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return emptyList()
        } else {
            bitmap
        }
        val scaled = if (readable.width == SAMPLE_SIDE && readable.height == SAMPLE_SIDE) {
            readable
        } else {
            readable.scale(SAMPLE_SIDE, SAMPLE_SIDE, filter = true)
        }
        return try {
            val pixels = IntArray(SAMPLE_SIDE * SAMPLE_SIDE)
            scaled.getPixels(pixels, 0, SAMPLE_SIDE, 0, 0, SAMPLE_SIDE, SAMPLE_SIDE)
            extractPaletteFromArgb(pixels)
        } finally {
            if (scaled !== readable) scaled.recycle()
            if (readable !== bitmap) readable.recycle()
        }
    }

    /** Convenience extractor returning the primary backdrop glow tint for a bot avatar, or `null`. */
    fun extractAccentColor(bitmap: Bitmap): Color? =
        extractPalette(bitmap).firstOrNull()?.toColor()

    /** Pure-JVM convenience returning the primary backdrop glow tint from ARGB pixels, or `null`. */
    fun extractAccentColorFromArgb(argbPixels: IntArray): Color? =
        extractPaletteFromArgb(argbPixels).firstOrNull()?.toColor()

    /** Pure-JVM 24-bucket weighted hue extraction over ARGB pixel integers. */
    fun extractPaletteFromArgb(argbPixels: IntArray): List<ProfileGlowRgb> {
        val weights = DoubleArray(BUCKET_COUNT)
        val sumR = DoubleArray(BUCKET_COUNT)
        val sumG = DoubleArray(BUCKET_COUNT)
        val sumB = DoubleArray(BUCKET_COUNT)
        var totalWeight = 0.0

        for (argb in argbPixels) {
            val alpha = ((argb ushr 24) and 0xFF) / 255.0
            if (alpha < 0.5) continue
            val r = ((argb ushr 16) and 0xFF) / 255.0
            val g = ((argb ushr 8) and 0xFF) / 255.0
            val b = (argb and 0xFF) / 255.0
            val pixel = ProfileGlowRgb(r, g, b)
            val (hue, sat, value) = pixel.toHsb()
            if (sat < MIN_SATURATION || value < MIN_BRIGHTNESS) continue
            val weight = sat * value
            val bucket = min((hue / (360.0 / BUCKET_COUNT)).toInt(), BUCKET_COUNT - 1)
            weights[bucket] += weight
            sumR[bucket] += r * weight
            sumG[bucket] += g * weight
            sumB[bucket] += b * weight
            totalWeight += weight
        }
        if (totalWeight <= 0.0) return emptyList()

        val sortedBuckets = (0 until BUCKET_COUNT).sortedByDescending { weights[it] }
        val picked = ArrayList<ProfileGlowRgb>(MAX_COLORS)
        for (bucket in sortedBuckets) {
            if (picked.size >= MAX_COLORS) break
            val weight = weights[bucket]
            if (weight / totalWeight < MIN_SHARE) break
            val mean = ProfileGlowRgb(sumR[bucket] / weight, sumG[bucket] / weight, sumB[bucket] / weight)
            val glow = liftForGlow(mean)
            if (picked.any { it.looksLike(glow) }) continue
            picked.add(glow)
        }
        return picked
    }

    /** Lifts saturation and brightness in HSB space so muted avatar pigments still glow cleanly. */
    fun liftForGlow(color: ProfileGlowRgb): ProfileGlowRgb {
        val (hue, sat, value) = color.toHsb()
        return ProfileGlowRgb.fromHsb(
            hue = hue,
            saturation = max(sat, GLOW_MIN_SATURATION),
            brightness = max(value, GLOW_MIN_BRIGHTNESS),
        )
    }

    /**
     * Pure-Kotlin RGB->HSL clamping helper so extracted or custom hues stay within a pleasant
     * saturation and lightness band for Living Canvas tinting.
     */
    fun clampForGlowHsl(
        color: ProfileGlowRgb,
        minSaturation: Double = HSL_MIN_SATURATION,
        maxSaturation: Double = HSL_MAX_SATURATION,
        minLightness: Double = HSL_MIN_LIGHTNESS,
        maxLightness: Double = HSL_MAX_LIGHTNESS,
    ): ProfileGlowRgb {
        val (hue, sat, lightness) = color.toHsl()
        return ProfileGlowRgb.fromHsl(
            hue = hue,
            saturation = sat.coerceIn(minSaturation, maxSaturation),
            lightness = lightness.coerceIn(minLightness, maxLightness),
        )
    }
}

/** Assigns distinct glow hues (>= 30° apart) across bots/profiles in order. */
object ProfileGlowAssignment {
    fun assign(
        order: List<String>,
        palettes: Map<String, List<ProfileGlowRgb>>,
        picked: Map<String, ProfileGlowRgb> = emptyMap(),
    ): Map<String, ProfileGlowRgb> {
        val orderSet = order.toSet()
        val result = LinkedHashMap<String, ProfileGlowRgb>()
        val taken = ArrayList<ProfileGlowRgb>()
        for (profile in order) {
            val manual = picked[profile]
            if (manual != null && profile in orderSet) {
                result[profile] = manual
                taken.add(manual)
            }
        }
        for (profile in order) {
            if (profile in result) continue
            val palette = palettes[profile].orEmpty()
            val primary = palette.firstOrNull() ?: continue
            val distinct = palette.firstOrNull { candidate -> taken.none { it.looksLike(candidate) } }
                ?: primary
            result[profile] = distinct
            taken.add(distinct)
        }
        return result
    }

    /**
     * Priority resolution for one profile's backdrop glow:
     * manual hex pick -> avatar assigned glow -> bot color hex -> fallback accent.
     */
    fun resolveGlowColor(
        pickedHex: String?,
        assignedFromAvatar: ProfileGlowRgb?,
        botColorHex: String?,
        fallbackAccent: Color = ConduitColors.Accent,
    ): Color {
        pickedHex?.let(ProfileGlowRgb::fromHex)?.let { return it.toColor() }
        assignedFromAvatar?.let { return it.toColor() }
        botColorHex?.let(ProfileGlowRgb::fromHex)?.let { return it.toColor() }
        return fallbackAccent
    }
}
