package ms.magnus.sdk.support

import ms.magnus.sdk.mutator.RandomSource
import org.junit.Assert.fail

/**
 * Hands out a fixed sequence of numbers, like the vector generator's stubbed `Math.random`.
 * Running out is a test failure (TS would have consumed fewer numbers); it then returns 0.999999.
 */
internal class SequenceRandom(private val values: List<Double>, private val label: String = "") : RandomSource {
    var consumed = 0
        private set

    override fun next(): Double {
        val i = consumed
        consumed += 1
        if (i >= values.size) {
            fail("$label: random sequence of ${values.size} exhausted")
        }
        return values[i]
    }
}
