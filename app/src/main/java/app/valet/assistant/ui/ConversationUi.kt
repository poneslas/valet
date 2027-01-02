package app.valet.assistant.ui

import androidx.compose.runtime.DisposableEffect
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.lazy.itemsIndexed
import android.content.pm.PackageManager
import app.valet.assistant.actions.DndTimer
import androidx.compose.runtime.collectAsState
import app.valet.assistant.core.BrainDesc
import app.valet.assistant.core.Brains
import app.valet.assistant.App
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.scrollBy
import kotlinx.coroutines.launch
import androidx.compose.runtime.snapshotFlow
import app.valet.assistant.R
import app.valet.assistant.actions.Launch
import app.valet.assistant.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.em
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import app.valet.assistant.core.Conversation
import app.valet.assistant.core.FeedItem
import app.valet.assistant.core.FeedItem.StepKind
import app.valet.assistant.core.Mode
import app.valet.assistant.core.Modes
import app.valet.assistant.app.SideKey
import app.valet.assistant.media.Attachments
import app.valet.assistant.actions.Phone
import app.valet.assistant.trp
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.drop
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import java.io.File
import kotlin.math.abs

/** Лента разговора: промежутки 10, поля 6/14/12, текст 14.5. Перевёрнута: новая строка снизу, конец — начало списка ([FeedScroller]). */
@Composable
fun Feed(
    state: Conversation.State, onAct: (FeedItem.Act, Boolean) -> Unit, onCard: (FeedItem.Card, String) -> Unit, onCancelAttach: (Long) -> Unit = {},
    modifier: Modifier = Modifier, inSheet: Boolean = true, onChip: ((String) -> Unit)? = null,
    /** Чистый лист после 30 минут без дела: в листе — лента с этого места; в приложении — черта «Новый разговор · из листа». */
    from: Int = 0,
    /** Общая лента окна: реплики всех агентов по порядку. Тогда [from] не нужен, а [marks] подписывает места, где агент сменился. */
    all: List<FeedItem>? = null,
    marks: Map<Long, String> = emptyMap(),
    /** Агента только что выбрали, сказать ему ещё ничего не успели: в конце ленты его имя и что он умеет. */
    tail: Mode? = null, tailAbout: Boolean = true,
    /** Первые [oldCount] реплик общей ленты остались от прошлого разговора: они бледные, под ними черта с «Удалить». */
    oldCount: Int = 0, onDropOld: () -> Unit = {},
) {
    val feed = all ?: state.feed
    val count = feed.size + if (tail != null) 1 else 0
    // Общая лента одна на всех агентов; своя у каждого режима: при переключении сразу в конец, без анимации.
    val raw = all ?: if (inSheet) state.feed.drop(from) else state.feed
    // Пересказ письма живёт внутри самого письма: ответ агента сразу после письма показываем в нём, а не отдельной репликой.
    // Письмо, открытое нажатием в списке, раскрывается прямо в своей строке списка: в ленте его, пересказа и строки хода нет.
    val briefs = HashMap<Long, FeedItem.Ai>()
    val busy = HashSet<Long>()
    val lists = raw.filterIsInstance<FeedItem.MailList>().map { it.id }.toSet()
    val inside = HashSet<Long>()
    // Пару «письмо и его пересказ» ищем в ленте своего агента: в общей ленте окна между ними может встать реплика другого агента.
    (if (all != null) state.saved.feeds.values else listOf(raw)).forEach { f -> f.forEachIndexed { i, it -> if (it is FeedItem.Mail && it.state == "in") {
        val inRow = it.listId in lists
        if (inRow) inside += it.id
        var j = i + 1
        while (j < f.size && f[j] is FeedItem.Steps) { if ((f[j] as FeedItem.Steps).running) busy += it.id; if (inRow) inside += f[j].id; j++ }
        (f.getOrNull(j) as? FeedItem.Ai)?.let { ai -> briefs[it.id] = ai; inside += ai.id }
    } } }
    val rowMails = raw.filterIsInstance<FeedItem.Mail>().filter { it.id in inside }
    val shown = raw.filter { it.id !in inside }
    // Список перевёрнут: индекс 0 — самая новая строка, конец ленты — начало списка. Слежение за концом и удержание читающего
    // на месте — [FeedScroller], как в OpenCode Mobile.
    val list = remember(if (all != null) Unit else state.mode) { LazyListState() }
    val scope = rememberCoroutineScope()
    val scroller = remember(list) { FeedScroller(list, scope) }
    val rows = shown.asReversed()
    scroller.keys = { rows.map { it.id } }
    // Новые строки: следящему — прижать к концу запросом к следующей раскладке (мгновенно, жест не перебивает);
    // пришедший ответ запоминаем — выше экрана он развернётся своим началом, а не хвостом.
    val seenKeys = remember(list) { HashSet<Long>() }
    val firstBuild = seenKeys.isEmpty()
    val fresh = ArrayList<FeedItem>()
    for (r in rows) if (seenKeys.add(r.id)) { fresh += r; if (r is FeedItem.Ai) scroller.arriving += r.id }
    // Своя реплика — среди новых строк (за ней сразу встаёт строка хода, поэтому не «последняя строка»): возвращает к концу даже читающего.
    val sent = !firstBuild && fresh.any { it is FeedItem.Me }
    if (!firstBuild && fresh.isNotEmpty() && scroller.following) list.requestScrollToItem(0)
    if (sent) scroller.send()
    LaunchedEffect(list) { snapshotFlow { list.isScrollInProgress }.filter { !it }.drop(1).collect { scroller.scrollStopped() } }
    val pad = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 12.dp)
    // «Удалить» у прошлого разговора: сначала он тает, потом убирается из ленты, и окно плавно сжимается.
    var dropping by remember { mutableStateOf(false) }
    val oldAlpha by animateFloatAsState(if (dropping) 0f else .45f, tween(220), label = "old")
    LaunchedEffect(dropping) { if (dropping) { delay(230); onDropOld(); dropping = false } }
    // Нажали «Удалить» и тут же закрыли окно: удаление всё равно доводим до конца.
    val dropNow by rememberUpdatedState(onDropOld)
    DisposableEffect(Unit) { onDispose { if (dropping) dropNow() } }
    if (count == 0) return
    CompositionLocalProvider(LocalTextStyle provides BaseText.copy(fontSize = 14.5.sp)) {
        LazyColumn(modifier.nestedScroll(scroller.nestedScrollConnection).onGloballyPositioned { scroller.onListPositioned() },
            state = list, reverseLayout = true, contentPadding = pad, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val oldCount = oldCount - raw.take(oldCount).count { it.id in inside }
            val sep = if (!inSheet && from in 1 until state.feed.size) state.feed[from].id else null
            if (tail != null) item(key = "agent-" + tail.id) { AgentMark(tail.title, if (tailAbout) tail.hint.ifBlank { tail.placeholder } else null) }
            itemsIndexed(rows, key = { _, it -> it.id }) { i, item ->
              val at = shown.size - 1 - i   // место строки от начала разговора
              // Стёртые реплики тают, остальные плавно съезжаются: лента не дёргается. Съезжание — только при удалении: когда строка
              // растёт или появляется новая (конец списка закреплён), анимация placements отстаёт на кадр и строка выше наезжает на неё.
              Column(Modifier.fillMaxWidth().animateItem(fadeInSpec = null, placementSpec = if (dropping) tween(320) else null, fadeOutSpec = tween(220))) {
               Column(Modifier.fillMaxWidth().alpha(if (at < oldCount) oldAlpha else 1f)) {
                if (item.id == sep) Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).height(1.dp).background(Ink.line))
                    Text(tr(R.string.feed_new_conv), fontSize = 12.sp, color = Ink.faint, modifier = Modifier.padding(horizontal = 10.dp))
                    Box(Modifier.weight(1f).height(1.dp).background(Ink.line))
                }
                marks[item.id]?.let { AgentMark(it, null) }
                when (item) {
                    is FeedItem.Me -> MeItem(item, onCancelAttach)
                    is FeedItem.Ai -> AiItem(item)
                    is FeedItem.Act -> ActItem(item, onAct)
                    is FeedItem.Steps -> StepsItem(item, live = item.id in state.liveSteps, unfold = state.settings.stepsRow)
                    is FeedItem.Card -> CardItem(item, onCard)
                    is FeedItem.Files -> {
                        // Снимки одного ответа листаются вместе: несколько камер подряд, это один просмотр.
                        val start = shown.subList(0, at).indexOfLast { it is FeedItem.Me } + 1
                        val end = shown.drop(at).indexOfFirst { it is FeedItem.Me }.let { if (it < 0) shown.size else at + it }
                        FilesItem(item, shown.subList(start, end).filterIsInstance<FeedItem.Files>())
                    }
                    is FeedItem.MailList -> MailListItem(item, rowMails.filter { it.listId == item.id }.associateBy { it.uid }, briefs, busy, state.settings.name)
                    is FeedItem.Mail -> MailItem(item, briefs[item.id]?.text.orEmpty(), state.settings.name)
                    is FeedItem.Err -> Text(item.text, color = Ink.errText, fontSize = 13.5.sp,
                        modifier = Modifier.fillMaxWidth().padding(start = 16.dp))
                }
               }
                if (at == oldCount - 1) OldLine(if (dropping) 0f else 1f) { dropping = true }
              }
            }
        }
    }
}

