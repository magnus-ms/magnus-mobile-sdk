package ms.magnus.sdk

import ms.magnus.sdk.core.JavaNull
import java.util.Collections
import java.util.Objects

/**
 * Where a config came from and which experiments it applied. An immutable value: it keeps its own read-only copy of
 * [experiments], and two metas with the same source and experiments are equal. Apps receive
 * it from `Magnus.config`; they do not build one.
 */
public class ConfigMeta internal constructor(public val source: Source, experiments: List<AppliedExperiment>) {
    public enum class Source { NETWORK, CACHE, DEFAULTS }

    public val experiments: List<AppliedExperiment> = Collections.unmodifiableList(ArrayList(JavaNull.list(experiments)))

    override fun equals(other: Any?): Boolean =
        other is ConfigMeta && other.source == source && other.experiments == experiments

    override fun hashCode(): Int = 31 * Objects.hashCode(source) + experiments.hashCode()

    override fun toString(): String = "ConfigMeta(source=$source, experiments=$experiments)"
}
