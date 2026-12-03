package cn.mirage.mobilehelper

/** Null entries represent gaps; the first, last and current pages are never dropped. */
@ConsistentCopyVisibility
internal data class PageWindow private constructor(val current: Int, val total: Int) {
    val localPageCount: Int
        get() = if (current <= EDGE_SIZE || total - current < EDGE_SIZE) minOf(EDGE_SIZE, total) else 1

    fun entries(localCount: Int = localPageCount): List<Int?> {
        val count = localCount.coerceIn(1, localPageCount)
        val first = when {
            current <= count -> 1
            total - current < count -> total - count + 1
            else -> (current - (count - 1) / 2).coerceIn(1, total - count + 1)
        }
        val last = first + count - 1
        return buildList {
            if (first > 1) {
                add(1)
                if (first > 2) add(null)
            }
            for (number in first..last) add(number)
            if (last < total - 1) add(null)
            if (last < total) add(total)
        }
    }

    companion object {
        private const val EDGE_SIZE = 3

        fun of(current: Int, total: Int): PageWindow {
            val validTotal = total.coerceAtLeast(1)
            return PageWindow(current.coerceIn(1, validTotal), validTotal)
        }
    }
}