/** Черта под прошлым разговором. «Удалить» стирает его сразу, без вопроса. */
@Composable
private fun OldLine(show: Float, onDrop: () -> Unit) {
    val a by animateFloatAsState(show, tween(220), label = "line")
    Row(Modifier.fillMaxWidth().padding(top = 12.dp).alpha(a), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(1.dp).background(Ink.line))
        Text(tr(R.string.sheet_prev), fontSize = 12.sp, color = Ink.faint, modifier = Modifier.padding(start = 10.dp))
        Text(tr(R.string.sheet_prev_del), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Ink.danger,
            modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onDrop).padding(horizontal = 10.dp, vertical = 6.dp))
        Box(Modifier.weight(1f).height(1.dp).background(Ink.line))
    }
}

/** Отметка в ленте: с этого места отвечает другой агент. С [about]: агента только что выбрали, под именем пара слов, что он умеет. */
@Composable
private fun AgentMark(title: String, about: String?) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = if (about != null) 4.dp else 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Ink.accent)
            Box(Modifier.padding(start = 10.dp).weight(1f).height(1.dp).background(Ink.line))
        }
        if (about != null) Text(about, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium, color = Ink.ink, modifier = Modifier.padding(top = 8.dp))
    }
}

/** .me — пузырь справа; .meimg — миниатюры 170×128, под ними статус и «✕», пока не ушло. */
@Composable
private fun MeItem(item: FeedItem.Me, onCancel: (Long) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        val maxW = maxWidth * 0.84f
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (item.images.isNotEmpty()) {
                Box {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val n = item.images.size
                        val ctx = LocalContext.current
                        item.images.take(4).forEachIndexed { i, path ->
                            // Нажали: снимок на весь экран, остальные из этой реплики листаются, в том числе те, что не поместились в ряд.
                            Box(Modifier.size(if (n > 1) 80.dp else 170.dp, if (n > 1) 106.dp else 128.dp).clip(RoundedCornerShape(14.dp))
                                .clickable(onClickLabel = tr(R.string.feed_open)) { Launch.view(ctx, item.images, i) }, contentAlignment = Alignment.Center) {
                                Thumb(path, 400, Modifier.fillMaxSize())
                                if (i == 3 && n > 4) Box(Modifier.fillMaxSize().background(Color(0x8C000000)), contentAlignment = Alignment.Center) {
                                    Text("+${n - 4}", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                    if (item.status != null) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(28.dp).clip(CircleShape).background(Color(0x8C000000))
                        .clickable { onCancel(item.id) }, contentAlignment = Alignment.Center) {
                        Icon(painterResource(Ic.x), tr(R.string.feed_cancel_upload), Modifier.size(16.dp), tint = Color.White)
                    }
                }
                if (item.status != null) {
                    Text(item.status, fontSize = 11.5.sp, color = Ink.soft)
                    if (item.text.isEmpty()) Text(tr(R.string.feed_add_question), fontSize = 11.5.sp, color = Ink.faint)
                }
            }
            if (item.geo != null) PlaceCard(item)
            if (item.text.isNotEmpty()) Column(
                Modifier.widthIn(max = maxW).clip(RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp)).background(Ink.me).padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                // Подписи «голос / клавиатура» под репликой нет: лишнее.
                Text(item.text, color = Ink.ink)
            }
        }
    }
}

