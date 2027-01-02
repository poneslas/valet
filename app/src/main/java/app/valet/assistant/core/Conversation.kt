package app.valet.assistant.core

import app.valet.assistant.brain.plainTalk
import app.valet.assistant.actions.DndTimer
import app.valet.assistant.actions.Reminders
import app.valet.assistant.assistant.UnlockActivity
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import app.valet.assistant.R
import app.valet.assistant.tr
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.valet.assistant.actions.PhoneActions
import app.valet.assistant.actions.PhoneTools
import app.valet.assistant.actions.Rules
import app.valet.assistant.brain.Brain
import app.valet.assistant.brain.HermesBrain
import app.valet.assistant.brain.BrainEvent
import app.valet.assistant.brain.ChatMsg
import app.valet.assistant.brain.ErrorKind
import app.valet.assistant.brain.Turn
import app.valet.assistant.actions.Registry
import app.valet.assistant.actions.Phone
import app.valet.assistant.assistant.Sheet
import app.valet.assistant.actions.Launch
import app.valet.assistant.App
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.AlarmClock
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 30 минут без дела: новый разговор режима, возврат к Ассистенту, а у Hermes — новая сессия. */
private const val IDLE = 30 * 60_000L

/** Сколько слов прошлого разговора напоминаем нейросети: каждое слово уходит с каждым вопросом и стоит денег. */
private const val RECALL_ITEMS = 20
private const val RECALL_CHARS = 6000
private const val RECALL_ONE = 1500

/** Прошлый разговор словами: реплики человека и ответы, последние, без картинок, писем и команд. Начинается с человека, кончается ответом. */
internal fun recall(old: List<FeedItem>): List<app.valet.assistant.brain.ChatMsg> {
    var left = RECALL_CHARS
    val said = old.mapNotNull { i ->
        when (i) {
            is FeedItem.Me -> app.valet.assistant.brain.ChatMsg("user", (if (i.images.isNotEmpty()) "[photo] " else "") + (i.place?.let { "[location: $it] " } ?: "") + i.text)
            is FeedItem.Ai -> app.valet.assistant.brain.ChatMsg("assistant", i.text)
            else -> null
        }
    }.map { it.copy(content = it.content.orEmpty().trim().take(RECALL_ONE)) }.filter { !it.content.isNullOrEmpty() }
    return app.valet.assistant.brain.plainTalk(said.takeLast(RECALL_ITEMS).takeLastWhile { left -= it.content!!.length; left >= 0 }).dropLastWhile { it.role == "user" }
}

/** Ответ для буфера обмена: без значков разметки (жирный, заголовки, код), сам текст и абзацы как были. */
internal fun plainAnswer(md: String): String = md.lines().joinToString("\n") { l ->
    l.replace(Regex("^\\s{0,3}#{1,6}\\s+"), "").replace(Regex("\\*\\*(.+?)\\*\\*"), "$1").replace(Regex("__(.+?)__"), "$1").replace(Regex("`([^`]+)`"), "$1")
}.replace(Regex("(?m)^```.*$\\n?"), "").trim()

/** Сколько последних фото, присланных другому агенту, новый агент получает вместе с вопросом. */
private const val CARRY_PHOTOS = 4

/**
 * Окно одно, разговор в нём общий: что человек говорил другим агентам и что они ответили, по порядку, пока это на экране.
 * Только слова, последние. Уходит в инструкцию нейросети, а не репликой: Переводчик иначе стал бы это переводить.
 */
internal fun elsewhere(feeds: Map<String, List<FeedItem>>, me: String, titles: Map<String, String>): String {
    val said = feeds.filterKeys { it != me && it in titles }.flatMap { (id, f) -> f.map { id to it } }.sortedBy { it.second.id }.mapNotNull { (id, i) ->
        val who = titles[id].orEmpty()
        when (i) {
            is FeedItem.Me -> ((if (i.images.isNotEmpty()) "[photo] " else "") + (i.place?.let { "[location: $it] " } ?: "") + i.text).trim().takeIf { it.isNotEmpty() && i.status == null }?.let { "Person, to \"$who\": " + it.take(RECALL_ONE) }
            is FeedItem.Ai -> i.text.trim().takeIf { it.isNotEmpty() }?.let { "\"$who\": " + it.take(RECALL_ONE) }
            else -> null
        }
    }
    var left = RECALL_CHARS
    return said.takeLast(RECALL_ITEMS).takeLastWhile { left -= it.length; left >= 0 }.joinToString("\n")
}

/** Фото, которые человек прислал другим агентам после последнего слова этого: с новым вопросом их увидит и он. */
internal fun carried(feeds: Map<String, List<FeedItem>>, me: String, known: Set<String>): List<String> {
    val since = feeds[me].orEmpty().dropLastWhile { it is FeedItem.Me }.lastOrNull()?.id ?: 0L
    return feeds.filterKeys { it != me && it in known }.values.flatten().filter { it is FeedItem.Me && it.id > since && it.status == null }
        .sortedBy { it.id }.flatMap { (it as FeedItem.Me).images }.takeLast(CARRY_PHOTOS)
}

/**
 * Разговор: лента и история каждого режима, текущий режим, черновики поля, настройки.
 * Один на лист и приложение. Хранится на телефоне ([Store]).
 */
