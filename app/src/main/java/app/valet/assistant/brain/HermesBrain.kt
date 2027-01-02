package app.valet.assistant.brain

import app.valet.assistant.core.persona
import app.valet.assistant.App
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import app.valet.assistant.R
import app.valet.assistant.core.BrainDesc
import app.valet.assistant.core.FeedItem.StepKind
import app.valet.assistant.core.HermesRun
import app.valet.assistant.core.Modes
import app.valet.assistant.tr
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.net.ssl.SSLException

/** Подключение к Hermes: адрес (`https://…`) и ключ телефона. Ключ — не ключ API Hermes: сервер (Caddy) меняет его на свой. */
data class HermesLink(val url: String, val token: String)

/**
 * Hermes через его встроенный API-сервер. Ход — задача на сервере (`POST /v1/runs`): она живёт независимо
 * от соединения, события читаются потоком `GET /v1/runs/{id}/events` с любого места (`last_seq`), статус и итог — `GET /v1/runs/{id}`.
 * Поэтому «задал и ушёл» работает без пуша: оборвалась связь — переподключаемся; приложение убили — при запуске дочитываем ([resume]).
 * Отличия от [ApiBrain]:
 * - история режима живёт на сервере: шлём промпт режима и новую реплику, сессию держит `session_id`;
 * - инструменты выполняются на сервере, действий телефона у Hermes нет; его шаги — события `tool.started`;
 * - опасную команду сервер просит подтвердить событием `approval.request` — карточка в ленте, ответ `POST /v1/runs/{id}/approval`;
 * - «дописал вдогонку» — `POST /v1/runs/{id}/steer`: реплика вливается в идущий ход, как в Telegram.
 */
