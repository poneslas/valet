package app.valet.assistant.ui

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * Слежение ленты за своим концом — как в OpenCode Mobile (anomalyco/opencode-mobile,
 * TranscriptListScroller, MIT): список перевёрнут ([androidx.compose.foundation.lazy.LazyColumn]
 * с `reverseLayout`), индекс 0 — самая новая строка, «конец» — начало списка.
 *
 * Пока человек следит (стоит на конце), новые строки прижимаются к низу запросом к следующей раскладке —
 * мгновенно и без мьютекса прокрутки, жест не перебивается. Стримящийся ответ растёт вверх от
 * закреплённого низа сам, без прокруток. Ушёл пальцем к старому — читает: его экран держится на месте,
 * что бы ни прибыло ниже (якорь — верхняя видимая строка; после раскладки, до отрисовки кадра, она
 * возвращается туда, где была, а во время жеста — правкой `dispatchRawDelta`, мьютекс не трогается).
 * Вернулся к концу — снова следит. Своя реплика возвращает к концу даже читающего.
 *
 * Ответ, пришедший одним куском выше экрана, показывает своё начало, а не хвост: слежение
 * выключается до тех пор, пока читатель не дойдёт до конца.
 */
internal class FeedScroller(val state: LazyListState, private val scope: CoroutineScope) {
    /** Читатель ушёл от конца и ещё не вернулся. */
    private var detached by mutableStateOf(false)

    /** Ответы, только что прибывшие строками: строка выше экрана разворачивается своим началом. */
    val arriving = HashSet<Long>()

    /** Ключи строк списка от конца к началу — вернуть якорь, если большая вставка увела его за экран. */
    var keys: () -> List<Any> = { emptyList() }

    val atEnd: Boolean get() = !state.canScrollBackward

    val following: Boolean get() = atEnd && !detached

    /** Своя реплика ушла: к концу — мгновенно, даже если читали выше. */
    fun send() {
        detached = false
        if (!atEnd) scope.launch { state.scrollToItem(0) }
    }

    /** Прокрутка остановилась (палец, бросок, наш же скролл): на конце — снова следим. */
    fun scrollStopped() {
        if (atEnd) detached = false
    }

    private var anchorKey: Any? = null
    private var anchorVisualTop = 0
    private val previousOffsets = HashMap<Any, Int>()
    private val previousHeights = HashMap<Any, Int>()
    private var previousViewportHeight = 0
    private var previousBeforePadding = 0
    private var correcting = false

    /**
     * После раскладки списка и до отрисовки кадра ([androidx.compose.ui.layout.onGloballyPositioned]).
     * Читающему возвращает якорь на место; следящему разворачивает пришедший одним куском ответ
     * его началом. Когда видимые строки не двигались, ничего не делает.
     */
    fun onListPositioned() {
        val info = state.layoutInfo
        val visible = info.visibleItemsInfo
        val viewportHeight = info.viewportSize.height
        if (visible.isEmpty() || viewportHeight <= 0) {
            anchorKey = null; previousOffsets.clear(); previousHeights.clear(); previousViewportHeight = 0; previousBeforePadding = 0
            arriving.clear()
            return
        }
        if (arriving.isNotEmpty()) {
            val newest = visible.minByOrNull { it.index }
            if (following && newest != null && arriving.remove(newest.key) && newest.size > visibleHeight(info)) {
                detached = true
                applyScrollToItemPreDraw(0, newest.size - visibleHeight(info))
                return
            }
            if (!following) arriving.clear()
        }
        val viewportSame = viewportHeight == previousViewportHeight && info.beforeContentPadding == previousBeforePadding
        if (!following && !correcting && viewportSame) {
            if (!state.isScrollInProgress) {
                val savedKey = anchorKey
                if (savedKey != null) {
                    val currentAnchor = visible.firstOrNull { it.key == savedKey }
                    if (currentAnchor != null) {
                        val moved = visualTop(info, currentAnchor) - anchorVisualTop
                        if (moved != 0) { scrollByPreDraw(info, visible, -moved); return }
                    } else {
                        // Большая вставка увела якорь за верх одним кадром — вернуть его на место.
                        val index = keys().indexOf(savedKey)
                        if (index >= 0) {
                            val fromBottom = viewportHeight - info.beforeContentPadding - anchorVisualTop
                            val last = index + 1 >= info.totalItemsCount
                            applyScrollToItemPreDraw(if (last) index else index + 1, if (last) 0 else -fromBottom)
                            return
                        }
                    }
                }
            } else {
                // Во время жеста или броска сама прокрутка читателя двигает якорь: сравниваем расстояние от якоря
                // до самой нижней ещё видимой строки — путь пальца сокращается, остаётся только рост содержания ниже якоря.
                val anchor = anchorKey?.let { key -> visible.firstOrNull { it.key == key && key in previousOffsets && key in previousHeights } }
                    ?: pickAnchor(info)?.takeIf { it.key in previousOffsets && it.key in previousHeights }
                val deltaHeight = if (anchor != null) {
                    val refBottom = visible.firstOrNull { it.index <= anchor.index && it.key in previousOffsets }
                    if (refBottom != null) {
                        val oldSpan = (previousOffsets[anchor.key]!! + previousHeights[anchor.key]!!) - previousOffsets[refBottom.key]!!
                        val newSpan = (anchor.offset + anchor.size) - refBottom.offset
                        newSpan - oldSpan
                    } else visibleHeightDelta(visible, anchor.index)
                } else pickAnchor(info)?.let { visibleHeightDelta(visible, it.index) } ?: 0
                if (deltaHeight != 0) {
                    recordViewportAndMetrics(info)
                    correcting = true
                    try { state.dispatchRawDelta(deltaHeight.toFloat()) } finally { correcting = false }
                    recordAnchor(state.layoutInfo)
                    return
                }
            }
        }
        recordAnchor(info)
    }