/** Присланная геопозиция: карточка с булавкой на условной карте, под ней адрес. Нажал, и место открывается в картах телефона. */
@Composable
private fun PlaceCard(item: FeedItem.Me) {
    val ctx = LocalContext.current
    val point = item.geo.orEmpty().substringBefore('|').split(',').mapNotNull { it.toDoubleOrNull() }.takeIf { it.size == 2 }
    Column(Modifier.width(232.dp).clip(RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp)).background(Ink.me)
        .let { m -> if (point != null) m.clickable(onClickLabel = tr(R.string.feed_open_map)) { app.valet.assistant.actions.Phone.openMap(ctx, point[0], point[1], item.place.orEmpty()) } else m }.padding(4.dp)) {
        PlaceArt(Modifier.fillMaxWidth().height(104.dp))
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text(item.place ?: item.status ?: tr(R.string.cmp_location), fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, color = Ink.ink, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(tr(R.string.cmp_location), fontSize = 12.sp, color = Ink.soft)
        }
    }
}

/** Условная карта с булавкой посередине: настоящей карты в приложении нет, это только знак «место». */
@Composable
fun PlaceArt(modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(14.dp)).background(Color(0xFFEAF0F7)).drawBehind {
        val w = size.width; val h = size.height
        drawCircle(Color(0xFFD6ECD9), radius = h * .62f, center = Offset(w * .10f, h * .05f))
        drawCircle(Color(0xFFCFE3FB), radius = h * .66f, center = Offset(w * .97f, h * 1.1f))
        val road = Color.White
        drawLine(road, Offset(-20f, h * .74f), Offset(w + 20f, h * .36f), 9.dp.toPx())
        drawLine(road, Offset(w * .28f, -20f), Offset(w * .44f, h + 20f), 7.dp.toPx())
        drawLine(road, Offset(w * .64f, -20f), Offset(w * .80f, h + 20f), 5.dp.toPx())
        drawLine(road, Offset(-20f, h * .22f), Offset(w * .62f, h * .04f), 5.dp.toPx())
        drawOval(Color(0x33000000), topLeft = Offset(w / 2 - 7.dp.toPx(), h / 2 - 2.5.dp.toPx()), size = androidx.compose.ui.geometry.Size(14.dp.toPx(), 5.dp.toPx()))
    }, contentAlignment = Alignment.Center) {
        Icon(painterResource(Ic.pin), null, Modifier.size(38.dp).offset(y = (-16).dp), tint = Ink.danger)
    }
}

/** .ai — точка 7 слева (синяя — мозг), текст с простой разметкой (жирный, заголовки, списки, код). Текст выделяется
 *  долгим нажатием — системное меню «Копировать / Поделиться», как в любом поле Android (лист и приложение). */
@Composable
private fun AiItem(item: FeedItem.Ai) {
    // Точка — по середине первой буквы первой строки ответа (Markdown.onFirstLine): при любом шрифте телефона и масштабе текста.
    var dotY by remember(item.id) { mutableStateOf<Float?>(null) }
    val d = LocalDensity.current
    Box(Modifier.fillMaxWidth().padding(start = 16.dp)) {
        dotY?.let { y -> Box(Modifier.offset(x = (-15).dp, y = with(d) { (y - 3.5.dp.toPx()).toDp() }).size(7.dp).clip(CircleShape).background(Ink.local)) }
        SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { Markdown(item.text) { y -> dotY = y } } }
    }
}

/**
 * .act — итог действия на телефоне: значок на янтарном с отметкой (✓ сделано, × не вышло), заголовок с глаголом,
 * пояснение и срок («прозвенит через …», у таймера — живой отсчёт), справа «Отменить» и «Открыть …».
 */
/** Значок карточки — монохромный, как в настройках; незнакомый — как пришёл. */
private fun actIcon(e: String): Int? = when (e) {
    "⏰" -> Ic.alarm; "⏱" -> Ic.timer; "📅" -> Ic.cal; "🔦" -> Ic.torch; "🔊" -> Ic.vol; "🌙" -> Ic.dnd; "🎵" -> Ic.music
    "📍" -> Ic.pin; "📝" -> Ic.note; "📱" -> Ic.apps; "⚙️" -> Ic.gear; "📞" -> Ic.phone; "💬" -> Ic.msg; "🔒" -> Ic.lock; "🖼" -> Ic.image; "🔔" -> Ic.bell; "🧭" -> Ic.pin; "📖" -> Ic.book; "📋" -> Ic.paste
    "🎥" -> R.drawable.ic_faceter; "immich" -> R.drawable.ic_immich; "gmail" -> R.drawable.ic_gmail
    else -> null
}

