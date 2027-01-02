package app.valet.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Инструменты телефона для агента на сервере: узнаём, что сервер их принимает, собираем client_tools задачи, читаем, что не принято. */
class HermesClientToolsTest {
    private val caps = """{"object":"hermes.api_server.capabilities","platform":"bot_vahter","features":{"chat_completions":true,"run_submission":true,"run_client_tools":true}}"""
    private val route = ToolSpec("route_open", "Маршрут", """{"type":"object","properties":{"to":{"type":"string"}}}""")
    private fun fn(name: String, description: String, parameters: String) =
        """{"type":"function","function":{"name":"$name","description":"$description","parameters":$parameters}}"""

    @Test fun capabilityFlag() {
        assertTrue(HermesClientTools.supported(caps))
        assertFalse(HermesClientTools.supported(caps.replace("\"run_client_tools\":true", "\"run_client_tools\":false")))
        assertFalse(HermesClientTools.supported(caps.replace(",\"run_client_tools\":true", "")))   // Hermes без расширения
        assertFalse(HermesClientTools.supported("""{"error":{"message":"not found"}}"""))
        assertFalse(HermesClientTools.supported(null)); assertFalse(HermesClientTools.supported("not json"))
    }

    @Test fun wireIsTheChatCompletionsToolFormat() {
        val empty = """{"type":"object","properties":{}}"""
        val wire = HermesClientTools.wire(listOf(route, ToolSpec("timer_set", "Таймер", ""))).toString()
        assertEquals("[" + fn("route_open", "Маршрут", """{"type":"object","properties":{"to":{"type":"string"}}}""") + "," + fn("timer_set", "Таймер", empty) + "]", wire)
    }

    @Test fun namesakesTheServerDidNotTakeAreNotSentAgain() {
        val wire = HermesClientTools.wire(listOf(route, ToolSpec("reminder_list", "Напоминания", "")), setOf("reminder_list")).toString()
        assertEquals("[" + fn("route_open", "Маршрут", """{"type":"object","properties":{"to":{"type":"string"}}}""") + "]", wire)
    }

    @Test fun droppedFromTheRunAnswer() {
        assertEquals(listOf("reminder_list", "reminder_cancel"), HermesClientTools.dropped("""{"run_id":"ab12","session_id":"vahter-x","client_tools_dropped":["reminder_list","reminder_cancel"]}"""))
        assertEquals(emptyList<String>(), HermesClientTools.dropped("""{"run_id":"ab12"}"""))
        assertEquals(emptyList<String>(), HermesClientTools.dropped("garbage"))
    }
}
