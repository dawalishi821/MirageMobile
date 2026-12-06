package cn.mirage.mobilehelper

/** The optional first "all" choice is exclusive with all specific choices. */
internal object ChoiceSelection {
    fun normalize(indices: Iterable<Int>, size: Int, hasAllChoice: Boolean): Set<Int> {
        val valid = indices.filterTo(linkedSetOf()) { it in 0 until size }
        return if (hasAllChoice && size > 0 && (0 in valid || valid.isEmpty())) setOf(0) else valid
    }

    fun toggle(
        selected: Set<Int>,
        index: Int,
        checked: Boolean,
        hasAllChoice: Boolean,
        size: Int = Int.MAX_VALUE,
    ): Set<Int> {
        val next = when {
            !checked -> selected - index
            hasAllChoice && index == 0 -> setOf(0)
            hasAllChoice -> selected - 0 + index
            else -> selected + index
        }
        return if (hasAllChoice && size > 0 && next.isEmpty()) setOf(0) else next
    }
}