    private fun visibleHeight(info: LazyListLayoutInfo) = info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding

    private fun visibleHeightDelta(visible: List<LazyListItemInfo>, maxIndex: Int): Int {
        var delta = 0
        for (item in visible) if (item.index <= maxIndex) previousHeights[item.key]?.let { if (it != item.size) delta += item.size - it }
        return delta
    }

    /** Сместиться на [by] от текущего места до отрисовки: индекс и смещение первой видимой строки. */
    private fun scrollByPreDraw(info: LazyListLayoutInfo, visible: List<LazyListItemInfo>, by: Int) {
        var targetIndex = state.firstVisibleItemIndex
        var targetOffset = state.firstVisibleItemScrollOffset + by
        if (by > 0) {
            for (item in visible) {
                if (item.index < targetIndex) continue
                if (item.index != targetIndex) break
                if (targetOffset < item.size || targetIndex + 1 >= info.totalItemsCount) break
                targetOffset -= item.size
                targetIndex += 1
            }
        } else if (targetIndex == 0) targetOffset = targetOffset.coerceAtLeast(0)
        if (targetIndex == state.firstVisibleItemIndex && targetOffset == state.firstVisibleItemScrollOffset) { recordAnchor(info); return }
        applyScrollToItemPreDraw(targetIndex, targetOffset)
    }

    /** Пересобрать раскладку синхронно, до отрисовки этого кадра. */
    private fun applyScrollToItemPreDraw(index: Int, offset: Int) {
        recordViewportAndMetrics(state.layoutInfo)
        correcting = true
        try { scope.launch(start = CoroutineStart.UNDISPATCHED) { state.scrollToItem(index, offset) } } finally { correcting = false }
        recordAnchor(state.layoutInfo)
    }

    private fun recordViewportAndMetrics(info: LazyListLayoutInfo) {
        previousViewportHeight = info.viewportSize.height
        previousBeforePadding = info.beforeContentPadding
        previousOffsets.clear(); previousHeights.clear()
        for (item in info.visibleItemsInfo) { previousOffsets[item.key] = item.offset; previousHeights[item.key] = item.size }
    }

    private fun recordAnchor(info: LazyListLayoutInfo) {
        recordViewportAndMetrics(info)
        val anchor = pickAnchor(info)
        anchorKey = anchor?.key
        anchorVisualTop = anchor?.let { visualTop(info, it) } ?: 0
    }

    /**
     * Верхняя видимая строка, чей верх начинается на экране; если одну высокую строку видно целиком по высоте окна — она сама.
     * Строку, только начавшуюся над краем, якорем не берём: иначе рост строки снизу поднимет её вверх из-под глаз.
     */
    private fun pickAnchor(info: LazyListLayoutInfo): LazyListItemInfo? {
        val visibleTop = info.afterContentPadding
        val visibleBottom = info.viewportSize.height - info.beforeContentPadding
        val rows = info.visibleItemsInfo.filter { visualTop(info, it) + it.size > visibleTop }
        return rows.filter { visualTop(info, it) in visibleTop until visibleBottom }.minByOrNull { visualTop(info, it) } ?: rows.minByOrNull { visualTop(info, it) }
    }

    private fun visualTop(info: LazyListLayoutInfo, item: LazyListItemInfo) = info.viewportSize.height - info.beforeContentPadding - item.offset - item.size

    /** Палец к старому — читает; вернулся к концу — следит. Наш запрос раскладки источником UserInput не является. */
    val nestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && available.y > 0f) detached = true
            return Offset.Zero
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if ((consumed.y < 0f || available.y < 0f) && atEnd) detached = false
            return Offset.Zero
        }
    }
}
