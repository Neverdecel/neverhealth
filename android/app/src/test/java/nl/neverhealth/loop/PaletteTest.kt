package nl.neverhealth.loop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

/** The contrast of the light palette (WCAG 2): text at least 4.5:1, marks of a graph at least 3:1. */
class PaletteTest {
    private fun contrast(front: Color, back: Color): Double {
        val a = front.compositeOver(back).luminance() + 0.05
        val b = back.luminance() + 0.05
        return if (a > b) a / b else b / a
    }

    /** All pairs of [p] with a name, and the lowest contrast that each pair needs. */
    private fun pairs(p: Palette): List<Triple<String, Double, Double>> {
        val out = mutableListOf<Triple<String, Double, Double>>()
        fun text(name: String, c: Color, back: Color) { out += Triple("text $name", contrast(c, back), 4.5) }
        fun mark(name: String, c: Color, back: Color) { out += Triple("mark $name", contrast(c, back), 3.0) }
        val scores = mapOf("sleep" to p.sleep, "ready" to p.ready, "load" to p.load, "energy" to p.energy, "amber" to p.amber)
        for ((where, back) in listOf("bg" to p.bg, "card" to p.card)) {
            for ((n, c) in scores + mapOf("ink" to p.ink, "ink2" to p.ink2, "label" to p.label)) text("$n on $where", c, back)
            // As text in Load, and as the back of the zone name during a training.
            (p.zones + p.rest).forEachIndexed { i, c -> text("zone ${if (i == 5) "rest" else "${i + 1}"} on $where", c, back) }
        }
        text("picked day", p.pickedInk, p.picked)
        text("name of the picked day", p.ink2, p.picked)
        text("chosen period", p.chosenInk, p.chosen)
        text("stop button", p.ink, p.track)
        text("second tap on stop, and the ride button", p.bg, p.load)
        text("button, chosen place of the Loop, and number of the step", p.bg, p.ink)
        text("button that repairs", p.bg, p.amber)
        text("step that is done", p.bg, p.ready)
        text("number of a later step, and a button that is off", p.ink2, p.track)
        text("title of the Polar Flow warning", p.amber, p.track)
        mark("progress of a read", p.ready, p.track)
        mark("battery and storage", p.ink2, p.track)
        // The last 5 minutes of a workout: the line in the color of a zone, on the tint of a zone.
        for ((i, c) in p.zones.withIndex()) for (tint in p.zones) mark("line of zone ${i + 1}", c, tint.copy(alpha = 0.09f).compositeOver(p.bg))
        // Behind the bars and the lines is the fill of the normal range.
        val band = p.ink.copy(alpha = 0.06f).compositeOver(p.card)
        for ((n, c) in scores + ("label" to p.label)) if (n != "amber") mark("bar of an earlier day, $n", c.copy(alpha = Dk.PAST), band)
        for ((n, c) in listOf("wake" to p.stageWake, "rem" to p.stageRem, "light" to p.stageLight, "deep" to p.stageDeep)) mark("stage $n", c, p.card)
        mark("stress on the curve", p.amberMark, p.energy.copy(alpha = 0.12f).compositeOver(p.card))
        mark("ring of the workout button", p.load.copy(alpha = Dk.PAST), p.bg)
        mark("day without a value", p.empty, p.card)
        mark("normal range", p.ink.copy(alpha = Dk.RANGE), p.card)
        (p.zones + p.rest).forEachIndexed { i, c -> mark("other zone ${if (i == 5) "rest" else "${i + 1}"}", c.copy(alpha = Dk.IDLE), p.bg) }
        return out
    }

    @Test
    fun lightPaletteIsReadable() {
        val all = pairs(LightPalette)
        println(all.joinToString("\n") { (n, c, min) -> "  %.2f (needs %.1f) %s".format(c, min, n) })
        val low = all.filter { it.second < it.third }
        assertTrue(low.joinToString { "${it.first} %.2f".format(it.second) }, low.isEmpty())
    }
}