class HermesBrain(
    private val desc: BrainDesc,
    private val link: () -> HermesLink?,
    /** Сессия режима в Hermes: сохранённый id или null — новая. После 30 минут тишины — новая. */
    private val session: (modeId: String) -> String?,
    private val saveSession: (modeId: String, id: String) -> Unit,
    /** Куда класть файлы от мозга ([fetch]); чистит их [app.valet.assistant.media.Attachments.sweep]. */
    private val files: File,
) : Brain {
    private val json = Json { ignoreUnknownKeys = true }

    override fun send(turn: Turn, tools: ToolHost): Flow<BrainEvent> = flow {
        val l = link() ?: run { emit(BrainEvent.Error(tr(R.string.hermes_no_link), ErrorKind.NO_BRAIN)); return@flow }
        val user = turn.history.lastOrNull { it.role == "user" } ?: return@flow
        val body = buildJsonObject {
            put("model", desc.model)
            put("instructions", systemPrompt(turn))
            put("input", buildJsonArray { add(chatMsgJson(user)) })
            session(turn.mode.id)?.let { put("session_id", it) }
        }.toString()
        val runId = try {
            submit(l, turn.mode.id, body)
        } catch (e: Exception) { emit(toEvent(l, e)); return@flow }
        emit(BrainEvent.Run(runId, -1))
        follow(l, turn.mode.id, HermesRun(runId, -1, System.currentTimeMillis()), this)
    }.flowOn(Dispatchers.IO)

    /** Дочитать ход, начатый раньше (приложение закрывали): события с места, где остановились; задачи на сервере уже нет — честная строка. */
    fun resume(modeId: String, run: HermesRun): Flow<BrainEvent> = flow {
        val l = link() ?: return@flow
        follow(l, modeId, run, this)
    }.flowOn(Dispatchers.IO)

    /** «Дописал вдогонку»: реплика в идущий ход. false — ход уже закончен, нужна новая задача. */
    suspend fun steer(runId: String, text: String): Boolean = withContext(Dispatchers.IO) {
        val l = link() ?: return@withContext false
        runCatching {
            val c = open(l, "/v1/runs/$runId/steer", "POST", 20_000)
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(buildJsonObject { put("input", text) }.toString().toByteArray()) }
            val ok = c.responseCode == 200; c.disconnect(); ok
        }.getOrDefault(false)
    }

    /** «Остановить» идущий ход (и перед новой задачей, если старая ещё шла). */
    suspend fun stop(runId: String) = withContext(Dispatchers.IO) {
        val l = link() ?: return@withContext
        runCatching { val c = open(l, "/v1/runs/$runId/stop", "POST", 10_000); c.doOutput = true; c.outputStream.use { it.write("{}".toByteArray()) }; c.responseCode; c.disconnect() }
    }

    /** Промпт режима — `instructions`: Hermes кладёт его временным слоем поверх своего, в историю не пишет. */
    private fun systemPrompt(turn: Turn): String {
        val now = SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", app.valet.assistant.appLocale).format(Date())
        val base = tr(R.string.hermes_system_1) + App.instance.conversation.state.value.settings.persona() + tr(R.string.brain_system_now, now)
        return when {
            turn.mode.prompt.isBlank() -> base
            turn.mode.id == Modes.MAIN -> tr(R.string.brain_system_rules, base, turn.mode.prompt)
            else -> tr(R.string.brain_system_mode, base, turn.mode.title, turn.mode.prompt)
        } + asideNote(turn.aside)
    }

    class HermesError(message: String, val kind: ErrorKind, val code: Int = 0) : Exception(message)

    private fun open(l: HermesLink, path: String, method: String, timeoutMs: Int): HttpURLConnection {
        val c = URL(l.url.trimEnd('/') + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.instanceFollowRedirects = false   // ключ телефона не уходит по чужому адресу
        c.connectTimeout = 15_000
        c.readTimeout = timeoutMs
        c.setRequestProperty("Authorization", "Bearer ${l.token}")
        c.setRequestProperty("Accept", "application/json, text/event-stream")
        c.setRequestProperty("User-Agent", "Valet")
        return c
    }

    private fun httpError(l: HermesLink, code: Int, err: String): HermesError = when (code) {
        401, 403 -> HermesError(tr(R.string.hermes_err_auth), ErrorKind.AUTH, code)
        404 -> HermesError(tr(R.string.hermes_err_404, host(l.url)), ErrorKind.OTHER, code)
        429 -> HermesError(tr(R.string.hermes_err_busy), ErrorKind.RATE, code)
        502, 503, 504 -> HermesError(tr(R.string.hermes_err_down, code), ErrorKind.NETWORK, code)
        else -> HermesError(tr(R.string.hermes_err_http, code, err.take(200)), ErrorKind.OTHER, code)
    }

    private fun toEvent(l: HermesLink, e: Exception): BrainEvent.Error = when (e) {
        is HermesError -> BrainEvent.Error(e.message ?: tr(R.string.brain_error_head), e.kind)
        is SSLException -> BrainEvent.Error(tr(R.string.hermes_err_tls), ErrorKind.NETWORK)
        is UnknownHostException -> BrainEvent.Error(tr(R.string.brain_up_no_net, host(l.url)), ErrorKind.NETWORK)
        is SocketTimeoutException -> BrainEvent.Error(tr(R.string.brain_timeout, desc.title), ErrorKind.NETWORK)
        is IOException -> BrainEvent.Error(tr(R.string.brain_stream_lost, e.message ?: tr(R.string.brain_net_error)), ErrorKind.NETWORK)
        else -> BrainEvent.Error(e.message ?: tr(R.string.brain_error_head), ErrorKind.OTHER)
    }

    /** `POST /v1/runs` → id задачи. Idempotency-Key: повтор после обрыва не заведёт вторую задачу. */
    private fun submit(l: HermesLink, modeId: String, body: String): String {
        val c = open(l, "/v1/runs", "POST", 30_000)
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("X-Hermes-Session-Key", "valet:$modeId")
        c.setRequestProperty("Idempotency-Key", UUID.randomUUID().toString())
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            if (code != 200 && code != 202) throw httpError(l, code, c.errorStream?.bufferedReader()?.readText().orEmpty())
            val obj = parse(code, c.inputStream.bufferedReader().readText())
            return obj.str("run_id") ?: throw HermesError(tr(R.string.hermes_err_http, code, "no run_id"), ErrorKind.OTHER)
        } finally { c.disconnect() }
    }

    /** `GET /v1/runs/{id}` → статус и итог; null — задачи на сервере нет (перезапуск, срок хранения). */
    private fun status(l: HermesLink, runId: String): JsonObject? {
        val c = open(l, "/v1/runs/$runId", "GET", 15_000)
        try {
            val code = c.responseCode
            if (code == 404) return null
            if (code != 200) throw httpError(l, code, c.errorStream?.bufferedReader()?.readText().orEmpty())
            return parse(code, c.inputStream.bufferedReader().readText())
        } finally { c.disconnect() }
    }

    /** Ответ 200, а не JSON (страница-заглушка прокси и т. п.) — обычная ошибка Hermes, а не падение хода. */
    private fun parse(code: Int, body: String): JsonObject = runCatching { json.parseToJsonElement(body).jsonObject }
        .getOrElse { throw HermesError(tr(R.string.hermes_err_http, code, body.take(200)), ErrorKind.OTHER) }

    private class Follow(var seq: Int, val text: StringBuilder = StringBuilder(), val media: MutableList<String> = mutableListOf(), var done: Boolean = false)

    /**
     * Читать события задачи с [run].seq, переподключаясь после обрывов, пока ход не завершится. Текст через [MediaFilter]
     * (теги `MEDIA:` → файлы после текста). Конец: `run.completed` — History + MessageEnd, `run.failed` — Error, `run.cancelled` — Error.
     */
    private suspend fun follow(l: HermesLink, modeId: String, run: HermesRun, out: FlowCollector<BrainEvent>) {
        val f = Follow(run.seq)
        val filter = MediaFilter({ t -> f.text.append(t); out.emit(BrainEvent.Delta(t)) }, { f.media += it })
        var attempt = 0
        while (!f.done) {
            currentCoroutineContext().ensureActive()
            try {
                stream(l, modeId, run.id, f, filter, out)
                if (!f.done) {
                    // Поток закрылся без итога: задача могла кончиться, пока нас не было, — спросим статус.
                    val st = status(l, run.id)
                    if (st == null) { out.emit(BrainEvent.Error(tr(R.string.hermes_run_lost), ErrorKind.OTHER)); return }
                    val s = st.str("status")
                    if (s == "completed" || s == "failed" || s == "cancelled") { finish(l, modeId, st, f, filter, out); return }
                    // Сервер закрыл поток, а задача ещё идёт: подключаемся снова, но не чаще раза в секунду.
                    delay(1000)
                }
            } catch (e: HermesError) {
                if (e.code == 404) { out.emit(BrainEvent.Error(tr(R.string.hermes_run_lost), ErrorKind.OTHER)); return }
                out.emit(toEvent(l, e)); return
            } catch (e: SSLException) { out.emit(toEvent(l, e)); return
            } catch (e: IOException) {
                // Сеть моргнула — задача на сервере идёт дальше; подождём и продолжим с того же места.
                if (++attempt > 6) { out.emit(toEvent(l, e)); return }
                delay(1000L shl (attempt - 1).coerceAtMost(4))
            }
        }
    }

    private suspend fun stream(l: HermesLink, modeId: String, runId: String, f: Follow, filter: MediaFilter, out: FlowCollector<BrainEvent>) {
        val c = open(l, "/v1/runs/$runId/events?last_seq=${f.seq}", "GET", 120_000)
        // «Остановить» — рвём соединение: блокирующее чтение иначе ждёт сервер до таймаута.
        val h = currentCoroutineContext()[Job]?.invokeOnCompletion { c.disconnect() }
        try {
            val code = c.responseCode
            if (code != 200) throw httpError(l, code, c.errorStream?.bufferedReader()?.readText().orEmpty())
            c.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    currentCoroutineContext().ensureActive()
                    if (!line.startsWith("data:")) continue
                    val obj = runCatching { json.parseToJsonElement(line.removePrefix("data:").trim()).jsonObject }.getOrNull() ?: continue
                    obj["seq"]?.jsonPrimitive?.intOrNull?.let { f.seq = it }
                    when (obj.str("event")) {
                        "tool.started" -> {
                            val tool = obj.str("tool").orEmpty()
                            if (tool != "todo_list" && tool != "todo") out.emit(step(tool, obj.str("preview")))
                        }
                        "message.delta" -> obj.str("delta")?.let { if (it.isNotEmpty()) filter.feed(it) }
                        // Комментарий между шагами: в ответ он не идёт — уходит под «Ход» (Conversation), ответ продолжает новый сегмент.
                        // kind=reply — сказанный сразу ответ: он остаётся репликой, следующий текст — новая.
                        "message.interim" -> {
                            val text = obj.str("text")
                            val shown = obj["already_streamed"]?.jsonPrimitive?.contentOrNull == "true"
                            // «Ход ответа» включён — комментарий агента уходит под строку хода; выключен — остаётся в ответе, как всегда.
                            if (App.instance.conversation.state.value.settings.stepsRow) out.emit(BrainEvent.Interim(text?.takeIf { it.isNotBlank() && !shown }, reply = obj.str("kind") == "reply"))
                            else if (!shown) text?.let { filter.feed(it.trimEnd() + "\n\n") }
                        }
                        "approval.request" -> out.emit(ask(l, obj))
                        "run.completed", "run.failed", "run.cancelled" -> { finish(l, modeId, obj, f, filter, out); return }
                        else -> Unit
                    }
                    out.emit(BrainEvent.Run(runId, f.seq))
                }
            }
        } finally { h?.dispose(); c.disconnect() }
    }

    /** Итог задачи: сессию запомнить, недопоказанный текст (если поток прервался) — дописать, файлы — скачать. */
    private suspend fun finish(l: HermesLink, modeId: String, st: JsonObject, f: Follow, filter: MediaFilter, out: FlowCollector<BrainEvent>) {
        f.done = true
        st.str("session_id")?.takeIf { it.isNotBlank() }?.let { saveSession(modeId, it) }
        val status = st.str("status") ?: st.str("event")?.removePrefix("run.")
        val output = st.str("output").orEmpty()
        if (f.text.isEmpty() && output.isNotBlank()) filter.feed(output)
        filter.finish()
        for (m in f.media) out.emit(fetch(l, m))
        // Ошибки провайдера Hermes присылает обычным ответом — узнаём по словарю и показываем красной плашкой.
        val provider = providerError(f.text.toString())
        when {
            provider != null -> out.emit(provider)
            status == "failed" -> out.emit(BrainEvent.Error(tr(R.string.hermes_err_turn, st.str("error") ?: tr(R.string.brain_error_head)), ErrorKind.OTHER))
        }
        if (f.text.isNotBlank() && provider == null) out.emit(BrainEvent.History(ChatMsg("assistant", f.text.toString())))
        out.emit(BrainEvent.MessageEnd)
    }

    /**
     * Ответ, который на деле — ошибка сервиса модели (gateway/run.py: _PROVIDER_ERROR_REPLIES, _CONTEXT_OVERFLOW_REPLY и «сырые»
     * ошибки API). Известное — по-русски, незнакомое с признаками ошибки — исходным текстом, но красным. Обычный ответ — null.
     */
    private fun providerError(text: String): BrainEvent.Error? {
        val t = text.trim()
        if (t.isEmpty() || t.length > 700) return null
        val low = t.lowercase()
        fun e(res: Int, kind: ErrorKind = ErrorKind.OTHER) = BrainEvent.Error(tr(res), kind, dropAnswer = true)
        return when {
            "grown too long for me to read" in low -> e(R.string.conv_too_long_p, ErrorKind.CONTEXT)
            "ai model service is rate-limiting" in low || "usage limit is reached" in low || "temporarily overloaded" in low ->
                e(R.string.hermes_prov_rate, ErrorKind.RATE)
            "sign-in to the ai model service failed" in low -> e(R.string.hermes_prov_auth)
            "ai model service rejected" in low -> e(R.string.hermes_prov_rejected)
            "connection to the ai model service was interrupted" in low || "isn't reachable right now" in low ||
                "could not reach the ai model service" in low || "ai model service kept failing" in low -> e(R.string.hermes_prov_down, ErrorKind.NETWORK)
            PROVIDER_RAW.containsMatchIn(t) -> BrainEvent.Error(t, ErrorKind.OTHER, dropAnswer = true)
            else -> null
        }
    }

    /**
     * Файл для Hermes: API Hermes документы не принимает, поэтому — PUT в приёмник за нашим Caddy (/valet/upload, тот же ключ
     * телефона, server/host/valet-upload.py); в ответ — путь внутри Hermes, его и пишем в реплике.
     */
    fun upload(l: HermesLink, file: File, name: String): Result<String> = runCatching {
        val c = URL(l.url.trimEnd('/') + "/valet/upload/" + Uri.encode(name)).openConnection() as HttpURLConnection
        c.requestMethod = "PUT"; c.instanceFollowRedirects = false; c.connectTimeout = 15_000; c.readTimeout = 120_000; c.doOutput = true
        c.setRequestProperty("Authorization", "Bearer ${l.token}")
        c.setFixedLengthStreamingMode(file.length())
        try {
            c.outputStream.use { o -> file.inputStream().use { it.copyTo(o) } }
            when (val code = c.responseCode) {
                200 -> json.parseToJsonElement(c.inputStream.bufferedReader().readText()).jsonObject.str("path") ?: error("no path")
                413 -> error(tr(R.string.hermes_file_too_big))
                401 -> error(tr(R.string.hermes_err_auth))
                else -> error("HTTP $code")
            }
        } finally { c.disconnect() }
    }

    /** `approval.request`: команда и причина — как прислал сервер, варианты — его список. */
    private fun ask(l: HermesLink, obj: JsonObject): BrainEvent.Ask {
        val runId = obj.str("run_id").orEmpty()
        val requestId = obj.str("request_id")
        val command = obj.str("command").orEmpty()
        val why = obj.str("description").orEmpty()
        val choices = (obj["choices"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty().ifEmpty { listOf("once", "deny") }
        val labels = choices.map { it to when (it) {
            "once" -> tr(R.string.hermes_ask_once); "session" -> tr(R.string.hermes_ask_session); "always" -> tr(R.string.hermes_ask_always); else -> tr(R.string.hermes_ask_deny)
        } }
        return BrainEvent.Ask(title = command.ifBlank { tr(R.string.hermes_asks) }, text = why, choices = labels.map { (k, v) -> v to k }) { choice ->
            withContext(Dispatchers.IO) {
                runCatching {
                    val c = open(l, "/v1/runs/$runId/approval", "POST", 30_000)
                    try {
                        c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
                        c.outputStream.use { it.write(buildJsonObject { put("choice", choice); if (requestId != null) put("request_id", requestId) }.toString().toByteArray()) }
                        c.responseCode in 200..299
                    } finally { c.disconnect() }
                }.getOrDefault(false)
            }
        }
    }

    /**
     * Файл от мозга: доставляется только из папки `valet-out` дома Hermes — её отдаёт Caddy по `/valet/files/<имя>` тем же ключом
     * телефона (server/host/Caddyfile). Остальные пути остаются на сервере, честно говорим об этом.
     */
    private fun fetch(l: HermesLink, serverPath: String): BrainEvent.Attachment {
        val path = serverPath.trim().trim('"', '\'', '`', '<', '>').trimEnd('.', ',', ')')
        val name = path.substringAfterLast('/')
        val image = name.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "gif", "webp")
        if (!path.contains("/valet-out/")) return BrainEvent.Attachment(name, null, image, tr(R.string.hermes_file_server_only, path))
        val out = File(files.apply { mkdirs() }, "${System.currentTimeMillis()}_$name")
        return runCatching {
            val c = open(l, "/valet/files/" + Uri.encode(name), "GET", 120_000)
            try {
                if (c.responseCode != 200) throw HermesError("${c.responseCode}", ErrorKind.OTHER)
                c.inputStream.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            } finally { c.disconnect() }
            BrainEvent.Attachment(name, out.absolutePath, image)
        }.getOrElse { e -> out.delete(); BrainEvent.Attachment(name, null, image, tr(R.string.hermes_file_failed) + " (" + (e.message ?: "") + ")") }
    }

    /**
     * Шаг инструмента Hermes: класс — по имени ([StepKinds.hermes]), название — по классу, с сутью вызова из превью (сервер присылает
     * аргументы JSON): запрос поиска, адрес страницы, команда, путь. Незнакомый инструмент — не JSON и не английское имя, а предмет
     * действия: строковые значения аргументов («Гостиная · свет»); если их нет — «Работает: имя инструмента словами».
     */
    private fun step(tool: String, preview: String?): BrainEvent.Step {
        val kind = StepKinds.hermes(tool)
        val code = tool == "execute_code" || tool == "code_run"
        val label = when (kind) {
            StepKind.SEARCH -> tr(R.string.hermes_step_search)
            StepKind.PAGE -> tr(R.string.hermes_step_read_page)
            StepKind.TERMINAL -> if (code) tr(R.string.hermes_step_code) else tr(R.string.hermes_step_terminal)
            StepKind.FILE -> tr(R.string.hermes_step_read_file)
            StepKind.EDIT -> tr(R.string.hermes_step_write_file)
            StepKind.MEMORY -> tr(R.string.hermes_step_memory)
            StepKind.VISION -> tr(R.string.hermes_step_vision)
            StepKind.MESSAGE -> tr(R.string.hermes_step_message)
            StepKind.DELEGATE -> if (tool == "delegate_task") tr(R.string.hermes_step_delegate) else tr(R.string.hermes_step_skill)
            StepKind.CRON -> tr(R.string.hermes_step_cron)
            else -> return BrainEvent.Step(StepKinds.values(preview) ?: tr(R.string.hermes_step_generic, StepKinds.toolName(tool)), phone = false)
        }
        val detail = when (kind) {
            StepKind.SEARCH -> StepKinds.arg(preview, "query", "q")
            StepKind.PAGE -> StepKinds.pages(preview)
            StepKind.TERMINAL -> if (code) null else StepKinds.arg(preview, "command", "cmd", max = 50)
            StepKind.FILE -> StepKinds.arg(preview, "path", "file", "pattern", "directory", "dir", max = 48, tail = true)
            StepKind.EDIT -> StepKinds.arg(preview, "path", "file", max = 48, tail = true)
            StepKind.MESSAGE -> StepKinds.arg(preview, "to", "chat", "chat_id", "peer", max = 40)
            StepKind.DELEGATE -> StepKinds.arg(preview, "skill", "name", "task", max = 40)
            StepKind.CRON -> StepKinds.arg(preview, "text", "prompt", "task", "title")
            else -> null
        }
        return BrainEvent.Step(if (detail == null) label else "$label: $detail", phone = false, kind = kind)
    }

    /** Проверка подключения: `GET /v1/models` ключом телефона — отвечает Hermes и за сколько (страница «Hermes», ссылка-приглашение). */
    fun check(l: HermesLink): CheckResult {
        if (!l.url.startsWith("https://") && !(debuggable && l.url.startsWith("http://"))) return CheckResult(false, tr(R.string.hermes_check_https))
        return runCatching {
            val c = open(l, "/v1/models", "GET", 15_000)
            val t0 = System.currentTimeMillis()
            val code: Int; val ok: Boolean
            try {
                code = c.responseCode
                ok = code == 200 && c.inputStream.bufferedReader().readText().contains("hermes-agent")
            } finally { c.disconnect() }
            val ms = System.currentTimeMillis() - t0
            when {
                ok -> CheckResult(true, tr(R.string.brain_check_ok, "%.1f".format(ms / 1000.0).replace('.', ',')))
                code == 401 || code == 403 -> CheckResult(false, tr(R.string.hermes_check_auth))
                code == 404 || code == 200 -> CheckResult(false, tr(R.string.hermes_check_404))
                else -> CheckResult(false, tr(R.string.hermes_check_http, code))
            }
        }.getOrElse { e ->
            CheckResult(false, if (e is SSLException) tr(R.string.hermes_check_tls) else tr(R.string.hermes_check_net))
        }
    }

    companion object {
        /** Отладочная сборка может ходить по http на эмуляторный хост (10.0.2.2 → SSH-туннель на Mac); выпускная — только https. */
        var debuggable = false

        fun host(url: String) = url.removePrefix("https://").removePrefix("http://").trimEnd('/')

        /**
         * Ссылка-приглашение — какой бы страница её ни выдала: `…://connect?url=https://…&token=…` (схема у страницы своя: у комплекта
         * из server/ — valet, у другого бота — его собственная) или та же страница как адрес `https://…/…/connect#<ключ>`.
         * Возвращает адрес и ключ или null.
         */
        fun parseInvite(text: String): HermesLink? = invite(text)

        /** Сам разбор — без Android-классов, чтобы проверять тестом ([InviteTest]). */
        internal fun invite(text: String): HermesLink? {
            val t = text.trim()
            val schemeEnd = t.indexOf("://")
            if (schemeEnd <= 0) return null
            val scheme = t.substring(0, schemeEnd).lowercase()
            val rest = t.substring(schemeEnd + 3)
            val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, authorityEnd)
            // Адрес с «имя@хост» показывался бы как чужой сервер: такие ссылки не принимаем.
            if (authority.isEmpty() || authority.contains('@')) return null
            val tail = rest.substring(authorityEnd)
            fun String.decode() = runCatching { URLDecoder.decode(this, "UTF-8") }.getOrDefault(this)
            fun query(q: String) = q.substringAfter('?', "").substringBefore('#').split('&').filter { it.contains('=') }
                .associate { it.substringBefore('=').decode() to it.substringAfter('=').decode() }
            if (scheme != "http" && scheme != "https" && authority == "connect") {
                val q = query(tail)
                val url = q["url"]?.trim()?.trimEnd('/'); val tok = q["token"]?.trim()
                if (!url.isNullOrBlank() && !tok.isNullOrBlank() && !USER_INFO.containsMatchIn(url)) return HermesLink(url, tok)
            }
            if (scheme == "http" || scheme == "https") {
                val fragment = t.substringAfter('#', "").trim().replace("+", "%2B").decode()   // в «#» плюс — это плюс, а не пробел
                val path = tail.substringBefore('?').substringBefore('#')
                if (path.endsWith("/connect") && fragment.isNotBlank()) return HermesLink("$scheme://$authority", fragment)
            }
            return null
        }

        /** «имя@» между схемой и следующим «/». */
        private val USER_INFO = Regex("^[A-Za-z][A-Za-z0-9+.-]*://[^/]*@")
    }
}

