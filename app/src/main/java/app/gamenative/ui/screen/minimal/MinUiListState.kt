package app.gamenative.ui.screen.minimal

/**
 * Pure selection/paging state for a MinUI list. Up/down wraps at the ends (like MinUI);
 * page jumps clamp. Only one page is shown at a time, starting at [firstVisible].
 */
data class MinUiListState(
    val selected: Int = 0,
    val size: Int = 0,
    val pageSize: Int = 6,
) {
    init {
        require(pageSize > 0) { "pageSize must be positive" }
    }

    val isEmpty: Boolean get() = size <= 0

    /** First index of the page containing [selected]. */
    val firstVisible: Int get() = if (isEmpty) 0 else (selected / pageSize) * pageSize

    /** Indices of the visible page. */
    val visible: IntRange get() = if (isEmpty) IntRange.EMPTY else firstVisible until minOf(firstVisible + pageSize, size)

    fun moveBy(delta: Int): MinUiListState {
        if (isEmpty) return this
        return copy(selected = Math.floorMod(selected + delta, size))
    }

    fun pageBy(delta: Int): MinUiListState {
        if (isEmpty) return this
        return copy(selected = (selected + delta * pageSize).coerceIn(0, size - 1))
    }

    /** [moveBy] that steps over rows [skip] says can't be selected (section headings). */
    fun moveBy(delta: Int, skip: (Int) -> Boolean): MinUiListState {
        if (isEmpty) return this
        var next = this
        repeat(size) {
            next = next.moveBy(delta)
            if (!skip(next.selected)) return next
        }
        return this
    }

    /** [pageBy] that lands on the nearest row [skip] allows, looking in the paging direction first. */
    fun pageBy(delta: Int, skip: (Int) -> Boolean): MinUiListState =
        pageBy(delta).nearestSelectable(if (delta < 0) -1 else 1, skip) ?: this

    /** This state, or the closest selectable row to it ([preferred] direction wins ties); null if none. */
    fun nearestSelectable(preferred: Int = 1, skip: (Int) -> Boolean): MinUiListState? {
        if (isEmpty) return null
        if (!skip(selected)) return this
        for (step in 1 until size) {
            for (i in intArrayOf(selected + step * preferred, selected - step * preferred)) {
                if (i in 0 until size && !skip(i)) return copy(selected = i)
            }
        }
        return null
    }

    /** Adapt to a new item count / page size, keeping the selection in range. */
    fun resized(newSize: Int, newPageSize: Int = pageSize): MinUiListState =
        MinUiListState(
            selected = if (newSize <= 0) 0 else selected.coerceIn(0, newSize - 1),
            size = newSize,
            pageSize = newPageSize,
        )
}