@OptIn(FlowPreview::class)
class Conversation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val store: Store,
    private val brainFor: (Mode) -> Brain,
    /** Ответ пришёл — показать уведомление, если ни лист, ни приложение не на экране. */
    private val onAnswer: (Mode, String) -> Unit,
    /** Hermes, если подключён: дочитать незавершённый ход, дописать вдогонку, остановить. */
    private val hermes: () -> HermesBrain? = { null },
) {
    data class State(
        val saved: Saved = Saved(),
        val drafts: Map<String, String> = emptyMap(),
        /** Режимы, в которых сейчас идёт ход мозга (у Hermes ходы разных режимов идут параллельно). */
        val busyModes: Set<String> = emptySet(),
        /** Строки хода ([FeedItem.Steps]), чей хозяин ещё работает: ход мозга или отправка письма. Бегущая строка вне списка — сирота, лента её не рисует. */
        val liveSteps: Set<Long> = emptySet(),
    ) {
        val busy get() = mode in busyModes
        val modes get() = saved.modes
        val mode get() = saved.mode
        val settings get() = saved.settings
        val current: Mode get() = modes.firstOrNull { it.id == mode } ?: modes.first()
        val feed: List<FeedItem> get() = saved.feeds[mode].orEmpty()
        val draft: String get() = drafts[mode].orEmpty()
        val tabs: List<Mode> get() = modes.filter { (it.enabled && (it.builtin || it.title.isNotBlank()) && settings.linked(it.id)) || it.id == Modes.MAIN }   // без названия агента ещё нет
    }

    private val _state = MutableStateFlow(State(saved = store.load()))
    /** Телефон сейчас заблокирован. */
    val locked: Boolean get() = context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
    val state: StateFlow<State> = _state.asStateFlow()

    /** id элементов ленты: зовут и с главного потока, и из действий мозга (IO) — повтор id роняет ленту («Key was already used»). */
    private val seq = AtomicLong(System.currentTimeMillis())
    private fun nextId() = seq.incrementAndGet()
    /** Идущий ход каждого режима. */
    private val jobs = mutableMapOf<String, Job>()
    /** Карточки «Да / Отмена» действий телефона: заводятся из IO (PhoneTools), отвечаются с главного потока. */
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()
    /** Открытые просьбы Hermes подтвердить команду (id карточки → ответ серверу). */
    private val asks = ConcurrentHashMap<Long, suspend (String) -> Boolean>()

    init {
        // пустые «Новые режимы», оставшиеся с прошлого раза (приложение закрыли прямо на странице режима)
        _state.value.modes.filter { blank(it) }.forEach { deleteMode(it.id) }
        _state.drop(1).map { it.saved }.distinctUntilChanged { a, b -> a === b }.debounce(400).onEach { s -> withContext(Dispatchers.IO) { runCatching { store.save(s) }.onFailure { Log.e("Conversation", "не сохранилось: " + it.javaClass.simpleName) } } }.launchIn(scope)
    }

    /** Без дела дольше — новый разговор режима и (по настройке) возврат к Ассистенту. */
    val IDLE_MS = IDLE

    private fun edit(f: (Saved) -> Saved) = _state.update { it.copy(saved = f(it.saved)) }

    fun selectMode(id: String) {
        if (locked && id != Modes.MAIN) return
        val was = _state.value.mode
        freshen(); edit { it.copy(mode = id, lastUse = System.currentTimeMillis()) }
        if (id == TRANSLATOR && was == Modes.GMAIL) offerTranslate()
    }
    private val TRANSLATOR = "translate"
    fun setDraft(text: String) = _state.update { it.copy(drafts = it.drafts + (it.mode to text)) }
    fun updateSettings(f: (Settings) -> Settings) = edit { it.copy(settings = f(it.settings)) }
    fun updateModes(f: (List<Mode>) -> List<Mode>) = edit { it.copy(modes = f(it.modes)) }
    /** Агент отключили от сервиса, пока он был выбран: возвращаемся к Ассистенту. */
    fun leave(modeId: String) { if (_state.value.mode == modeId) edit { it.copy(mode = Modes.MAIN) } }
    fun touch() = edit { it.copy(lastUse = System.currentTimeMillis()) }
    /** Нажали «Ответ готов»: открыть режим с ответом. Ответ мог ждать дольше 30 минут — он не должен уйти под «Прошлый разговор». */
    fun openAnswer(id: String) { edit { it.copy(modeUse = it.modeUse + (id to System.currentTimeMillis())) }; selectMode(id) }
    /** В режиме что-то сказали или прислали — от этого считается «30 минут без дела» для его истории (просмотр не считается). */
    /** Над новой репликой только «Прошлый разговор»: история начинается с нуля, прошлое нейросеть узнаёт из ленты ([recall]).
     *  Проверка при каждой реплике, а не только в [freshen]: лист мог очиститься раньше (до 1.0.11 — без очистки истории). */
    private fun spoke(modeId: String) {
        freshen()
        edit { s ->
            val clean = s.feeds[modeId].orEmpty().size <= (s.fresh[modeId] ?: 0)
            s.copy(lastUse = System.currentTimeMillis(), modeUse = s.modeUse + (modeId to System.currentTimeMillis()),
                histories = if (clean) s.histories - modeId else s.histories)
        }
    }

    /**
     * «30 минут без дела» — чистый лист: у каждого режима, где с последнего использования прошло больше 30 минут,
     * старое уходит под «Прошлый разговор». Зовётся при каждом показе листа и приложения и при выборе режима — не только
     * при вызове кнопкой (раньше проверка жила в onShow сессии и открытие из уведомления или приложения её пропускало).
     * История режима для модели очищается, иначе старые фото и вызовы команд заново уходили бы с каждым вопросом. Слова прошлого
     * разговора нейросеть получает из ленты ([recall]), пока он на экране: стёрли его, забыла и она. Лента сама не стирается.
     */
    fun freshen(now: Long = System.currentTimeMillis()) = edit { s ->
        // отметок может не быть: старая переписка один раз уходит под «Прошлый разговор»
        fun idle(id: String) = now - (s.modeUse[id] ?: 0L) > IDLE_MS
        val upd = s.feeds.mapNotNull { (id, feed) -> if (idle(id) && feed.size > (s.fresh[id] ?: 0)) id to feed.size else null }
        val forget = s.histories.filter { (id, h) -> h.isNotEmpty() && idle(id) }.keys
        if (upd.isEmpty() && forget.isEmpty()) s else s.copy(fresh = s.fresh + upd, histories = s.histories - forget)
    }

    /** Стереть прошлый разговор: всё, что в лентах старше чистого листа. Текущий разговор остаётся. */
    fun dropOld() = edit { s ->
        s.copy(feeds = s.feeds.mapValues { (id, f) -> f.drop((s.fresh[id] ?: 0).coerceAtMost(f.size)) }, fresh = s.fresh.mapValues { 0 })
    }

    private fun push(modeId: String, item: FeedItem) = edit { it.copy(feeds = it.feeds + (modeId to (it.feeds[modeId].orEmpty() + item))) }
    private fun replace(modeId: String, id: Long, f: (FeedItem) -> FeedItem) = edit { s ->
        s.copy(feeds = s.feeds + (modeId to s.feeds[modeId].orEmpty().map { if (it.id == id) f(it) else it }))
    }
    private fun remove(modeId: String, id: Long) = edit { s -> s.without(modeId) { it.id == id } }
    /** Строка хода жива, пока работает её хозяин ([run], [sendMail]); лента рисует только живые ([State.liveSteps]). */
    private fun stepLive(id: Long, on: Boolean) { _state.update { it.copy(liveSteps = if (on) it.liveSteps + id else it.liveSteps - id) } }
    /** Убрать реплики из ленты. Граница прошлого разговора ([Saved.fresh]) считается в репликах, поэтому сдвигается вместе с убранным:
     *  иначе свежие реплики оказались бы в «прошлом» и стёрлись бы вместе с ним. */
    private fun Saved.without(modeId: String, gone: (FeedItem) -> Boolean): Saved {
        val f = feeds[modeId].orEmpty()
        val n = (fresh[modeId] ?: 0).coerceAtMost(f.size)
        val lost = f.take(n).count(gone)
        return copy(feeds = feeds + (modeId to f.filterNot(gone)), fresh = if (lost > 0) fresh + (modeId to n - lost) else fresh)
    }
    private fun appendHistory(modeId: String, msg: ChatMsg) = edit { it.copy(histories = it.histories + (modeId to (it.histories[modeId].orEmpty() + msg))) }

    /** «+»: новый режим. id выдаётся один раз и не меняется при переименовании (для Hermes это ключ сессии).
     *  select — «+» во вкладках: новый режим сразу выбран; если его бросят пустым, вернётся прежний. */
    fun addMode(select: Boolean = false): String {
        val id = "m-" + UUID.randomUUID().toString().take(4)
        updateModes { it + freshMode(id) }
        if (select) { beforeAdd = _state.value.mode; selectMode(id) }
        return id
    }
    /** Название пустое: его обязан ввести человек (страница агента не выпускает без него). */
    private fun freshMode(id: String) = Mode(id = id, title = "", icon = "star", placeholder = tr(R.string.mode_assistant_hint))
    private var beforeAdd: String? = null
    /** Новый режим так и не заполнили: всё как при создании (название пустое или «Новый режим»), разговора нет. */
    private fun blank(m: Mode) = !m.builtin && m.title.isBlank() && m == freshMode(m.id) &&
        _state.value.saved.feeds[m.id].isNullOrEmpty()

    /** Агента начали заполнять? Пустого бросить можно молча, начатого без названия страница не выпускает. */
    fun isBlankMode(id: String) = _state.value.modes.firstOrNull { it.id == id }?.let { blank(it) } ?: true

    /** Ушли со страницы режима: пустой новый режим не нужен — удалить; был выбран — вернуть прежний. */
    fun dropIfBlank(id: String) {
        val m = _state.value.modes.firstOrNull { it.id == id } ?: return
        if (!blank(m)) return
        val back = beforeAdd?.takeIf { b -> _state.value.mode == id && _state.value.modes.any { it.id == b } }
        deleteMode(id)
        if (back != null) edit { it.copy(mode = back) }
        beforeAdd = null
    }

    fun editMode(id: String, f: (Mode) -> Mode) = updateModes { list -> list.map { if (it.id == id) f(it) else it } }

    /** Перестановка режимов (настройки, долгое нажатие): порядок — как во вкладках под полем; Ассистент — наравне. */
    fun moveMode(from: Int, to: Int) = edit { s ->
        val l = s.modes.toMutableList(); if (from !in l.indices || to !in l.indices) return@edit s
        l.add(to, l.removeAt(from)); s.copy(modes = l, settings = s.settings.copy(modesReordered = true))
    }

    fun deleteMode(id: String) = edit { s ->
        s.copy(modes = s.modes.filterNot { it.id == id }, feeds = s.feeds - id, histories = s.histories - id, hermesSessions = s.hermesSessions - id, fresh = s.fresh - id,
            mode = if (s.mode == id) Modes.MAIN else s.mode)
    }

    /** Карточка «Стереть разговор «…»? — Стереть / Отмена» в ленте режима (меню, долгое нажатие, голос). */
    fun askRestart(modeId: String = _state.value.mode) {
        val m = _state.value.modes.firstOrNull { it.id == modeId } ?: return
        push(modeId, FeedItem.Card(nextId(), tr(R.string.ui_restart), tr(R.string.restart_title, m.title), tr(R.string.restart_text),
            listOf(tr(R.string.restart_yes) to "restart", tr(R.string.ui_cancel) to "dismiss"), phone = true))
    }

    /** «Начать заново»: стереть разговор режима с телефона; у Hermes — и забыть сессию (следующая реплика начнёт новую). */
    fun restart(modeId: String = _state.value.mode) {
        jobs[modeId]?.cancel()
        _state.value.saved.hermesRuns[modeId]?.let { r -> hermes()?.let { h -> scope.launch { h.stop(r.id) } } }
        edit { it.copy(feeds = it.feeds - modeId, histories = it.histories - modeId, hermesSessions = it.hermesSessions - modeId, hermesRuns = it.hermesRuns - modeId, fresh = it.fresh - modeId) }
    }

    /**
     * Стереть всю переписку: ленты и память всех агентов, прошлое и текущее. Идущие ответы останавливаем.
     * Остаётся только письмо, которое прямо сейчас отправляется: человек должен увидеть, ушло оно или нет.
     */
    fun clearAll() {
        jobs.values.forEach { it.cancel() }
        openJob?.cancel()
        pendingAttach = null
        val runs = _state.value.saved.hermesRuns.values.toList()
        if (runs.isNotEmpty()) hermes()?.let { h -> scope.launch { runs.forEach { h.stop(it.id) } } }
        edit { s ->
            val keep = s.feeds.mapValues { (_, f) -> f.filter { it is FeedItem.Mail && it.state == "sending" } }.filterValues { it.isNotEmpty() }
            s.copy(feeds = keep, histories = emptyMap(), hermesSessions = emptyMap(), hermesRuns = emptyMap(), fresh = emptyMap())
        }
    }

    /** Сменить мозг режима: разговор начинается заново — историю между мозгами не переносим. */
    fun setBrain(modeId: String, brainId: String) {
        if (_state.value.modes.firstOrNull { it.id == modeId }?.brain == brainId) return
        editMode(modeId) { it.copy(brain = brainId) }
        restart(modeId)
    }

    /** Сессия режима в Hermes — id из заголовка; после 30 минут тишины — новая. */
    fun hermesSession(modeId: String): String? {
        val s = _state.value.saved.hermesSessions[modeId] ?: return null
        return if (System.currentTimeMillis() - s.at > IDLE) null else s.id
    }
    fun setHermesSession(modeId: String, id: String) = edit { it.copy(hermesSessions = it.hermesSessions + (modeId to HermesSession(id, System.currentTimeMillis()))) }
    /** Сменили нейросеть: новой передаём только слова разговора. Вызовы команд и картинки прежней ей не годятся (другие метки, другой формат). */
    fun forgetApiHistories() {
        // Идущий ответ прежней нейросети останавливаем: иначе его хвост дописался бы в память и достался бы новой.
        val ids = _state.value.modes.filter { it.brain != Brains.hermes.id }.map { it.id }.toSet()
        ids.forEach { jobs[it]?.cancel() }
        edit { s -> s.copy(histories = s.histories.mapValues { (id, h) -> if (id in ids) plainTalk(h) else h }.filterValues { it.isNotEmpty() }) }
    }
    fun clearHermesSessions() = edit { it.copy(hermesSessions = emptyMap()) }
    /** Нейросеть подключили: карточки «Нужна нейросеть» с кнопкой «Подключить» из разговоров убираются, они уже неправда. */
    fun dropConnectCards() = edit { s -> s.feeds.keys.fold(s) { acc, id -> acc.without(id) { it is FeedItem.Card && it.buttons.any { b -> b.second == "brain" } } } }

    /** Вложение ждёт отправки: 2 с на «✕» и на вопрос; начат вопрос — ждёт его. */
    private data class Pending(val modeId: String, val meId: Long, val paths: List<String>, val via: String)
    private var pendingAttach: Pending? = null

    /** Снимки или фото из галереи → пузырь в ленте; уходят мозгу одной репликой (альбом). */
    fun attach(paths: List<String>, via: String) {
        if (locked) return
        if (paths.isEmpty()) return
        // У агента Gmail скрепка прикладывает файлы к готовому ответу, а не шлёт их нейросети.
        if (_state.value.mode == Modes.GMAIL) { paths.forEachIndexed { i, p -> toDraft(File(p), tr(R.string.mail_photo_name, i + 1) + ".jpg") }; return }
        pendingAttach?.let { commit(it, "") }
        val mode = _state.value.current
        val meId = nextId()
        val p = Pending(mode.id, meId, paths, via)
        pendingAttach = p
        spoke(mode.id)
        push(mode.id, FeedItem.Me(meId, "", via, paths, status = tr(R.string.conv_preparing)))
        scope.launch {
            delay(2000)
            if (pendingAttach !== p) return@launch
            if (_state.value.drafts[p.modeId].isNullOrBlank()) { commit(p, ""); return@launch }
            // Вопрос начат: ждём, пока его отправят или сотрут. Спим до перемены, а не проверяем по кругу: окно могут закрыть и не вернуться.
            replace(p.modeId, p.meId) { (it as FeedItem.Me).copy(status = tr(R.string.conv_awaits_question)) }
            _state.first { pendingAttach !== p || it.drafts[p.modeId].isNullOrBlank() }
            if (pendingAttach === p) commit(p, "")
        }
    }

    /** «✕» на пузыре: отменить, пока не ушло; начатый вопрос остаётся в поле. */
    fun cancelAttach(meId: Long) {
        val p = pendingAttach ?: return
        if (p.meId != meId) return
        pendingAttach = null
        remove(p.modeId, p.meId)
    }

    private fun commit(p: Pending, text: String) {
        if (pendingAttach !== p) return
        pendingAttach = null
        replace(p.modeId, p.meId) { (it as FeedItem.Me).copy(text = text, status = null) }
        val mode = _state.value.modes.firstOrNull { it.id == p.modeId } ?: return
        val images = p.paths
        val n = p.paths.size
        val note = if (n > 1) tr(R.string.conv_frames_prefix, n) else ""
        toBrain(mode, (note + text).trim(), images)
    }

    /** Отправить реплику: сначала локальные правила, потом мозг режима. */
    fun send(text: String, via: String) = send(text, via, echo = true)

    private fun send(text: String, via: String, echo: Boolean) {
        val clean = text.trim()
        val s = _state.value
        val mode = s.current
        // Телефон заблокирован: только безобидные команды телефона. Нейросеть, агенты, вложения и память закрыты.
        if (locked) {
            if (clean.isEmpty()) return
            _state.update { it.copy(drafts = it.drafts + (mode.id to "")) }
            push(mode.id, FeedItem.Me(nextId(), clean, via))
            edit { it.copy(lastUse = System.currentTimeMillis(), modeUse = it.modeUse + (mode.id to System.currentTimeMillis())) }
            if (mode.id == Modes.MAIN && mode.tools && !Rules.isCompound(clean) && !Rules.isRestart(clean) && localRule(mode, clean, keep = false)) return
            // Остальное: один вопрос нейросети без прошлого разговора и без правил. Команды телефона ей видны, но исполнитель
            // пускает только безобидные, на любой другой показывает «Разблокировать» (PhoneTools.call, askUnlock).
            // Свой сервер (Hermes) помнит личное, поэтому с заблокированного телефона ему не пишем.
            val brain = Brains.byId(mode.brain)
            if (mode.id == Modes.MAIN && brain.kind == BrainDesc.Kind.API && App.instance.hasKey(brain.id)) {
                // В сохранённую историю такой ход не попадает: чужой вопрос с заблокированного телефона не должен дойти до нейросети позже.
                val q = ChatMsg("user", clean)
                startTurn(mode, clean, listOf(q), mode.copy(prompt = ""), locked = true)
            } else askUnlock(mode.id, clean, "")
            return
        }
        // Вложение ещё не ушло — вопрос уходит вместе с ним одной репликой.
        pendingAttach?.takeIf { it.modeId == mode.id }?.let { p ->
            _state.update { it.copy(drafts = it.drafts + (mode.id to "")) }
            commit(p, clean); return
        }
        if (clean.isEmpty()) return
        _state.update { it.copy(drafts = it.drafts + (mode.id to "")) }
        spoke(mode.id)
        if (echo) push(mode.id, FeedItem.Me(nextId(), clean, via))
        // «Начни заново» голосом или текстом — подтверждение, мозгу не уходит.
        if (Rules.isRestart(clean)) { askRestart(mode.id); return }
        // «Скопируй в буфер»: последний ответ в окне, от любого агента, ложится в буфер обмена. Нейросети это не уходит.
        if (Rules.isCopy(clean)) { copyLast(mode.id); return }
        // У Переводчика «открой», «открой перевод», «покажи всё»: открываем страницу с переводом последней статьи. Карточки нет: решит нейросеть.
        if (mode.id == TRANSLATOR && Rules.isOpenPage(clean)) {
            val card = _state.value.saved.feeds[mode.id].orEmpty().lastOrNull { it is FeedItem.Act && it.action?.startsWith("read:") == true } as? FeedItem.Act
            if (card != null && Launch.read(context, card.action!!.removePrefix("read:"), card.title).isSuccess) return
        }
        if (mode.tools && !Modes.service(mode.id)) {
            // Составная фраза («будильник на 7 и таймер на минуту») — мозгу: он разложит на шаги.
            // Без сети — по частям локально; что не понято, честно сказать.
            if (Rules.isCompound(clean)) { if (!online() && localParts(mode, clean)) return }
            else if (localRule(mode, clean)) return
        }
        toBrain(mode, clean, emptyList())
    }

    /**
     * Файл для Hermes (скрепка → «Файл»): в ленте — «📎 имя», файл уходит на сервер (HermesBrain.upload), в реплике мозгу — путь
     * и вопрос из поля, если был. DeepSeek файлы не читает — пункта у него нет.
     */
    fun sendFile(local: File, name: String) {
        if (locked) return
        val mode = _state.value.current
        if (mode.id == Modes.GMAIL) { toDraft(local, name); return }
        val link = App.instance.hermesLink() ?: return
        val q = _state.value.draft.trim()
        _state.update { it.copy(drafts = it.drafts + (mode.id to "")) }
        spoke(mode.id)
        val meId = nextId()
        push(mode.id, FeedItem.Me(meId, listOf(name, q).filter { it.isNotBlank() }.joinToString("\n"), tr(R.string.conv_file_sending)))
        scope.launch {
            val r = withContext(Dispatchers.IO) { App.instance.hermesBrain.upload(link, local, name) }
            local.delete()
            r.fold({ path ->
                replace(mode.id, meId) { (it as FeedItem.Me).copy(via = tr(R.string.conv_file_via)) }
                toBrain(mode, tr(R.string.conv_file_for_hermes, name, path) + if (q.isNotBlank()) "\n\n$q" else "", emptyList())
            }, { e -> replace(mode.id, meId) { (it as FeedItem.Me).copy(via = tr(R.string.conv_file_failed, e.message ?: "")) } })
        }
    }

    private fun copyLast(modeId: String) {
        val last = _state.value.saved.feeds.values.flatten().filterIsInstance<FeedItem.Ai>().filter { it.text.isNotBlank() }.maxByOrNull { it.id }
        if (last == null) { push(modeId, FeedItem.Err(nextId(), tr(R.string.copy_nothing))); return }
        val text = plainAnswer(last.text)
        runCatching { context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Valet", text)) }
            .fold({ push(modeId, FeedItem.Act(nextId(), "📋", tr(R.string.copy_done), text.replace('\n', ' ').take(80), state = "done")) },
                { push(modeId, FeedItem.Err(nextId(), tr(R.string.copy_failed))) })
    }

    /** Идёт ли сейчас определение места (скрепка → «Геопозиция»): второе нажатие не шлёт вторую точку. */
    private var locating = false

    /**
     * Скрепка → «Геопозиция»: где сейчас телефон. В ленте «📍 адрес» и вопрос из поля, если был; нейросеть получает координаты и адрес.
     * Работает с любой нейросетью, и с той, у которой нет команд телефона (свой сервер).
     */
    fun sendLocation(known: android.location.Location? = null, knownAddress: String? = null) {
        if (locked || locating) return
        val mode = _state.value.current
        val perms = listOf(android.Manifest.permission.ACCESS_COARSE_LOCATION, android.Manifest.permission.ACCESS_FINE_LOCATION)
        if (perms.none { context.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }) { Launch.askPermissions(context, perms); return }
        locating = true
        val q = _state.value.draft.trim()
        _state.update { it.copy(drafts = it.drafts + (mode.id to "")) }
        spoke(mode.id)
        val meId = nextId()
        push(mode.id, FeedItem.Me(meId, q, tr(R.string.conv_loc_via), status = tr(R.string.conv_loc_finding), geo = ""))
        scope.launch {
            try {
                val l = known ?: Phone.location(context)
                if (l == null) {
                    remove(mode.id, meId)
                    if (q.isNotEmpty() && _state.value.drafts[mode.id].isNullOrBlank()) _state.update { it.copy(drafts = it.drafts + (mode.id to q)) }
                    push(mode.id, FeedItem.Err(nextId(), tr(R.string.act_location_failed)))
                    return@launch
                }
                val addr = knownAddress ?: Phone.address(context, l)
                val point = String.format(java.util.Locale.US, "%.5f, %.5f", l.latitude, l.longitude)
                replace(mode.id, meId) { (it as FeedItem.Me).copy(status = null, geo = point.replace(", ", ",") + "|" + addr.orEmpty().replace('|', ' ')) }
                val now = _state.value.modes.firstOrNull { it.id == mode.id } ?: return@launch
                toBrain(now, "[The person shared where they are now: $point" + (addr?.let { ", $it" } ?: "") + ", accuracy about ${l.accuracy.toInt()} m]" + (if (q.isNotEmpty()) "\n\n$q" else ""), emptyList())
            } finally { locating = false }
        }
    }

    private fun toBrain(mode: Mode, clean: String, images: List<String>) {
        // Разговор в окне общий: агент знает, что говорили другим агентам, пока это не стёрто. Фото, присланные другому агенту
        // только что, уходят вместе с вопросом, если агент и его нейросеть умеют смотреть фото.
        val feeds = _state.value.saved.feeds
        val titles = _state.value.modes.associate { it.id to it.title }
        val aside = elsewhere(feeds, mode.id, titles)
        val extra = if (mode.accepts.photo && Brains.byId(mode.brain).vision) carried(feeds, mode.id, titles.keys).filter { it !in images && File(it).exists() } else emptyList()
        @Suppress("NAME_SHADOWING") val images = extra + images
        val userMsg = ChatMsg("user", clean.ifEmpty { null }, images = images)
        appendHistory(mode.id, userMsg)
        // Прошлый разговор, пока он на экране, нейросеть тоже помнит. У Hermes своя память на сервере.
        val saved = _state.value.saved
        val before = if (mode.brain == Brains.hermes.id) emptyList() else recall(saved.feeds[mode.id].orEmpty().take(saved.fresh[mode.id] ?: 0))
        val history = before + saved.histories[mode.id].orEmpty()
        // Hermes ещё отвечает — реплика вливается в идущий ход (как в Telegram); не вышло — новая задача.
        val active = _state.value.saved.hermesRuns[mode.id]
        val h = hermes()
        if (h != null && mode.brain == Brains.hermes.id && active != null && jobs[mode.id]?.isActive == true && images.isEmpty()) {
            scope.launch { if (!h.steer(active.id, clean)) startTurn(mode, clean, history, aside = aside) }
            return
        }
        startTurn(mode, clean, history, aside = aside)
    }

    private fun startTurn(mode: Mode, phrase: String, history: List<ChatMsg>, asMode: Mode = mode, locked: Boolean = false, aside: String = "") {
        val old = _state.value.saved.hermesRuns[mode.id]
        jobs[mode.id]?.cancel()
        if (old != null) { hermes()?.let { h -> scope.launch { h.stop(old.id) } }; edit { it.copy(hermesRuns = it.hermesRuns - mode.id) } }
        run(mode, phrase, brainFor(mode).send(Turn(asMode, history, locked, aside = aside), toolHost(mode.id, phrase, locked)), keep = !locked)
    }

    /** Приложение запустили, а ходы Hermes не дочитаны (закрывали посреди ответа): дочитать с места, где остановились. */
    fun resumePending() {
        // Телефон заблокирован: недослушанный ответ подождёт разблокировки, поверх блокировки он появляться не должен.
        if (locked) return
        val h = hermes() ?: return
        for ((modeId, run) in _state.value.saved.hermesRuns) {
            if (jobs[modeId]?.isActive == true) continue
            val mode = _state.value.modes.firstOrNull { it.id == modeId } ?: continue
            // Строка хода, восстановленная после перезапуска, уходит: новый ход заводит свою, иначе в ленте крутятся две.
            edit { s -> s.without(modeId) { it is FeedItem.Steps && it.running } }
            run(mode, "", h.resume(modeId, run))
        }
    }

    private fun toolHost(modeId: String, phrase: String, startedLocked: Boolean = false): PhoneTools {
        // Письма, которые агент открыл за этот ход. Письмо показываем сообщением с пересказом и «Показать оригинал», только когда
        // речь об одном конкретном письме. Если в этом же ходе был поиск или прочитано несколько писем, это обзор почты:
        // ответ идёт обычным текстом, иначе непонятно, к какому письму пересказ и чей «оригинал».
        val mails = ArrayList<Long>()
        var bulk = false
        var listed = false
        return PhoneTools(
            context, settings = { _state.value.settings },
            confirm = { title, detail -> confirm(modeId, title, detail) },
            report = { a ->
                // Команда сообщает, чем занята («Нашлось 45, загружаю снимки»): строка уходит в шаги текущего хода.
                if (a is FeedItem.Steps) edit { s -> s.copy(feeds = s.feeds + (modeId to s.feeds[modeId].orEmpty().let { feed ->
                    val i = feed.indexOfLast { it is FeedItem.Steps && it.running }
                    if (i < 0) feed else feed.toMutableList().also { l -> l[i] = a.titles.fold(l[i] as FeedItem.Steps) { s, t -> s.plus(t) }.copy(now = null) }
                })) }
                else {
                    // Новый вариант ответа заменяет прежний неотправленный: в разговоре остаётся один черновик.
                    // Файлы, которые человек уже приложил, переходят в новый вариант: поправка текста не должна их терять.
                    val kept = if (a is FeedItem.Mail && a.state == "draft") _state.value.saved.feeds[modeId].orEmpty().filterIsInstance<FeedItem.Mail>().lastOrNull { it.state == "draft" }?.files.orEmpty() else emptyList()
                    if (a is FeedItem.Mail && a.state == "draft") edit { it.without(modeId) { o -> o is FeedItem.Mail && o.state == "draft" } }
                    if (a is FeedItem.Mail && a.state == "in") {
                        if (bulk) return@PhoneTools
                        if (listed) { bulk = true; return@PhoneTools }
                        if (mails.isNotEmpty()) { bulk = true; edit { it.without(modeId) { o -> o.id in mails } }; return@PhoneTools }
                    }
                    // Карточка «Читать перевод» ложится под ответ, когда он дописан: над длинным пересказом её не находили.
                    // Прежняя карточка той же страницы уходит, чтобы в разговоре не копились одинаковые.
                    if (a is FeedItem.Act && a.action?.startsWith("read:") == true) {
                        edit { it.without(modeId) { o -> o is FeedItem.Act && o.action == a.action } }
                        synchronized(afterTurn) { afterTurn.getOrPut(modeId) { mutableListOf() }.apply { removeAll { it.action == a.action }; add(a) } }
                        return@PhoneTools
                    }
                    val item = when (a) { is FeedItem.Act -> a.copy(id = nextId()); is FeedItem.Files -> a.copy(id = nextId())
                        is FeedItem.MailList -> a.copy(id = nextId()); is FeedItem.Mail -> a.copy(id = nextId(), files = if (a.state == "draft") kept else a.files); else -> a }
                    if (item is FeedItem.Mail && item.state == "in") mails += item.id
                    if (item is FeedItem.MailList) { listed = true; if (mails.isNotEmpty()) { bulk = true; edit { it.without(modeId) { o -> o.id in mails } } } }
                    push(modeId, item)
                }
            },
            timers = { _state.value.saved.feeds.values.flatten().filterIsInstance<FeedItem.Act>().filter { it.countdown && it.state == "done" }.mapNotNull { it.at } },
            onLocked = { what -> askUnlock(modeId, phrase, what) },
            startedLocked = startedLocked,
            // Ссылки из последних реплик человека в окне, у любого агента: разговор общий.
            reader = modeId == TRANSLATOR,
            said = { phrase + "\n" + _state.value.saved.feeds.values.flatten().filterIsInstance<FeedItem.Me>().sortedBy { it.id }.takeLast(12).joinToString("\n") { it.text } },
        )
    }

    /** Карточки, которые появятся под ответом, когда ход закончится (по режимам). */
    private val afterTurn = HashMap<String, MutableList<FeedItem.Act>>()

    /** Просьба упёрлась в блокировку: вместо ответа одна карточка «Разблокировать». После разблокировки просьба выполнится сама ([afterUnlock]). */
    private var unlockThen: Triple<String, String, Long>? = null
    /** Когда нажали «Разблокировать». Просьба выполняется, только если разблокировали в течение минуты после нажатия: иначе её мог оставить чужой. */
    private var unlockTapped = 0L
    private fun askUnlock(modeId: String, phrase: String, what: String) {
        unlockThen?.let { (m, _, id) -> remove(m, id) }
        val id = nextId()
        unlockThen = Triple(modeId, phrase, id)
        push(modeId, FeedItem.Act(id, "🔒", tr(R.string.conv_unlock_need), what, tr(R.string.conv_unlock), "unlock", "fail"))
        jobs[modeId]?.cancel()
    }
    /** Телефон разблокировали кнопкой с карточки: убираем её и выполняем отложенную просьбу уже с полным доступом. */
    fun afterUnlock(): Boolean {
        val (modeId, phrase, id) = unlockThen ?: return false
        if (locked) return false
        unlockThen = null
        remove(modeId, id)
        val fresh = System.currentTimeMillis() - unlockTapped < 60_000
        unlockTapped = 0
        if (!fresh || _state.value.mode != modeId) return false
        send(phrase, "text", echo = false)
        return true
    }
    /** Окно открыли на заблокированном телефоне: ход, начатый до блокировки, останавливаем, чтобы его ответ не появился поверх блокировки. */
    fun stopForLock() { jobs[Modes.MAIN]?.cancel(); _state.update { it.copy(drafts = emptyMap()) } }

    /** Ход мозга: события потока → лента режима. Один на режим; у Hermes ход переживает закрытие приложения ([resumePending]). */
    private fun run(mode: Mode, phrase: String, events: Flow<BrainEvent>, keep: Boolean = true) {
        val modeId = mode.id
        jobs[modeId] = scope.launch {
            _state.update { it.copy(busyModes = it.busyModes + modeId) }
            var answerId: Long? = null
            var lastAi: Long? = null
            var stepsId: Long? = null
            var askId: Long? = null
            var filesId: Long? = null
            var ended = false
            val answer = StringBuilder()
            val who = Brains.byId(mode.brain).title
            // Строка «что происходит сейчас»: есть весь ход, от отправки вопроса до первых слов ответа.
            fun status(text: String) {
                val id = stepsId
                if (id == null) stepsId = nextId().also { push(modeId, FeedItem.Steps(it, emptyList(), running = true, now = text)); stepLive(it, true) }
                else replace(modeId, id) { (it as FeedItem.Steps).copy(now = text, collapsed = false) }
            }
            // Пошли слова ответа: «Ход» сворачивается в одну строку и не мешает читать; шаги остаются доступны по нажатию.
            fun statusOff() {
                val id = stepsId ?: return
                replace(modeId, id) { (it as FeedItem.Steps).copy(now = null, collapsed = true) }
            }
            status(tr(R.string.conv_asking, who))
            try {
                events.collect { e ->
                    when (e) {
                        is BrainEvent.Delta -> {
                            answer.append(e.text)
                            if (e.text.isNotBlank()) statusOff()
                            val id = answerId
                            if (id == null) { answerId = nextId().also { lastAi = it; push(modeId, FeedItem.Ai(it, e.text, done = false)) } }
                            else replace(modeId, id) { (it as FeedItem.Ai).copy(text = it.text + e.text) }
                        }
                        is BrainEvent.Step -> {
                            val id = stepsId
                            if (e.soft) status(e.title)
                            else if (id == null) stepsId = nextId().also { push(modeId, FeedItem.Steps(it, listOf(e.title), running = true, kinds = listOf(e.kind))); stepLive(it, true) }
                            else replace(modeId, id) { (it as FeedItem.Steps).plus(e.title, e.kind).copy(now = null, collapsed = false) }
                            answerId = null // следующий текст — новым сообщением после шагов
                        }
                        // Комментарий агента между шагами: ушедший в ответ текст убираем и кладём под «Ход»; следующий текст — новый сегмент.
                        // Сказанный сразу ответ (kind=reply) остаётся репликой — следующий текст просто новая реплика.
                        is BrainEvent.Interim -> if (e.reply) answerId = null else {
                            val said = answerId?.let { id -> (_state.value.saved.feeds[modeId].orEmpty().firstOrNull { it.id == id } as? FeedItem.Ai)?.text } ?: e.text
                            answerId?.let { id -> remove(modeId, id) }
                            answerId = null
                            if (!said.isNullOrBlank()) stepsId?.let { sid -> replace(modeId, sid) { (it as FeedItem.Steps).let { s -> s.copy(notes = s.notes + FeedItem.StepNote(s.titles.size, said.trim()), now = null) } } }
                        }
                        is BrainEvent.History -> if (keep) appendHistory(modeId, e.msg)
                        // Hermes просит подтвердить команду на сервере: карточка с его вариантами; ответ уходит на сервер, ход ждёт.
                        is BrainEvent.Ask -> {
                            askId?.let { remove(modeId, it) }
                            val id = nextId()
                            askId = id
                            asks[id] = e.respond
                            push(modeId, FeedItem.Card(id, tr(R.string.conv_asks, who), e.title, e.text, e.choices.map { (label, key) -> label to "ask:$key" }, phone = false))
                            answerId = null
                        }
                        // Файлы одного хода — одним элементом: картинки сеткой, документы карточками (после текста).
                        is BrainEvent.Attachment -> {
                            val id = filesId ?: nextId().also { filesId = it; push(modeId, FeedItem.Files(it)) }
                            replace(modeId, id) { (it as FeedItem.Files).let { f ->
                                if (e.image && e.path != null) f.copy(images = f.images + e.path) else f.copy(files = f.files + FileRef(e.name, e.path, e.note))
                            } }
                            answerId = null
                        }
                        // Задача на сервере: запоминаем id и место, чтобы дочитать после обрыва или перезапуска.
                        is BrainEvent.Run -> edit { st -> st.copy(hermesRuns = st.hermesRuns + (modeId to HermesRun(e.id, e.seq, st.hermesRuns[modeId]?.takeIf { it.id == e.id }?.at ?: System.currentTimeMillis()))) }
                        BrainEvent.MessageEnd -> ended = true
                        is BrainEvent.Error -> {
                            ended = true
                            if (e.dropAnswer) lastAi?.let { remove(modeId, it); answerId = null }
                            push(modeId, when (e.kind) {
                                ErrorKind.NO_BRAIN -> FeedItem.Card(nextId(), tr(R.string.conv_need_brain), tr(R.string.conv_up_no_brain), tr(R.string.conv_up_no_brain_p),
                                    listOf(tr(R.string.ui_connect) to "brain"), phone = false)
                                ErrorKind.CONTEXT -> FeedItem.Card(nextId(), tr(R.string.conv_error_head, Brains.byId(mode.brain).title), tr(R.string.conv_too_long_h),
                                    tr(R.string.conv_too_long_p), listOf(tr(R.string.ui_restart) to "restart"), phone = false)
                                // Не узнали телефон или ключ — это «нужна настройка», а не сбой: карточка с кнопкой, как без мозга.
                                ErrorKind.AUTH -> FeedItem.Card(nextId(), tr(R.string.conv_error_head, who), tr(R.string.conv_key_rejected), e.text,
                                    listOf(tr(R.string.ui_connect) to "brain"), phone = false)
                                else -> FeedItem.Err(nextId(), e.text)
                            })
                        }
                    }
                }
                ended = true // поток кончился сам — ход завершён
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                // Сбой внутри мозга (не сеть: разбор ответа, пропавшее вложение…) — красная строка в ленте, а не падение приложения.
                Log.e("Conversation", "ход нейросети упал: " + e.javaClass.simpleName)   // без текста ошибки: в нём может быть разговор
                ended = true
                push(modeId, FeedItem.Err(nextId(), tr(R.string.act_failed, e.message ?: e.javaClass.simpleName)))
            } finally {
                askId?.let { id -> asks.remove(id); remove(modeId, id) }
                val sid = stepsId
                statusOff()
                // Ход закончен: свой «Ход» остаётся свёрнутым и больше не живой. Бегущие строки без хозяина (дописанная командой,
                // восстановленная после перезапуска) закрываем тоже; чужие живые (отправка письма в этом же режиме) не трогаем.
                val others = _state.value.liveSteps - setOfNotNull(sid)
                // «Ход ответа» выключен (скрытая настройка): строка хода уходит с ответом, как всегда.
                if (!_state.value.settings.stepsRow) edit { s -> s.without(modeId) { it is FeedItem.Steps && it.running && it.id !in others } }
                edit { st -> st.copy(feeds = st.feeds + (modeId to st.feeds[modeId].orEmpty().map {
                    when {
                        it is FeedItem.Ai && !it.done -> it.copy(done = true, text = it.text.trimEnd())
                        it is FeedItem.Steps && (it.id == sid || (it.running && it.id !in others)) -> it.copy(running = false, now = null, collapsed = true)
                        else -> it
                    }
                }), hermesRuns = if (ended) st.hermesRuns - modeId else st.hermesRuns) }
                synchronized(afterTurn) { afterTurn.remove(modeId) }?.forEach { push(modeId, it.copy(id = nextId())) }
                _state.update { it.copy(busyModes = it.busyModes - modeId, liveSteps = if (sid == null) it.liveSteps else it.liveSteps - sid) }
                // Пришедший ответ — тоже дело в режиме: долгая команда Hermes не уводит его под «Прошлый разговор».
                if (answer.isNotBlank()) { edit { it.copy(modeUse = it.modeUse + (modeId to System.currentTimeMillis())) }; onAnswer(mode, answer.toString()) }
            }
        }
    }

    /** Точные короткие команды — без мозга и без сети. */
    private fun online(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** Без сети: каждую часть составной фразы — локальным правилом; непонятые — одной честной строкой. */
    private fun localParts(mode: Mode, text: String): Boolean {
        val parts = Rules.parts(text)
        val missed = parts.filterNot { localRule(mode, it, fromCompound = true) }
        if (missed.size == parts.size) return false
        if (missed.isNotEmpty()) push(mode.id, FeedItem.Err(nextId(), tr(R.string.conv_offline_missed, missed.joinToString(if (app.valet.assistant.isRu) "», «" else "\", \""))))
        return true
    }

    private fun localRule(mode: Mode, text: String, fromCompound: Boolean = false, keep: Boolean = true): Boolean {
        val m = Rules.match(text) ?: return false
        val s = _state.value.settings
        val policyId = when (m) { is Rules.Match.Timer -> "timer.set"; is Rules.Match.Alarm -> "alarm.set"; is Rules.Match.Torch -> "torch.set"; is Rules.Match.Tool -> m.toolId }
        // «Спрашивать» и «Не разрешено» — через мозг: там карточка «Да / Отмена» и честный отказ.
        if (Registry.policy(s, policyId) != Policy.AUTO) return false
        if (m is Rules.Match.Tool) {
            // Тот же путь, что по просьбе мозга (доступы, блокировка, строка итога) — только без мозга и без сети.
            scope.launch {
                val res = toolHost(mode.id, text, locked).call(m.fn, m.args)
                // Мозг узнаёт о локальном действии из истории — «а верни как было» сработает.
                if (keep) { appendHistory(mode.id, ChatMsg("user", text)); appendHistory(mode.id, ChatMsg("assistant", tr(R.string.conv_local_done, res.take(300)))) }
            }
            return true
        }
        val (item, note) = when (m) {
            is Rules.Match.Timer -> PhoneActions.setTimer(context, m.seconds).fold(
                { FeedItem.Act(nextId(), "⏱", tr(R.string.conv_timer_set, m.title), tr(R.string.conv_on_phone), tr(R.string.conv_open_timers), "timers",
                    at = System.currentTimeMillis() + m.seconds * 1000L, countdown = true) to tr(R.string.conv_timer_set_long, m.title) },
                { FeedItem.Act(nextId(), "⏱", tr(R.string.conv_timer_failed, m.title), tr(R.string.conv_clock_silent), state = "fail") to null })
            is Rules.Match.Alarm -> {
                val t = "%d:%02d".format(m.hour, m.minute)
                PhoneActions.setAlarm(context, m.hour, m.minute).fold(
                    { FeedItem.Act(nextId(), "⏰", tr(R.string.conv_alarm_set, t), tr(R.string.conv_on_phone), tr(R.string.conv_open_alarms), "alarms",
                        at = Phone.nextOccurrence(m.hour, m.minute)) to tr(R.string.conv_alarm_set_long, t) },
                    { FeedItem.Act(nextId(), "⏰", tr(R.string.conv_alarm_failed, t), tr(R.string.conv_clock_silent), state = "fail") to null })
            }
            is Rules.Match.Tool -> return false   // выполнено выше
            is Rules.Match.Torch -> Phone.torch(context, m.on).fold(
                { FeedItem.Act(nextId(), "🔦", if (m.on) tr(R.string.conv_torch_on) else tr(R.string.conv_torch_off), tr(R.string.conv_on_phone),
                    undo = if (m.on) tr(R.string.conv_turn_off) else null, undoAction = if (m.on) "torch:off" else null) to (if (m.on) tr(R.string.conv_torch_on_long) else tr(R.string.conv_torch_off_long)) },
                { FeedItem.Act(nextId(), "🔦", tr(R.string.conv_torch_failed), tr(R.string.conv_torch_failed_why), state = "fail") to null })
        }
        push(mode.id, item)
        // Мозг узнаёт о локальном действии из истории — «а перенеси его на 8» сработает.
        if (note != null && keep) { appendHistory(mode.id, ChatMsg("user", text)); appendHistory(mode.id, ChatMsg("assistant", note)) }
        return true
    }

    /** Карточка «Поставить / Отмена» и ожидание ответа. */
    private suspend fun confirm(modeId: String, title: String, detail: String): Boolean {
        val id = nextId()
        val d = CompletableDeferred<Boolean>()
        pending[id] = d
        push(modeId, FeedItem.Card(id, tr(R.string.conv_asks, Brains.byId(_state.value.current.brain).title), title, detail, listOf(tr(R.string.ui_yes) to "yes", tr(R.string.ui_cancel) to "no")))
        val ok = d.await()
        pending.remove(id)
        remove(modeId, id)
        return ok
    }

    fun onCardButton(card: FeedItem.Card, action: String) {
        if (locked && action != "yes" && action != "no") return
        // Лента в окне общая: карточка могла остаться от другого агента. Действуем там, где она лежит, а не в выбранном сейчас.
        val owner = _state.value.saved.feeds.entries.firstOrNull { e -> e.value.any { it.id == card.id } }?.key ?: _state.value.mode
        when (action) {
            "yes" -> pending[card.id]?.complete(true)
            "no" -> pending[card.id]?.complete(false) ?: remove(owner, card.id)
            "restart" -> restart(owner)
            "brain" -> Sheet.openBrain(context)
            else -> if (action.startsWith("mailtr:")) {
                remove(owner, card.id)
                mailNow(action.removePrefix("mailtr:").toLongOrNull() ?: 0)?.let { translateMail(it) }
            } else if (action.startsWith("ask:")) {
                val respond = asks.remove(card.id)
                val modeId = owner
                remove(modeId, card.id)
                if (respond != null) scope.launch {
                    // Ответ не дошёл до сервера — карточка обратно (можно нажать ещё раз) и честная строка, а не тишина до таймаута.
                    if (!respond(action.removePrefix("ask:")) && jobs[modeId]?.isActive == true) {
                        asks[card.id] = respond; push(modeId, card); push(modeId, FeedItem.Err(nextId(), tr(R.string.hermes_ask_failed)))
                    }
                }
            } else remove(owner, card.id)
        }
    }

    // ---- Почта: письма и ответы живут прямо в разговоре ----

    private fun mailOwner(id: Long) = _state.value.saved.feeds.entries.firstOrNull { e -> e.value.any { it.id == id } }?.key
    private fun mailNow(id: Long) = _state.value.saved.feeds.values.flatten().firstOrNull { it.id == id } as? FeedItem.Mail

    /**
     * Нажали на письмо в списке: достаём его сами и просим агента коротко пересказать. Письмо раскрывается в своей строке
     * списка: пересказ с пометкой «Кратко», сам текст по «Показать оригинал». Пока письмо читается, это видно в той же строке.
     */
    fun openMail(uid: Long, listId: Long): Boolean {
        if (locked) return false
        val link = App.instance.gmailLink() ?: return false
        val modeId = Modes.GMAIL
        val mode = _state.value.modes.firstOrNull { it.id == modeId } ?: return false
        if (opening) return false
        opening = true
        openingMail.value = uid to listId
        spoke(modeId)
        openJob = scope.launch {
            try {
                val m = app.valet.assistant.actions.Gmail.read(link, uid)
                // Агент ещё договаривает прошлый ответ (например, обзор почты): нажатие не теряем, а ждём конца этого хода.
                jobs[modeId]?.join()
                if (m == null) push(modeId, FeedItem.Err(nextId(), tr(R.string.mail_gone))) else {
                    push(modeId, app.valet.assistant.actions.MailTools.letter(m).copy(id = nextId(), listId = listId))
                    toBrain(mode, "[The person tapped email id ${m.head.id} in the list. Answer with the brief retelling only, as your rules say: no greeting, no name, no introduction. The email:]\n" + app.valet.assistant.actions.MailTools.forHistory(m), emptyList())
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { push(modeId, FeedItem.Err(nextId(), app.valet.assistant.actions.Gmail.why(e))) }
            finally { opening = false; openingMail.value = null }
        }
        return true
    }
    private var opening = false
    private var openJob: Job? = null
    /** Какое письмо сейчас открывается по нажатию: номер письма и список, в строке которого оно раскроется. */
    val openingMail = kotlinx.coroutines.flow.MutableStateFlow<Pair<Long, Long>?>(null)

    /** «Перевести»: письмо уходит Переводчику. В разговоре короткая просьба, сам текст письма видит только он. */
    fun translateMail(item: FeedItem.Mail) {
        if (locked) return
        val mode = _state.value.modes.firstOrNull { it.id == TRANSLATOR } ?: return
        selectMode(TRANSLATOR)
        if (_state.value.mode != TRANSLATOR) return
        // Предложение «Перевести письмо?» больше не нужно: перевод уже попросили. Убираем и то, что появилось при переходе.
        edit { s -> s.feeds.keys.fold(s) { acc, id -> acc.without(id) { it is FeedItem.Card && it.buttons.any { b -> b.second.startsWith("mailtr:") } } } }
        spoke(TRANSLATOR)
        push(TRANSLATOR, FeedItem.Me(nextId(), tr(R.string.mail_translate_ask, item.who), ""))
        toBrain(mode, tr(R.string.mail_translate_task) + "\n\n" + listOf(item.subject, item.text).filter { it.isNotBlank() }.joinToString("\n\n").take(12_000), emptyList())
    }

    /** Перешли к Переводчику сразу после открытого письма: одной строкой предлагаем его перевести. */
    private fun offerTranslate() {
        val now = System.currentTimeMillis()
        val m = _state.value.saved.feeds[Modes.GMAIL].orEmpty().lastOrNull { it is FeedItem.Mail && it.state == "in" } as? FeedItem.Mail ?: return
        if (now - m.seen > 10 * 60_000L) return
        val feed = _state.value.saved.feeds[TRANSLATOR].orEmpty()
        if (feed.any { it is FeedItem.Card && it.buttons.any { b -> b.second == "mailtr:${m.id}" } }) return
        push(TRANSLATOR, FeedItem.Card(nextId(), "", tr(R.string.mail_translate_offer, m.who), "", listOf(tr(R.string.mail_translate) to "mailtr:${m.id}", tr(R.string.ui_cancel) to "no")))
    }

    /** Файл со скрепки идёт в неотправленный ответ. Ответа ещё нет: говорим, что сначала его нужно подготовить. */
    private fun toDraft(file: File, name: String) {
        val d = _state.value.saved.feeds[Modes.GMAIL].orEmpty().lastOrNull { it is FeedItem.Mail && it.state == "draft" } as? FeedItem.Mail
        if (d == null) { file.delete(); push(Modes.GMAIL, FeedItem.Err(nextId(), tr(R.string.mail_no_draft))); return }
        val taken = d.files.map { it.substringAfter('|') }
        var n = name; var k = 2
        while (n in taken) { n = name.substringBeforeLast('.') + " $k" + name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }; k++ }
        addMailFile(d.id, file.path, n)
    }

    private fun addMailFile(id: Long, path: String, name: String) { val o = mailOwner(id) ?: return; replace(o, id) { (it as FeedItem.Mail).let { m -> if (m.state == "draft") m.copy(files = m.files + "$path|${name.replace('|', ' ')}") else m } } }
    fun dropMailFile(id: Long, entry: String) { if (locked) return; val o = mailOwner(id) ?: return; replace(o, id) { (it as FeedItem.Mail).let { m -> if (m.state == "draft") m.copy(files = m.files - entry) else m } }; runCatching { File(entry.substringBefore('|')).delete() } }

    /** «Отправить» под ответом. Письмо уходит только отсюда, по нажатию человека. */
    fun sendMail(id: Long) {
        if (locked) return
        val owner = mailOwner(id) ?: return
        val m = mailNow(id)?.takeIf { it.state == "draft" } ?: return
        val link = App.instance.gmailLink() ?: run { push(owner, FeedItem.Err(nextId(), tr(R.string.act_mail_failed))); return }
        // Приложенный файл пропал с телефона: говорим прямо и убираем его из черновика, а не пугаем «нет сети».
        val gone = m.files.filter { !File(it.substringBefore('|')).exists() }
        if (gone.isNotEmpty()) {
            replace(owner, id) { (it as FeedItem.Mail).let { d -> d.copy(files = d.files - gone.toSet()) } }
            push(owner, FeedItem.Err(nextId(), tr(R.string.mail_file_gone))); return
        }
        replace(owner, id) { (it as FeedItem.Mail).copy(state = "sending") }
        // Вопрос «подходит ли ответ» под черновиком своё отработал: на его месте идёт статус отправки, потом «Письмо отправлено».
        _state.value.saved.feeds[owner].orEmpty().let { f -> f.getOrNull(f.indexOfFirst { it.id == id } + 1) as? FeedItem.Ai }?.let { remove(owner, it.id) }
        val sid = nextId()
        push(owner, FeedItem.Steps(sid, emptyList(), running = true, now = tr(R.string.mail_sending_now))); stepLive(sid, true)
        scope.launch {
            try {
                kotlinx.coroutines.withTimeout(180_000) {
                    app.valet.assistant.actions.Gmail.send(link, m.address, m.subject, m.text, m.replyTo, m.refs, m.files.map { File(it.substringBefore('|')) to it.substringAfter('|') })
                }
                replace(owner, id) { (it as FeedItem.Mail).copy(state = "sent", at = System.currentTimeMillis()) }
                remove(owner, sid)
                push(owner, FeedItem.Act(nextId(), "gmail", tr(R.string.mail_sent), m.who, state = "done"))
                m.files.forEach { runCatching { File(it.substringBefore('|')).delete() } }
                // Запись для памяти агента ставим после его текущего хода: посреди хода она сломала бы порядок сообщений.
                jobs[owner]?.join()
                appendHistory(owner, ChatMsg("user", "[The person tapped Send]"))
                appendHistory(owner, ChatMsg("assistant", tr(R.string.mail_sent_long, m.address)))
            } catch (e: Exception) {
                replace(owner, id) { (it as FeedItem.Mail).copy(state = "draft") }
                remove(owner, sid)
                push(owner, FeedItem.Err(nextId(), tr(R.string.mail_not_sent, app.valet.assistant.actions.Gmail.why(e))))
            } finally { stepLive(sid, false) }
        }
    }

    /** Кнопки строки действия: «Открыть …» ([FeedItem.Act.action]) и «Отменить / Выключить / Вернуть» ([FeedItem.Act.undoAction]). */
    private fun replaceAct(item: FeedItem.Act, f: (FeedItem.Act) -> FeedItem.Act) {
        val modeId = _state.value.saved.feeds.entries.firstOrNull { e -> e.value.any { it.id == item.id } }?.key ?: return
        replace(modeId, item.id) { f(it as FeedItem.Act) }
    }

    /** Фонарик и «Не беспокоить» из карточки — туда-обратно; надпись карточки отражает, что сейчас. */
    private fun toggleAct(item: FeedItem.Act) {
        if (item.icon == "🔦") {
            val on = item.title !in app.valet.assistant.trBoth(R.string.conv_torch_on)
            if (Phone.torch(context, on).isSuccess) replaceAct(item) { it.copy(title = tr(if (on) R.string.conv_torch_on else R.string.conv_torch_off), undo = null, undoAction = null) }
        } else {
            val on = item.title !in app.valet.assistant.trBoth(R.string.act_dnd_on)
            if (Phone.dnd(context, on).isSuccess) replaceAct(item) { it.copy(title = tr(if (on) R.string.act_dnd_on else R.string.act_dnd_off), undo = null, undoAction = null) }
        }
    }

    fun onActButton(item: FeedItem.Act, undo: Boolean = false) {
        val a = (if (undo) item.undoAction else item.action) ?: return
        val P = Phone
        val parts = a.split(":")
        if (parts[0] == "unlock") {
            unlockTapped = System.currentTimeMillis()
            if (locked) Launch.activity(context, Intent(context, UnlockActivity::class.java)) else afterUnlock()
            return
        }
        if (locked && (parts[0] !in setOf("toggle", "timerstop", "torch") || (parts[0] == "toggle" && item.icon != "🔦"))) return
        val ok: Boolean = when (parts[0]) {
            "timers" -> Launch.activity(context, Intent(AlarmClock.ACTION_SHOW_TIMERS)).isSuccess
            // карточка-переключатель (фонарик, «Не беспокоить»): живое состояние — в самой карточке
            "toggle" -> { toggleAct(item); return }
            "timerstop" -> { if (P.dismissTimer(context).isSuccess) replaceAct(item) { it.copy(title = tr(R.string.act_timer_off_done), subtitle = "", at = null, countdown = false, action = null) }; return }
            "alarms" -> Launch.activity(context, Intent(AlarmClock.ACTION_SHOW_ALARMS)).isSuccess
            "perm" -> { Launch.askPermissions(context, a.removePrefix("perm:").split(",")); true }
            "dndaccess" -> P.openDndAccess(context).isSuccess
            "ring" -> P.ringerRaw(context, parts[1].toInt()).isSuccess
            "exactalarm" -> DndTimer.openExactAccess(context).isSuccess
            "remadd" -> { Reminders.add(context, parts[1].toLong(), parts.drop(2).joinToString(":")); true }
            "rem" -> Reminders.remove(context, parts[1].toInt())
            "faceter" -> Launch.faceter(context, a.removePrefix("faceter:")).isSuccess
            "url" -> Launch.activity(context, Intent(Intent.ACTION_VIEW, android.net.Uri.parse(a.removePrefix("url:")))).isSuccess
            "read" -> Launch.read(context, a.removePrefix("read:"), item.title).isSuccess
            "photo" -> Launch.openMedia(context, a.removePrefix("photo:")).isSuccess
            "map" -> P.openMap(context, parts[1].toDouble(), parts[2].toDouble(), parts.drop(3).joinToString(":")).isSuccess
            "cal" -> if (parts[1] == "open") P.openEvent(context, parts[2].toLong()).isSuccess else P.deleteEvent(context, parts[2].toLong()).isSuccess
            "torch" -> P.torch(context, false).isSuccess
            "vol" -> P.volumeRaw(context, parts[1], parts[2].toInt()).isSuccess
            "dnd" -> P.dndRestore(context, parts[1].toInt()).isSuccess
            "alarm" -> PhoneActions.setAlarm(context, parts[2].toInt(), parts[3].toInt()).isSuccess
            "media" -> P.media(context, parts[1]).isSuccess
            else -> false
        }
        // Отменили — строка гаснет и говорит, что сделано; модель узнаёт из истории режима.
        if (undo && ok) {
            val modeId = _state.value.saved.feeds.entries.firstOrNull { e -> e.value.any { it.id == item.id } }?.key ?: return
            replace(modeId, item.id) { (it as FeedItem.Act).copy(state = "undone", subtitle = tr(R.string.conv_cancelled), undo = null, undoAction = null, countdown = false, at = null) }
            appendHistory(modeId, ChatMsg("user", tr(R.string.conv_cancelled_by_user, item.title)))
            appendHistory(modeId, ChatMsg("assistant", tr(R.string.conv_cancelled_long, item.title)))
        }
    }
}
