package ms.magnus.sdk

/** One experiment variant applied to the config. */
public class AppliedExperiment internal constructor(public val experimentId: Long, public val variantId: Long) {
    override fun equals(other: Any?): Boolean =
        other is AppliedExperiment && other.experimentId == experimentId && other.variantId == variantId

    override fun hashCode(): Int = 31 * experimentId.hashCode() + variantId.hashCode()

    override fun toString(): String = "AppliedExperiment(experimentId=$experimentId, variantId=$variantId)"
}