/**
 * Карточка действия — маленький плагин: значок, итог, подробность и одна кнопка-значок справа —
 * открыть (будильники, таймеры, событие, карта), стоп (зазвонивший таймер), переключатель (фонарик, «Не беспокоить» — живое
 * состояние). Отмена, если она есть, — долгим нажатием на карточку («Отменить»), второй кнопкой не занимаем. Ошибка — красный
 * значок и текстовая кнопка, что сделать («Разрешить»).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ActItem(item: FeedItem.Act, onAct: (FeedItem.Act, Boolean) -> Unit) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    if (item.at != null && item.state != "undone") LaunchedEffect(item.id, item.at) {
        // Отзвенело давно: карточка больше не меняется, тикать незачем.
        while (now < item.at + 20 * 60_000L) { now = System.currentTimeMillis(); delay(if (item.countdown) 1000 else 30_000) }
    }
    val onPhone = app.valet.assistant.trBoth(R.string.conv_on_phone)
    val sub = buildString {
        append(item.subtitle.split(" · ").filter { it !in onPhone }.joinToString(" · "))   // «на телефоне» — и так понятно
        item.at?.takeIf { item.state != "undone" }?.let { at ->
            val left = at - now
            if (isNotEmpty()) append(" · ")
            append(when {
                item.countdown && left > 0 -> tr(R.string.feed_left) + (left / 1000).let { if (it >= 3600) "%d:%02d:%02d".format(it / 3600, it / 60 % 60, it % 60) else "%d:%02d".format(it / 60, it % 60) }
                item.countdown -> tr(R.string.feed_rang)
                left > 0 -> tr(R.string.feed_rings_in) + Phone.inText(left)
                else -> tr(R.string.feed_rang)
            })
        }
    }
    // Карточка просит доступ: это не ошибка, красным её не красим. Выдали доступ, вместо кнопки зелёный огонёк и «Разрешение получено».
    val ctx = LocalContext.current
    val asks = item.action?.let { it.startsWith("perm:") || it == "dndaccess" || it == "exactalarm" } == true
    fun grantedNow() = when {
        !asks -> false
        item.action == "dndaccess" -> Phone.dndGranted(ctx)
        item.action == "exactalarm" -> DndTimer.exact(ctx)
        else -> item.action!!.removePrefix("perm:").split(",").all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
    var granted by remember(item.id) { mutableStateOf(grantedNow()) }
    if (asks && !granted) LaunchedEffect(item.id) { while (!granted) { delay(700); granted = grantedNow() } }
    val fail = item.state == "fail" && !asks
    val live = item.state != "undone"
    val toggle = live && !fail && (item.icon == "🔦" || item.icon == "🌙")
    val on = item.title in app.valet.assistant.trBoth(R.string.conv_torch_on) || item.title in app.valet.assistant.trBoth(R.string.act_dnd_on)
    val rang = item.countdown && item.at != null && now >= item.at && now - item.at < 15 * 60_000
    var menu by remember { mutableStateOf(false) }
    // Карточка «Читать перевод»: кнопка с надписью, а не значок, и нажимается вся строка. Значок «открыть» тут не находили.
    val reads = item.action?.startsWith("read:") == true && live
    // Спокойная строка без плашки: значок, надпись и, если есть что открыть, кнопка справа.
    Row(Modifier.fillMaxWidth().alpha(if (item.state == "undone") .55f else 1f)
        .combinedClickable(interactionSource = null, indication = null, onClick = { if (reads) onAct(item, false) }, onLongClick = { if (item.undo != null && live && !toggle) menu = true })
        .padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        // Найденные снимки лежат стопкой: верхний ровно, два под ним чуть повёрнуты.
        if (item.thumbs.isNotEmpty()) Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
            val turn = listOf(0f, -10f, 10f)
            item.thumbs.take(3).withIndex().reversed().forEach { (i, path) ->
                Box(Modifier.size(28.dp).graphicsLayer { rotationZ = turn[i] }.clip(RoundedCornerShape(7.dp)).background(Ink.surf).padding(1.5.dp)) {
                    Thumb(path, 160, Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)))
                }
            }
        }
        else Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            val ic = actIcon(item.icon)
            if (ic != null) Icon(painterResource(ic), null, Modifier.size(18.dp), tint = if (fail) Ink.danger else Ink.soft)
            else Text(item.icon, fontSize = 15.sp)
        }
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(if (granted) tr(R.string.act_granted) else item.title, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 1.35.em,
                color = if (fail) Ink.danger else Ink.ink)
            val line = if (granted) tr(R.string.act_granted_sub) else sub
            if (line.isNotBlank()) Text(line, fontSize = 11.5.sp, color = Ink.soft, lineHeight = 1.35.em)
        }
        @Composable fun roundBtn(icon: Int, label: String, onClick: () -> Unit) =
            Box(Modifier.padding(start = 8.dp).size(36.dp).clip(CircleShape).clickable(onClickLabel = label, onClick = onClick), contentAlignment = Alignment.Center) {
                Icon(painterResource(icon), label, Modifier.size(18.dp), tint = Ink.accent)
            }
        when {
            toggle -> Box(Modifier.padding(start = 8.dp).clickable(onClickLabel = item.title) { onAct(item.copy(action = "toggle"), false) }) { Sw(on) }
            rang -> roundBtn(Ic.stop, tr(R.string.act_timer_stop)) { onAct(item.copy(action = "timerstop"), false) }
            granted -> Led(Ink.okDot, modifier = Modifier.padding(horizontal = 10.dp))
            fail || asks ->
                item.button?.let { b -> Text(b, color = Ink.localD, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, modifier = Modifier.clickable { onAct(item, false) }.padding(horizontal = 2.dp, vertical = 4.dp)) }
            reads -> Text(item.button ?: tr(R.string.reader_open), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                modifier = Modifier.padding(start = 8.dp).clip(RoundedCornerShape(50)).background(Ink.accent).clickable { onAct(item, false) }.padding(horizontal = 12.dp, vertical = 7.dp))
            item.action != null && live -> roundBtn(Ic.openext, item.button ?: tr(R.string.ui_open)) { onAct(item, false) }
        }
        DropdownMenu(menu, { menu = false }, containerColor = Ink.surf, shape = RoundedCornerShape(16.dp)) {
            DropdownMenuItem(text = { Text(item.undo ?: tr(R.string.act_cancel), fontSize = 15.sp) }, onClick = { menu = false; onAct(item, true) })
        }
    }
}

/** Одна запись «Хода» в порядке событий: шаг инструмента (со своим классом — по нему значок) или комментарий агента. */
internal sealed interface StepEntry { data class Tool(val title: String, val kind: StepKind) : StepEntry; data class Note(val text: String) : StepEntry }

