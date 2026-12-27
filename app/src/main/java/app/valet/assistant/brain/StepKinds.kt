package app.valet.assistant.brain

import app.valet.assistant.core.FeedItem.StepKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Шаг «Хода»: класс действия по имени инструмента и суть вызова из превью — каким его прислал сервер (Hermes и боты под его
 * протокол присылают JSON аргументов, обрезанный до сотни знаков). Чистый разбор, без Android — проверяется тестом ([StepKindsTest]).
 */
object StepKinds {
    private val json = Json { ignoreUnknownKeys = true }

    /** Пара «"ключ": "значение"» в обрезанном JSON: значение — с экранированными внутри кавычками. */
    private val PAIR = Regex(""""([^"\\]+)"\s*:\s*"((?:[^"\\]|\\.)*)"""")

    /** Класс инструмента Hermes-подобного сервера; незнакомый — [StepKind.OTHER]. */
    fun hermes(tool: String): StepKind = when {
        tool.startsWith("web_search") || tool == "x_search" -> StepKind.SEARCH
        tool.startsWith("web_extract") || tool == "web_fetch" || tool.startsWith("browser") -> StepKind.PAGE
        tool == "terminal" || tool == "process" || tool == "execute_code" || tool == "code_run" -> StepKind.TERMINAL
        tool == "read_file" || tool == "fs_read" || tool == "search_files" || tool == "fs_grep" || tool == "list_dir" || tool == "fs_ls" -> StepKind.FILE
        tool == "write_file" || tool == "fs_write" || tool == "patch" || tool == "edit_file" -> StepKind.EDIT
        tool == "memory" || tool == "save_memory" || tool == "session_search" -> StepKind.MEMORY
        tool.startsWith("vision") -> StepKind.VISION
        tool == "send_message" -> StepKind.MESSAGE
        tool == "delegate_task" || tool.startsWith("skill") -> StepKind.DELEGATE
        tool.startsWith("cron") || tool == "schedule" || tool.startsWith("reminder") -> StepKind.CRON
        else -> StepKind.OTHER
    }

    /** Класс команды телефона (инструменты ApiBrain); незнакомая — [StepKind.OTHER]. */
    fun phone(tool: String): StepKind = when (tool) {
        "alarm_set", "alarm_dismiss", "alarm_next" -> StepKind.ALARM
        "timer_set", "timer_stop" -> StepKind.TIMER
        "calendar_add", "calendar_query", "calendar_delete" -> StepKind.CRON
        "torch_set", "ringer_set", "dnd_set", "settings_open" -> StepKind.DEVICE
        "music_play" -> StepKind.MEDIA
        "location_get" -> StepKind.PLACE
        "web_read" -> StepKind.PAGE
        "youtube_search", "web_search" -> StepKind.SEARCH
        "mail_search", "gmail_search", "gmail_read", "gmail_draft" -> StepKind.MAIL
        "chat_open" -> StepKind.CHAT
        "message_draft" -> StepKind.MESSAGE
        "app_open", "app_list" -> StepKind.APP
        "call_dial" -> StepKind.CALL
        "photos_search", "photos_cloud_search" -> StepKind.PHOTOS
        "cam_list", "cam_view", "cam_snapshot", "cam_clip", "cam_events", "cam_balance", "cam_move" -> StepKind.CAMERA
        else -> StepKind.OTHER
    }

    /** Строковый аргумент — первый из [keys] с непустым значением, одной строкой не длиннее [max]; длиннее — «…» в конце, а у пути ([tail]) — в начале: важно имя файла. Нет — null. */
    fun arg(preview: String?, vararg keys: String, max: Int = 60, tail: Boolean = false): String? {
        val args = strings(preview)
        for (k in keys) args.firstOrNull { it.first == k && it.second.isNotBlank() }?.let { return clip(it.second, max, tail) }
        return null
    }

    /**
     * Суть незнакомого вызова — строковые значения аргументов через «·», не больше трёх и [max] знаков: не ключи и не JSON,
     * а предмет действия — «Гостиная · свет». Нет строк — null.
     */
    fun values(preview: String?, max: Int = 60): String? {
        val v = strings(preview).map { it.second.trim() }.filter { it.isNotEmpty() }.distinct().take(3)
        return clip(v.joinToString(" · "), max).takeIf { it.isNotEmpty() }
    }

    /** Адреса из аргумента (`url`, `urls`, список через запятую, точку с запятой или пробел): первый без схемы и «www.», обрезанный с конца; остальные — счётчиком «+N». */
    fun pages(preview: String?): String? {
        val raw = arg(preview, "url", "urls", "link", "src", max = 400) ?: return null
        val list = raw.split(',', ';', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        val first = clip(list.firstOrNull()?.removePrefix("https://")?.removePrefix("http://")?.removePrefix("www.")?.trimEnd('/')?.trim().orEmpty(), 48).takeIf { it.isNotEmpty() } ?: return null
        return first + if (list.size > 1) " +${list.size - 1}" else ""
    }

    /** Имя незнакомого инструмента словами: `home_light_set` → `home light set`. */
    fun toolName(tool: String): String = tool.trim().replace('_', ' ').replace(Regex("\\s+"), " ")

    /** Одна строка не длиннее [max]; длиннее — «…» в конце или ([tail]) в начале. */
    fun clip(s: String, max: Int, tail: Boolean = false): String {
        val one = s.trim().replace(Regex("\\s+"), " ")
        if (one.length <= max) return one
        return if (tail) "…" + one.takeLast(max - 1) else one.take(max - 1) + "…"
    }

    /**
     * Строковые поля аргументов по порядку. Полный JSON-объект — разбором (список строк — одним значением через запятую);
     * объект, обрезанный сервером (нет закрывающей скобки), — парами «"ключ": "значение"», как они есть. Числа и флаги не берём:
     * без ключа они ничего не говорят.
     */
    private fun strings(preview: String?): List<Pair<String, String>> {
        val t = preview?.trim().orEmpty()
        if (t.isEmpty()) return emptyList()
        runCatching { json.parseToJsonElement(t).jsonObject }.getOrNull()?.let { o ->
            return o.mapNotNull { (k, v) ->
                when (v) {
                    is JsonPrimitive -> if (v.isString) k to v.content else null
                    is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.takeIf { it.isNotEmpty() }?.let { k to it.joinToString(", ") }
                    else -> null
                }
            }
        }
        return PAIR.findAll(t).mapNotNull { m -> runCatching { json.decodeFromString<String>("\"" + m.groupValues[2] + "\"") }.getOrNull()?.let { m.groupValues[1] to it } }.toList()
    }
}
