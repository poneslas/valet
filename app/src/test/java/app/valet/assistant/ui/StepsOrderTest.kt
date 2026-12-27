package app.valet.assistant.ui

import app.valet.assistant.core.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Test

/** «Ход»: комментарии агента встают между шагами там, где были написаны. */
class StepsOrderTest {
    @Test fun notesSitBetweenSteps() {
        val s = FeedItem.Steps(1, titles = listOf("Ищу: погода", "Читаю страницу"), running = false,
            notes = listOf(FeedItem.StepNote(0, "сначала посмотрю"), FeedItem.StepNote(1, "нашёл, читаю"), FeedItem.StepNote(2, "итог")))
        assertEquals(listOf(
            StepEntry.Note("сначала посмотрю"), StepEntry.Tool("Ищу: погода"),
            StepEntry.Note("нашёл, читаю"), StepEntry.Tool("Читаю страницу"),
            StepEntry.Note("итог"),
        ), s.ordered())
    }

    @Test fun stepsOnly() {
        assertEquals(listOf(StepEntry.Tool("a"), StepEntry.Tool("b")), FeedItem.Steps(1, listOf("a", "b"), running = true).ordered())
    }
}