/** Шаги и комментарии по порядку: комментарий встаёт после того числа шагов ([FeedItem.StepNote.after]), каким оно было, когда его написали. */
internal fun FeedItem.Steps.ordered(): List<StepEntry> = buildList {
    for (i in titles.indices) { notes.filter { it.after == i }.forEach { add(StepEntry.Note(it.text)) }; add(StepEntry.Tool(titles[i], kind(i))) }
    notes.filter { it.after >= titles.size }.forEach { add(StepEntry.Note(it.text)) }
}

/** Свёрнутый «Ход» одной строкой: сколько было шагов и какой последний. */
internal fun stepsSummary(entries: List<StepEntry>): String {
    val last = entries.lastOrNull { it is StepEntry.Tool } as? StepEntry.Tool
    return tr(R.string.steps_title) + " · " + trp(R.plurals.steps_count, entries.count { it is StepEntry.Tool }) +
        (last?.let { " · " + tr(R.string.steps_last, it.title) } ?: "")
}

/** Значок класса шага; у [StepKind.OTHER] своего нет — точка ([StepGlyph]). */
internal fun stepIcon(kind: StepKind): Int? = when (kind) {
    StepKind.SEARCH -> Ic.lens
    StepKind.PAGE -> Ic.globe
    StepKind.TERMINAL -> Ic.srv
    StepKind.FILE -> Ic.doc
    StepKind.EDIT -> Ic.edit
    StepKind.MEMORY -> Ic.hist
    StepKind.VISION, StepKind.PHOTOS -> Ic.image
    StepKind.MESSAGE -> Ic.msg
    StepKind.DELEGATE -> Ic.spark
    StepKind.CRON -> Ic.cal
    StepKind.ALARM -> Ic.alarm
    StepKind.TIMER -> Ic.timer
    StepKind.DEVICE -> Ic.gear
    StepKind.PLACE -> Ic.pin
    StepKind.MEDIA -> Ic.music
    StepKind.MAIL -> R.drawable.ic_gmail
    StepKind.CHAT -> Ic.chat
    StepKind.APP -> Ic.apps
    StepKind.CALL -> Ic.phone
    StepKind.CAMERA -> Ic.cam
    StepKind.OTHER -> null
}

/** Место значка шага (клетка 16): значок класса, у неклассифицированного — точка; [icon] — свой значок вместо классового. */
@Composable
private fun StepGlyph(kind: StepKind, icon: Int? = null) {
    Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
        val ic = icon ?: stepIcon(kind)
        if (ic != null) Icon(painterResource(ic), null, Modifier.size(16.dp), tint = Ink.soft)
        else Box(Modifier.size(4.dp).clip(CircleShape).background(Ink.soft))
    }
}

/** Шеврон «Хода» в конце строки заголовка — влево свёрнуто, вниз раскрыто; есть и пока идёт ход. */
@Composable
private fun StepChevron(open: Boolean) {
    Icon(painterResource(Ic.chev), null, Modifier.padding(start = 6.dp).size(14.dp).graphicsLayer { rotationZ = if (open) 0f else -90f }, tint = Ink.faint)
}