private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull

/** Начало «сырой» ошибки API, как её узнаёт сам Hermes (gateway/run.py, _PROVIDER_ERROR_MARKERS) — с начала строки. */
private val PROVIDER_RAW = Regex("""(?im)^\W*(api\s+(call\s+)?failed|provider\s+authentication\s+failed|non-retryable\s+error|rate\s+limited\s+after\s+\d+\s+retries|error\s+code\s*:|incorrect\s+api\s+key|invalid\s+api\s+key)""")

/**
 * Построчный фильтр потока: строки `MEDIA:/путь` уходят в [onMedia], остальное — в [onText] как есть. Хвост без перевода
 * строки отдаётся сразу, если уже не может оказаться началом тега.
 */
internal class MediaFilter(private val onText: suspend (String) -> Unit, private val onMedia: (String) -> Unit) {
    private val buf = StringBuilder()

    suspend fun feed(s: String) { buf.append(s); drain(end = false) }
    suspend fun finish() = drain(end = true)

    private suspend fun drain(end: Boolean) {
        while (true) {
            val nl = buf.indexOf("\n")
            if (nl < 0) break
            val line = buf.substring(0, nl + 1); buf.delete(0, nl + 1)
            line(line)
        }
        if (end) { if (buf.isNotEmpty()) line(buf.toString()); buf.clear(); return }
        val tail = buf.toString(); val t = tail.trimStart()
        if (t.isEmpty() || "MEDIA:".startsWith(t) || t.startsWith("MEDIA:")) return
        buf.clear(); onText(tail)
    }

    private suspend fun line(line: String) {
        val t = line.trim()
        if (t.startsWith("MEDIA:")) onMedia(t.removePrefix("MEDIA:")) else onText(line)
    }
}
