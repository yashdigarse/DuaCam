package com.duocam.app.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Pure geometry and policy: no Android imports, so it is unit-testable on any JVM. */

data class Dim(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height
    val shortSide: Int get() = minOf(width, height)
    fun swapped() = Dim(height, width)
    /** Size after rotating by a multiple of 90 degrees. */
    fun rotated(degrees: Int) = if (degrees % 180 == 0) this else swapped()
    override fun toString() = "${width}×$height"
}

enum class Quality(val label: String, val shortSide: Int) {
    HD("720p", 720), FHD("1080p", 1080), UHD("4K", 2160);
    fun lower(): Quality? = entries.getOrNull(ordinal - 1)
}

data class Outputs(val landscape: Dim, val portrait: Dim)

/** Centered crop as a fraction of the upright frame, for a target aspect (width / height). */
data class Fraction(val x: Float, val y: Float)

fun cropFraction(frame: Dim, aspect: Float): Fraction {
    val frameAspect = frame.width.toFloat() / frame.height
    return if (frameAspect > aspect) Fraction(aspect / frameAspect, 1f)
    else Fraction(1f, frameAspect / aspect)
}

private val TIERS = intArrayOf(2160, 1440, 1080, 720)

/** Largest standard short side that fits the crop without upscaling (720p is the floor). */
private fun tierFor(cropShortSide: Float, requested: Quality): Int =
    TIERS.firstOrNull { it <= requested.shortSide && it <= cropShortSide * 1.02f } ?: 720

fun planOutputs(upright: Dim, requested: Quality): Outputs {
    fun cropShort(aspect: Float): Float {
        val f = cropFraction(upright, aspect)
        return minOf(upright.width * f.x, upright.height * f.y)
    }
    val l = tierFor(cropShort(16f / 9f), requested)
    val p = tierFor(cropShort(9f / 16f), requested)
    return Outputs(Dim(l * 16 / 9, l), Dim(p, p * 16 / 9))
}

/**
 * Picks the camera stream that gives both files the most real pixels, then the smallest
 * such stream (less heat). One of the two files always comes from the narrow crop, so the
 * worse of the two is ranked first.
 */
fun pickSource(candidates: List<Dim>, requested: Quality): Dim? {
    fun score(d: Dim): Pair<Int, Int> {
        val o = planOutputs(d, requested)
        val a = o.landscape.shortSide
        val b = o.portrait.shortSide
        return minOf(a, b) to maxOf(a, b)
    }
    return candidates
        .filter { it.width <= 4096 && it.height <= 3072 }
        .maxWithOrNull(
            compareBy<Dim>({ score(it).first }, { score(it).second })
                .thenByDescending { it.area }
        )
}

/**
 * Column-major 3x3 matrix mapping output texture coordinates (0..1, y up) to coordinates in
 * the camera frame as it appears after SurfaceTexture's transform: upright for the device's
 * natural orientation, and mirrored for the front camera.
 *
 * @param deviceDegrees clockwise rotation of the device from natural (0/90/180/270)
 * @param mirrorOutput true only for the front-camera viewfinder
 */
fun textureMatrix(crop: Fraction, deviceDegrees: Int, front: Boolean, mirrorOutput: Boolean): FloatArray {
    val angle = Math.toRadians((if (front) -deviceDegrees else deviceDegrees).toDouble())
    val c = cos(angle).roundToInt().toFloat()
    val s = sin(angle).roundToInt().toFloat()
    val sx = crop.x * (if (mirrorOutput) -1f else 1f)
    val sy = crop.y
    val flip = if (front) -1f else 1f
    val a = flip * c * sx
    val b = s * sx
    val d = flip * -s * sy
    val e = c * sy
    val tx = 0.5f - 0.5f * (a + d)
    val ty = 0.5f - 0.5f * (b + e)
    return floatArrayOf(a, b, 0f, d, e, 0f, tx, ty, 1f)
}

/** Snaps an orientation-sensor reading to 0/90/180/270 with hysteresis around the diagonals. */
fun snapOrientation(raw: Int, previous: Int): Int {
    val distance = abs((raw - previous + 540) % 360 - 180)
    return if (distance <= 55) previous else ((raw + 45) / 90 * 90) % 360
}

fun zoomPresets(min: Float, max: Float): List<Float> {
    val presets = mutableListOf<Float>()
    if (min < 0.95f) presets += min
    presets += listOf(1f, 2f, 5f).filter { it >= min - 0.01f && it <= max + 0.01f }
    // No 5x on this device: offer its real maximum instead.
    if (max < 4.99f && max > 2.2f) presets += max
    return presets
}

fun zoomLabel(ratio: Float): String {
    val tenths = (ratio * 10).roundToInt()
    return if (tenths % 10 == 0) "${tenths / 10}×" else "${tenths / 10}.${tenths % 10}×"
}

fun videoBitrate(size: Dim, fps: Int): Int =
    (size.area * fps * 0.18).toLong().coerceIn(4_000_000L, 80_000_000L).toInt()

/** Seconds that can be recorded before the free-space reserve is reached. */
fun recordableSeconds(freeBytes: Long, bytesPerSecond: Long, reserveBytes: Long): Long =
    ((freeBytes - reserveBytes) / bytesPerSecond.coerceAtLeast(1)).coerceAtLeast(0)