/** Три точки после живого текста: бежит волна, пока идёт ход; [frozen] — стоят на месте (сервер затих). */
@Composable
private fun Dots(frozen: Boolean) {
    Row(Modifier.padding(start = 5.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        val wave = if (!frozen) androidx.compose.animation.core.rememberInfiniteTransition(label = "dots").animateFloat(0f, 3f,
            androidx.compose.animation.core.infiniteRepeatable(tween(1200, easing = androidx.compose.animation.core.LinearEasing)), label = "dots") else null
        repeat(3) { i -> Box(Modifier.size(3.5.dp).graphicsLayer { alpha = wave?.value?.let { if (it.toInt() == i) 1f else .3f } ?: .6f }.clip(CircleShape).background(Ink.soft)) }
    }
}

/** Живая строка: через сколько секунд показывать счётчик времени и когда замирают точки — сервер не присылает событий. */
private const val STEP_TICK = 3
private const val STEP_SILENT = 120

/**
 * «Ход» — как у многошаговых агентов: пока идёт, живая строка — значок, текущий шаг с бегущими точками и счётчиком времени; с первым
 * словом ответа она сменяется строкой «Ход · N шагов · последний: …» — текст у края основного текста. Шеврон в конце строки — всё время,
 * и пока идёт: по нажатию ряд раскрывается, и шаги с отступом и значком своего класса копятся там вживую (текущий — в заголовке,
 * под ним — те, что уже были); комментарии агента между ними как разметка. После конца хода остаётся свёрнутым. Рисуется, только пока
 * хозяин жив ([Conversation.State.liveSteps]): осиротевшая бегущая строка не крутится вечно.
 */
@Composable
private fun StepsItem(item: FeedItem.Steps, live: Boolean, unfold: Boolean) {
    if (item.running && !live) return
    val entries = remember(item.titles, item.notes) { item.ordered() }
    // Живая строка: служебная («Спрашиваю…») или текущий шаг со значком своего класса.
    val current = entries.lastOrNull { it is StepEntry.Tool } as? StepEntry.Tool
    val liveText = if (item.running && !item.collapsed) item.now ?: current?.title else null
    // Спросили — ответили: шагов нет, строки нет.
    if (entries.isEmpty() && liveText == null) return
    var open by rememberSaveable(item.id) { mutableStateOf(false) }
    // Сколько идёт текущий шаг: счёт с его начала (строка или номер шага сменились — заново), тикает, только пока строка живая.
    val since = rememberSaveable(item.id, liveText, item.titles.size) { System.currentTimeMillis() }
    var now by remember { mutableLongStateOf(since) }
    if (liveText != null) LaunchedEffect(item.id, liveText, item.titles.size) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val gone = ((now - since) / 1000).toInt().coerceAtLeast(0)
    // Спокойная строка без плашки: текст сменяется на месте, как у ответа.
    // Шеврон и раскрытие — только с включённым «Ходом ответа»: выключен, строка живёт лишь пока идёт работа, как у автора.
    Column(Modifier.fillMaxWidth().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { if (unfold && entries.isNotEmpty()) open = !open }
        .padding(start = 16.dp, end = 16.dp)) {
        androidx.compose.animation.Crossfade(liveText, animationSpec = tween(220), label = "steps") { t ->
            if (t != null) Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                StepGlyph(current?.kind ?: StepKind.OTHER, icon = if (item.now != null) Ic.spark else null)
                androidx.compose.animation.Crossfade(t, animationSpec = tween(220), label = "status", modifier = Modifier.weight(1f, fill = false)) { Text(it, fontSize = 13.sp, color = Ink.soft, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp)) }
                // Сколько идёт этот шаг; дольше [STEP_SILENT] без событий — точки стоят, время красным: видно, что ход застрял.
                if (gone >= STEP_TICK) Text("%d:%02d".format(gone / 60, gone % 60), fontSize = 12.sp, maxLines = 1, softWrap = false, color = if (gone >= STEP_SILENT) Ink.danger else Ink.faint, modifier = Modifier.padding(start = 6.dp))
                Dots(frozen = gone >= STEP_SILENT)
                if (unfold && entries.isNotEmpty()) StepChevron(open)
            } else Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stepsSummary(entries), fontSize = 13.sp, color = Ink.soft, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (unfold) StepChevron(open)
            }
        }
        // Развёрнутое: шаги с отступом под текст заголовка, у каждого значок класса (нет класса — точка); комментарии — тем же отступом,
        // как разметка. Пока текущий шаг стоит в заголовке, под шевроном — те, что уже были; с концом хода он встаёт в список последним.
        val shown = if (liveText != null && item.now == null && entries.lastOrNull() == current) entries.dropLast(1) else entries
        if (open && shown.isNotEmpty()) Column(Modifier.padding(top = 4.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            shown.forEach { e -> when (e) {
                // Значок — по середине первой строки, длинный шаг переносится под текстом, не под значком.
                is StepEntry.Tool -> Row {
                    Box(Modifier.padding(top = 1.5.dp)) { StepGlyph(e.kind) }
                    Text(e.title, fontSize = 13.sp, color = Ink.ink, modifier = Modifier.padding(start = 10.dp))
                }
                is StepEntry.Note -> Row {
                    Spacer(Modifier.width(26.dp))
                    CompositionLocalProvider(LocalTextStyle provides LocalTextStyle.current.copy(fontSize = 13.sp, color = Ink.soft)) { Markdown(e.text) }
                }
            } }
        }
    }
}

/** .card — шапка (янтарная — телефон, синяя — мозг), заголовок 15.5, текст, кнопки .cb (первая — тёмная). */
@Composable
private fun CardItem(item: FeedItem.Card, onCard: (FeedItem.Card, String) -> Unit) {
    // Без плашки: серая строчка «кто спрашивает», вопрос и кнопки простым синим текстом.
    Column(Modifier.fillMaxWidth().padding(start = 16.dp)) {
        Text(item.head, fontSize = 12.sp, color = Ink.soft)
        Column(Modifier.padding(top = 2.dp)) {
            Text(item.title, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
            if (item.text.isNotEmpty()) Text(item.text, fontSize = 13.sp, color = Ink.soft, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
        }
        FlowRow(Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            item.buttons.forEachIndexed { i, (label, action) ->
                Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (i == 0) Ink.accent else Ink.soft,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onCard(item, action) }.padding(vertical = 8.dp))
            }
        }
    }
}

