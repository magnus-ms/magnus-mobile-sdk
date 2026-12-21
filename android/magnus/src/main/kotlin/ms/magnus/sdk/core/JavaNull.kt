package ms.magnus.sdk.core

/**
 * Nulls from Java (or from a Kotlin platform type) where Kotlin declares a non-null value. The module is compiled
 * with `-Xno-param-assertions`, so such a null gets past the public signatures without an error; these reads give it
 * a defined meaning before anything uses the value (the Kotlin standard library still checks its own parameters).
 *
 * Not inline on purpose: the parameters are nullable, so the compiler keeps the null check even for a value it
 * believes non-null.
 */
internal object JavaNull {
    /** A null string is "". */
    fun string(value: String?): String = value ?: ""

    /** A null list is an empty one. */
    fun <T> list(value: List<T>?): List<T> = value ?: emptyList()

    /** Whether a value declared non-null is null. */
    fun isNull(value: Any?): Boolean = value == null
}
