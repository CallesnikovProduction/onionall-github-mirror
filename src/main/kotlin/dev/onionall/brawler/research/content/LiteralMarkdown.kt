package dev.onionall.brawler.research.content

/**
 * **Вывод недоверенного текста как единого литерального Markdown-блока.**
 *
 * Общий для сохранённых документов и исследовательских отчётов.
 * Разделитель длиннее любой серии обратных кавычек во входном тексте.
 * Выбирает разделитель для переданного текста; не интерпретирует разметку.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
internal object LiteralMarkdown {
    /**
     * **Текст в блоке с безопасным разделителем.**
     *
     * Выбирает ограждение длиннее любой цепочки обратных кавычек в тексте.
     *
     * @param text текст записи
     * @return текст с ограждением, не встречающимся в содержимом
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    fun fencedText(text: String): String {
        val width = maxOf(3, (Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0) + 1)
        val fence = "`".repeat(width)
        return "$fence\n$text\n$fence"
    }
}