/** Файлы от мозга: картинки — ряд миниатюр (как у реплики), документы — карточка «имя · размер · Открыть»; недоставленный — имя и почему. */
@Composable
private fun FilesItem(item: FeedItem.Files, turn: List<FeedItem.Files>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // Пока один снимок открывается (ищем его в Immich), повторные нажатия не копим.
    var opening by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (item.images.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val n = item.images.size
            item.images.forEach { path ->
                // Кадры из галереи телефона (поиск по фото) — квадратами по три в ряд; картинки от мозга — как были.
                val size = if (path.startsWith("content://") && n > 1) Modifier.size(96.dp) else Modifier.size(if (n > 1) 120.dp else 240.dp, if (n > 1) 90.dp else 180.dp)
                Thumb(path, 600, size.clip(RoundedCornerShape(14.dp)).clickable {
                    // Свои снимки (Immich, камеры, картинки от ИИ) открываются в просмотре Valet и листаются; снимки из галереи телефона остаются в галерее.
                    val own = turn.flatMap { it.images }.filter { !it.startsWith("content://") }.distinct()
                    if (path in own) Launch.view(ctx, own, own.indexOf(path), turn.flatMap { it.captions.entries }.associate { it.key to it.value }, turn.flatMap { it.links.entries }.associate { it.key to it.value })
                    else if (!opening) { opening = true; scope.launch { try { Launch.openPhoto(ctx, path) } finally { opening = false } } }
                })
            }
        }
        item.files.forEach { f ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .let { m -> if (f.path != null) m.clickable { Launch.openFile(ctx, f.path) } else m }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(Ic.doc), null, Modifier.size(22.dp), tint = if (f.path != null) Ink.ink else Ink.faint)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(f.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val size by produceState<Long?>(null, f.path) { value = f.path?.let { p -> withContext(Dispatchers.IO) { File(p).length() } } }
                    Text(f.note ?: (size?.let(::sizeText) ?: ""), fontSize = 12.sp, color = if (f.note != null) Ink.danger else Ink.soft)
                }
                if (f.path != null) Text(tr(R.string.feed_open), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Ink.serverD)
            }
        }
    }
}

/**
 * Миниатюра из файла: читается не на главном потоке — пока читается, на её месте пустое место того же размера;
 * файл не прочитался (стёрт) — ничего, как раньше.
 */
@Composable
private fun Thumb(path: String, side: Int, modifier: Modifier) {
    val ctx = LocalContext.current
    val bmp by produceState<Result<ImageBitmap?>?>(null, path) {
        value = Result.success(withContext(Dispatchers.IO) {
            // Кадр из галереи телефона (поиск по фото) — готовая миниатюра системы; свой файл — читаем сами.
            if (path.startsWith("content://")) runCatching { ctx.contentResolver.loadThumbnail(android.net.Uri.parse(path), android.util.Size(minOf(side, 320), minOf(side, 320)), null) }.getOrNull()?.asImageBitmap()
            else Attachments.thumb(path, side)?.asImageBitmap()
        })
    }
    when (val r = bmp) {
        null -> Spacer(modifier)
        else -> r.getOrNull()?.let { Image(it, null, modifier, contentScale = ContentScale.Crop) }
    }
}

private fun sizeText(b: Long) = if (b < 1024 * 1024) tr(R.string.feed_size_kb, (b + 1023) / 1024) else tr(R.string.feed_size_mb, comma1(b / 1048576.0))

/** Когда пришло письмо: сегодня только время, иначе день. */
private fun mailTime(at: Long): String {
    if (at <= 0) return ""
    val now = java.util.Calendar.getInstance()
    val then = java.util.Calendar.getInstance().apply { timeInMillis = at }
    val pattern = if (android.text.format.DateUtils.isToday(at)) "H:mm" else if (now.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR)) "d MMM" else "d MMM yyyy"
    return java.text.SimpleDateFormat(pattern, app.valet.assistant.appLocale).format(java.util.Date(at))
}

/** Найденные письма: спокойный список без плашек. Нажали на строку, агент открывает письмо и коротко пересказывает. */
@Composable
private fun MailListItem(item: FeedItem.MailList, mails: Map<Long, FeedItem.Mail>, briefs: Map<Long, FeedItem.Ai>, busy: Set<Long>, name: String) {
    val conv = app.valet.assistant.App.instance.conversation
    val opening by conv.openingMail.collectAsState()
    // Нажатие по строке раскрывает письмо на месте: краткий пересказ, под ним «Показать оригинал». Второе нажатие сворачивает.
    // Раскрытые строки запоминаются и тогда, когда список уехал за край окна и вернулся.
    val keep = remember { androidx.compose.runtime.saveable.listSaver<androidx.compose.runtime.snapshots.SnapshotStateMap<Long, Boolean>, Long>(
        save = { m -> m.filterValues { it }.keys.toList() },
        restore = { l -> androidx.compose.runtime.mutableStateMapOf<Long, Boolean>().apply { l.forEach { put(it, true) } } }) }
    val open = androidx.compose.runtime.saveable.rememberSaveable(item.id, saver = keep) { androidx.compose.runtime.mutableStateMapOf() }
    val orig = androidx.compose.runtime.saveable.rememberSaveable(item.id, saver = keep) { androidx.compose.runtime.mutableStateMapOf() }
    Column(Modifier.fillMaxWidth().padding(start = 6.dp)) {
        item.rows.forEachIndexed { i, r ->
            val m = mails[r.uid]
            val wait = opening == (r.uid to item.id)
            val isOpen = open[r.uid] == true && (m != null || wait)
            if (i > 0) Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(1.dp).background(Ink.line))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable {
                if (m == null) { if (conv.openMail(r.uid, item.id)) open[r.uid] = true } else open[r.uid] = !isOpen
            }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(if (r.unread) Ink.local else Color.Transparent))
                Column(Modifier.padding(start = 10.dp).weight(1f)) {
                    Text(r.from, fontSize = 14.5.sp, fontWeight = if (r.unread) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(r.subject.ifBlank { tr(R.string.act_mail_no_subject) }, fontSize = 13.sp, color = Ink.soft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(mailTime(r.at), fontSize = 12.sp, color = Ink.soft, modifier = Modifier.padding(start = 10.dp))
            }
            if (isOpen) Column(Modifier.fillMaxWidth().padding(start = 16.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val brief = m?.let { cleanBrief(briefs[it.id]?.text.orEmpty(), name) }.orEmpty()
                if (brief.isNotBlank()) {
                    Text(tr(R.string.mail_brief), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Ink.soft)
                    SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { Markdown(brief) } }
                } else if (m == null || m.id in busy) Text(tr(R.string.brain_step_gmail_read) + "…", color = Ink.soft)
                if (m != null) {
                    m.files.forEach { f ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(painterResource(Ic.clip), null, Modifier.size(15.dp), tint = Ink.soft)
                            Text(f.substringAfter('|'), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                    val full = orig[r.uid] == true
                    if (full) {
                        Text(tr(R.string.mail_original_label), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Ink.soft, modifier = Modifier.padding(top = 6.dp))
                        SelectionContainer { Text(m.text, lineHeight = 1.45.em) }
                    }
                    if (m.text.isNotBlank()) Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        MailAction(tr(if (full) R.string.mail_fold else R.string.mail_original)) { orig[r.uid] = !full }
                        // «Перевести» относится к оригиналу, поэтому появляется, только когда он раскрыт.
                        if (full) MailAction(tr(R.string.mail_translate)) { conv.translateMail(m) }
                    }
                }
            }
        }
    }
}

/** Нейросеть иногда начинает ответ со своего имени («Мария. В письме…»), особенно если так было в прошлых ответах: в пересказе имя не нужно. */
private fun cleanBrief(raw: String, name: String): String =
    if (name.isBlank()) raw else Regex("^\\s*\\**" + Regex.escape(name.trim()) + "\\**\\s*[.:,!]\\**\\s*", RegexOption.IGNORE_CASE).replace(raw, "")

/** Действие под письмом: простое синее слово, как у вопросов. */
@Composable
private fun MailAction(label: String, onClick: () -> Unit) =
    Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ink.accent, modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(vertical = 8.dp))

