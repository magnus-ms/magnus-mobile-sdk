package ms.magnus.sdk.mutator

import ms.magnus.sdk.AppliedExperiment

/**
 * As `appliedExperiments` in the Magnus Web SDK: a saved variant counts only for an experiment present in the
 * config, running or collecting, whose variants include it. Ascending experiment-id order, as JS lists integer keys.
 */
internal fun appliedExperiments(cache: FetchConfigResponse, all: Map<Long, SavedVariant>): List<AppliedExperiment> {
    val out = ArrayList<AppliedExperiment>()
    for (id in all.keys.sorted()) {
        val v = (all[id] as? SavedVariant.Variant)?.id ?: continue
        val exp = cache.experiments.firstOrNull { it.id == id } ?: continue
        if (exp.status != "running" && exp.status != "collecting") continue
        if (exp.variants.none { it.id == v }) continue
        out.add(AppliedExperiment(id, v))
    }
    return out
}
