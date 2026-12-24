package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.SimPosition
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

/** A smooth curve through a path's points, addressed by distance walked from its start. */
internal class PathLine(control: List<SimPosition>, val loop: Boolean) {
    val points: List<SimPosition> = smooth(control, loop)
    private val at = DoubleArray(points.size)

    init {
        for (i in 1 until points.size) at[i] = at[i - 1] + points[i - 1].distanceTo(points[i])
    }

    val length: Double = at.last().coerceAtLeast(0.01)

    /** Position [side] metres to the right of someone walking the line forwards, [s] metres along it. */
    fun offset(s: Double, side: Double): SimPosition {
        val d = if (loop) ((s % length) + length) % length else s.coerceIn(0.0, length)
        var i = at.binarySearch(d).let { if (it < 0) -it - 2 else it }.coerceIn(0, points.size - 2)
        while (i < points.size - 2 && at[i + 1] == at[i]) i++
        val a = points[i]
        val b = points[i + 1]
        val seg = (at[i + 1] - at[i]).coerceAtLeast(1e-9)
        val f = ((d - at[i]) / seg).coerceIn(0.0, 1.0)
        val ux = (b.xM - a.xM) / seg
        val uy = (b.yM - a.yM) / seg
        // Screen axes: y grows downwards, so the walker's right is (-uy, ux).
        return SimPosition(a.xM + (b.xM - a.xM) * f - uy * side, a.yM + (b.yM - a.yM) * f + ux * side)
    }

    companion object {
        private const val STEP_M = 0.5

        /** Drops points of a freehand stroke that lie within [toleranceM] of the simplified line (Ramer-Douglas-Peucker). */
        fun simplify(raw: List<SimPosition>, toleranceM: Double = 0.7): List<SimPosition> {
            if (raw.size < 3) return raw
            val keep = BooleanArray(raw.size)
            keep[0] = true
            keep[raw.size - 1] = true
            val stack = ArrayDeque(listOf(0 to raw.size - 1))
            while (stack.isNotEmpty()) {
                val (lo, hi) = stack.removeLast()
                var worst = -1
                var worstD = toleranceM
                for (i in lo + 1 until hi) {
                    val d = distanceToSegment(raw[i], raw[lo], raw[hi])
                    if (d > worstD) {
                        worstD = d
                        worst = i
                    }
                }
                if (worst >= 0) {
                    keep[worst] = true
                    stack.addLast(lo to worst)
                    stack.addLast(worst to hi)
                }
            }
            return raw.filterIndexed { i, _ -> keep[i] }
        }

        private fun distanceToSegment(p: SimPosition, a: SimPosition, b: SimPosition): Double {
            val dx = b.xM - a.xM
            val dy = b.yM - a.yM
            val len2 = dx * dx + dy * dy
            if (len2 == 0.0) return p.distanceTo(a)
            val t = (((p.xM - a.xM) * dx + (p.yM - a.yM) * dy) / len2).coerceIn(0.0, 1.0)
            return hypot(p.xM - a.xM - t * dx, p.yM - a.yM - t * dy)
        }

        /** Catmull-Rom through every control point, sampled about every [STEP_M]. */
        private fun smooth(control: List<SimPosition>, loop: Boolean): List<SimPosition> {
            val c = control.filterIndexed { i, p -> i == 0 || p.distanceTo(control[i - 1]) > 0.05 }
                .let { if (loop && it.size > 2 && it.first().distanceTo(it.last()) < 0.05) it.dropLast(1) else it }
            if (c.size < 2) return listOf(control.first(), SimPosition(control.first().xM + 0.01, control.first().yM))
            val n = c.size
            fun get(i: Int): SimPosition = when {
                loop -> c[((i % n) + n) % n]
                i < 0 -> SimPosition(2 * c[0].xM - c[1].xM, 2 * c[0].yM - c[1].yM)
                i >= n -> SimPosition(2 * c[n - 1].xM - c[n - 2].xM, 2 * c[n - 1].yM - c[n - 2].yM)
                else -> c[i]
            }
            val out = arrayListOf(c[0])
            for (i in 0 until if (loop) n else n - 1) {
                val steps = ceil(get(i).distanceTo(get(i + 1)) / STEP_M).toInt().coerceIn(1, 400)
                for (k in 1..steps) {
                    out.add(centripetal(get(i - 1), get(i), get(i + 1), get(i + 2), k.toDouble() / steps))
                }
            }
            return out
        }

        /** Centripetal parameterisation: no loops or overshoot where points are unevenly spaced. */
        private fun centripetal(p0: SimPosition, p1: SimPosition, p2: SimPosition, p3: SimPosition, f: Double): SimPosition {
            fun knot(a: SimPosition, b: SimPosition) = Math.sqrt(a.distanceTo(b)).coerceAtLeast(1e-4)
            val t1 = knot(p0, p1)
            val t2 = t1 + knot(p1, p2)
            val t3 = t2 + knot(p2, p3)
            val t = t1 + (t2 - t1) * f
            fun mix(a: SimPosition, b: SimPosition, ta: Double, tb: Double): SimPosition {
                val w = if (abs(tb - ta) < 1e-9) 0.0 else (t - ta) / (tb - ta)
                return SimPosition(a.xM + (b.xM - a.xM) * w, a.yM + (b.yM - a.yM) * w)
            }
            val a1 = mix(p0, p1, 0.0, t1)
            val a2 = mix(p1, p2, t1, t2)
            val a3 = mix(p2, p3, t2, t3)
            return mix(mix(a1, a2, 0.0, t2), mix(a2, a3, t1, t3), t1, t2)
        }
    }
}
