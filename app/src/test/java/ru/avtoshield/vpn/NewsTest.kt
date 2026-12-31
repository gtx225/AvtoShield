package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.engine.News
import ru.avtoshield.vpn.ui.stories.NewsLine
import ru.avtoshield.vpn.ui.stories.Scene
import ru.avtoshield.vpn.ui.stories.storiesCount
import java.io.File

class NewsTest {
    @Test fun `every point has a short title and a text`() {
        val lines = News.points(File("src/main/res/raw/news.txt").readText()).map(NewsLine::of)
        assertTrue(lines.isNotEmpty() && lines.all { it.title.length <= 30 && it.text.isNotBlank() })
    }

    @Test fun `the picture is found by the words`() = assertEquals(
        listOf(Scene.CALM, Scene.ADDRESS, Scene.SPEED),
        listOf("VPN чинит себя сам. Он включится снова.", "Соцсети. Открываются.", "Игры и звонки. Они идут в обход.").map { NewsLine.of(it).scene })

    @Test fun `a point without a title is shown whole`() =
        assertEquals("", NewsLine.of("Серверы проверяются быстрее, и рабочий находится сразу после смены сети, даже ночью").text)

    @Test fun `the news can be watched again for two days`() {
        val hour = 3600_000L
        assertTrue(News.isRecent(100 * hour, 100 * hour) && News.isRecent(100 * hour, 147 * hour))
        assertTrue(!News.isRecent(100 * hour, 148 * hour) && !News.isRecent(100 * hour, 99 * hour) && !News.isRecent(0, 1000 * hour))
    }

    @Test fun `stories are counted in Russian`() = assertEquals(
        listOf("Коротко", "2 истории", "5 историй", "11 историй", "21 история", "22 истории"),
        listOf(1, 2, 5, 11, 21, 22).map { storiesCount(it).substringBefore(" о ") })
}
