package app.valet.assistant.ui

import app.valet.assistant.core.FeedItem
import app.valet.assistant.core.FeedItem.StepKind
import org.junit.Assert.assertEquals
import org.junit.Test

/** «Ход»: комментарии агента встают между шагами там, где были написаны; класс шага — по индексу, у записанных без класса — OTHER. */
class StepsOrderTest {
    @Test fun notesSitBetweenSteps() {
        val s = FeedItem.Steps(1, titles = listOf("Ищу: погода", "Читаю страницу"), running = false,
            notes = listOf(FeedItem.StepNote(0, "сначала посмотрю"), FeedItem.StepNote(1, "нашёл, читаю"), FeedItem.StepNote(2, "итог")))
        assertEquals(listOf(
            StepEntry.Note("сначала посмотрю"), StepEntry.Tool("Ищу: погода", StepKind.OTHER),
            StepEntry.Note("нашёл, читаю"), StepEntry.Tool("Читаю страницу", StepKind.OTHER),
            StepEntry.Note("итог"),
        ), s.ordered())
    }

    @Test fun stepsOnly() {
        assertEquals(listOf(StepEntry.Tool("a", StepKind.OTHER), StepEntry.Tool("b", StepKind.OTHER)), FeedItem.Steps(1, listOf("a", "b"), running = true).ordered())
    }

    /** Шаг без класса между шагами с классом не сдвигает чужие классы: строка команды телефона — OTHER. */
    @Test fun kindsStayWithTheirSteps() {
        var s = FeedItem.Steps(1, listOf("Ищу"), running = true, kinds = listOf(StepKind.SEARCH))
        s = s.plus("Загружаю снимки")
        s = s.plus("Читаю страницу", StepKind.PAGE)
        assertEquals(listOf(StepKind.SEARCH, StepKind.OTHER, StepKind.PAGE), s.ordered().filterIsInstance<StepEntry.Tool>().map { it.kind })
    }
}
