package ms.magnus.sdk.mutator

/**
 * Source of the numbers TS takes from `Math.random()`: uniform in [0, 1).
 * The Mutator port consumes them in exactly the order TS does (see [Experiments.activate]).
 */
internal interface RandomSource {
    fun next(): Double
}

internal class SystemRandom : RandomSource {
    private val random = java.util.Random()

    override fun next(): Double = random.nextDouble()
}
