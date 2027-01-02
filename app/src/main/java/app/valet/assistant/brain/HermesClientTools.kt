package app.valet.assistant.brain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Инструменты телефона для агента на сервере — расширение runs-API Hermes (docs/agent-protocol.md, «Инструменты телефона»):
 * телефон объявляет функции с задачей (`client_tools`), сервер отдаёт вызов событием `tool.request`, результат уходит
 * `POST /v1/runs/{id}/tool_result`. Чистый разбор, без Android — проверяется тестом ([HermesClientToolsTest]).
 */
internal object HermesClientTools {
    private val json = Json { ignoreUnknownKeys = true }

    /** Сервер принимает `client_tools`: `features.run_client_tools` из `GET /v1/capabilities`. Нет ответа или флага — false. */
    fun supported(capabilitiesJson: String?): Boolean = runCatching {
        (json.parseToJsonElement(capabilitiesJson.orEmpty()).jsonObject["features"] as? JsonObject)?.get("run_client_tools")?.jsonPrimitive?.booleanOrNull == true
    }.getOrDefault(false)

    /**
     * Описания функций телефона в поле `client_tools` задачи — формат `tools` у chat-completions, тот же, что уходит DeepSeek.
     * [dropped] — имена, что сервер уже не принял (тёзки его собственных инструментов): их больше не шлём.
     */
    fun wire(specs: List<ToolSpec>, dropped: Set<String> = emptySet()): JsonArray = buildJsonArray {
        for (s in specs) {
            if (s.name in dropped) continue
            add(buildJsonObject {
                put("type", "function")
                put("function", buildJsonObject {
                    put("name", s.name)
                    put("description", s.description)
                    put("parameters", json.parseToJsonElement(s.parametersJson.ifBlank { """{"type":"object","properties":{}}""" }))
                })
            })
        }
    }

    /** Имена, не принятые сервером, — `client_tools_dropped` из ответа `POST /v1/runs`; поля нет — приняты все. */
    fun dropped(createRunJson: String?): List<String> = runCatching {
        (json.parseToJsonElement(createRunJson.orEmpty()).jsonObject["client_tools_dropped"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
    }.getOrNull().orEmpty()
}
