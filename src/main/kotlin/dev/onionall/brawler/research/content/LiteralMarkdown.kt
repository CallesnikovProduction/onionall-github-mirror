package dev.onionall.brawler.research.content

/**
 * <b>Вывод недоверенного текста как единого литерального Markdown-блока.</b>
 *
 * <p>Общий для сохранённых документов и исследовательских отчётов.
 * Разделитель длиннее любой серии обратных кавычек во входном тексте.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
internal object LiteralMarkdown {
    fun fencedText(text: String): String {
        val width = maxOf(3, (Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0) + 1)
        val fence = "`".repeat(width)
        return "$fence\n$text\n$fence"
    }
}