/**
 * Письмо как сообщение в переписке. Пришедшее лежит слева: от кого и тема, под ними пересказ с пометкой «Кратко»,
 * текст раскрывается по «Показать оригинал». Письмо, открытое нажатием в списке, рисует не эта функция, а строка списка. Ответ лежит справа, в цвете своих реплик: пока он черновик, под ним
 * «Отправить»; поправить его можно словами в поле ввода, файлы прикладывает скрепка.
 */
@Composable
private fun MailItem(item: FeedItem.Mail, briefRaw: String, name: String) {
    val brief = cleanBrief(briefRaw, name)
    val conv = app.valet.assistant.App.instance.conversation
    val mine = item.state != "in"
    var open by remember(item.id) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        val maxW = maxWidth * 0.88f
        Column(horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
            Column(Modifier.widthIn(max = maxW).clip(if (mine) RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp) else RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp))
                .background(if (mine) Ink.me else Ink.page).padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // Адрес показываем всегда, когда он отличается от имени: по одному имени не видно, кому на самом деле уйдёт ответ.
                val whom = if (item.address.isNotBlank() && !item.who.equals(item.address, ignoreCase = true)) "${item.who} <${item.address}>" else item.who
                Text(if (item.state == "draft" || item.state == "sending") tr(R.string.mail_draft_to, whom) else whom, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Ink.soft)
                Text(item.subject.ifBlank { tr(R.string.act_mail_no_subject) }, fontWeight = FontWeight.SemiBold, lineHeight = 1.3.em)
                if (mine) SelectionContainer { Text(item.text, lineHeight = 1.45.em) }
                else {
                    // Сначала краткий пересказ с пометкой, что это он; сам текст письма раскрывается по «Показать оригинал».
                    if (brief.isNotBlank()) {
                        Text(tr(R.string.mail_brief), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Ink.soft, modifier = Modifier.padding(top = 2.dp))
                        SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { Markdown(brief) } }
                    }
                    if (open) {
                        Text(tr(R.string.mail_original_label), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Ink.soft, modifier = Modifier.padding(top = 6.dp))
                        SelectionContainer { Text(item.text, lineHeight = 1.45.em) }
                    }
                }
                item.files.forEach { f ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(Ic.clip), null, Modifier.size(15.dp), tint = Ink.soft)
                        Text(f.substringAfter('|'), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 6.dp).weight(1f, fill = false))
                        if (item.state == "draft") Icon(painterResource(Ic.x), tr(R.string.mail_file_drop), Modifier.padding(start = 6.dp).size(26.dp).clip(CircleShape).clickable { conv.dropMailFile(item.id, f) }.padding(6.dp), tint = Ink.soft)
                    }
                }
                val foot = when (item.state) { "draft" -> tr(R.string.mail_not_sent_yet); "sending" -> ""; "sent" -> tr(R.string.mail_sent_at, mailTime(item.at)); else -> mailTime(item.at) }
                if (foot.isNotEmpty()) Text(foot, fontSize = 11.5.sp, color = Ink.soft, modifier = Modifier.align(Alignment.End))
            }
            if (item.state == "in") Row(Modifier.padding(start = 4.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                if (item.text.isNotBlank()) MailAction(tr(if (open) R.string.mail_fold else R.string.mail_original)) { open = !open }
                // «Перевести» относится к оригиналу, поэтому появляется, только когда он раскрыт.
                if (open && item.text.isNotBlank()) MailAction(tr(R.string.mail_translate)) { conv.translateMail(item) }
            }
            // Правки ответа идут словами через поле ввода, файлы прикладывает скрепка: здесь только отправка.
            if (item.state == "draft") Row(Modifier.padding(end = 4.dp)) { MailAction(tr(R.string.mail_send)) { conv.sendMail(item.id) } }
        }
    }
}
