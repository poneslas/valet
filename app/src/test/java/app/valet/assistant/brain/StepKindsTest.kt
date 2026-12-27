package app.valet.assistant.brain

import app.valet.assistant.core.FeedItem.StepKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Шаг «Хода» из события сервера: класс — по инструменту, суть — из аргументов JSON; в названии — предмет действия, а не JSON. */
class StepKindsTest {
    @Test fun hermesToolsByClass() {
        assertEquals(StepKind.SEARCH, StepKinds.hermes("web_search")); assertEquals(StepKind.SEARCH, StepKinds.hermes("web_search_zai"))
        assertEquals(StepKind.PAGE, StepKinds.hermes("web_extract")); assertEquals(StepKind.TERMINAL, StepKinds.hermes("code_run"))
        assertEquals(StepKind.FILE, StepKinds.hermes("fs_read")); assertEquals(StepKind.EDIT, StepKinds.hermes("fs_write"))
        assertEquals(StepKind.CRON, StepKinds.hermes("reminder_create")); assertEquals(StepKind.OTHER, StepKinds.hermes("home_light"))
    }

    @Test fun phoneToolsByClass() {
        assertEquals(StepKind.ALARM, StepKinds.phone("alarm_set")); assertEquals(StepKind.CAMERA, StepKinds.phone("cam_view"))
        assertEquals(StepKind.SEARCH, StepKinds.phone("youtube_search")); assertEquals(StepKind.OTHER, StepKinds.phone("something_new"))
    }

    @Test fun unknownToolShowsItsSubjectNotJson() {
        assertEquals("Гостиная · свет", StepKinds.values("""{"room": "Гостиная", "kind": "свет"}"""))
        assertEquals("home light set", StepKinds.toolName("home_light_set"))
    }

    @Test fun valuesTakeStringsOnly() {
        assertEquals("Кухня", StepKinds.values("""{"room": "Кухня", "on": true, "brightness": 50}"""))
        assertNull(StepKinds.values("""{"on": true}""")); assertNull(StepKinds.values(null)); assertNull(StepKinds.values("{}"))
    }

    /** Сервер обрезает превью — незакрытая строка и скобка не мешают прочитать целые пары. */
    @Test fun valuesFromTruncatedJson() {
        assertEquals("Гостиная · свет", StepKinds.values("""{"room": "Гостиная", "kind": "свет", "note": "очень длинная запи"""))
    }

    @Test fun valuesAreCapped() {
        val v = StepKinds.values("""{"text": "${"а".repeat(100)}"}""")!!
        assertEquals(60, v.length); assertTrue(v.endsWith("…"))
    }

    @Test fun argByKeys() {
        assertEquals("audi q9", StepKinds.arg("""{"query": "audi q9", "limit": 5}""", "query", "q"))
        assertEquals("ls -la", StepKinds.arg("""{"cmd": "ls -la"}""", "command", "cmd"))
        assertNull(StepKinds.arg("""{"limit": 5}""", "query"))
    }

    @Test fun pathKeepsItsName() {
        val p = StepKinds.arg("""{"path": "/home/agent/projects/bot/agent/src/bot_vahter/gateway.py"}""", "path", max = 30, tail = true)!!
        assertEquals(30, p.length); assertTrue(p.startsWith("…")); assertTrue(p.endsWith("gateway.py"))
    }

    @Test fun pageAddressWithoutScheme() {
        assertEquals("audi.com/models/q9", StepKinds.pages("""{"url": "https://www.audi.com/models/q9/"}"""))
        assertEquals("audi.com +2", StepKinds.pages("""{"urls": "https://audi.com, https://bmw.ru/x https://mercedes.de"}"""))
        assertEquals("audi.com +1", StepKinds.pages("""{"urls": ["https://audi.com", "https://bmw.ru"]}"""))
        assertNull(StepKinds.pages("""{"urls": 5}"""))
    }

    @Test fun escapesAreUnescaped() {
        assertEquals("""скажу "привет" и""", StepKinds.values("""{"text": "скажу \"привет\" и \n"}"""))
    }
}
