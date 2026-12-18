package dev.onionall.brawler.archive

import org.apache.stormcrawler.Metadata

/**
 * **Ссылка на конкретную версию в каталоге, а не доказательство её сохранности.**
 *
 * Живёт только в исходном tuple между parser и status bolt. Не является
 * идентификатором попытки или разрешением Frontier. HTML и текст используют
 * разные пространства объектов, поэтому выбор должен быть однозначным.
 *
 * @property pageId идентификатор страницы или документа
 * @property snapshotId идентификатор версии
 * @property digest контрольная сумма содержимого
 * @property documentFormat формат текста или null для HTML
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
internal class ArchiveReceipt private constructor(
    /**
     * **Идентификатор страницы или документа.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    val pageId: String,
    /**
     * **Идентификатор версии.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    val snapshotId: String,
    /**
     * **Контрольная сумма содержимого.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    val digest: String,
    /**
     * **Формат текста или null для HTML.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    val documentFormat: String?
) {
    init {
        require(id.matches(pageId) && id.matches(snapshotId) && hash.matches(digest))
        require(documentFormat == null || documentFormat == "PLAIN_TEXT" || documentFormat == "MARKDOWN")
    }

    /**
     * **Общие параметры и операции типа.**
     *
     * Объединяет объявления на уровне типа ArchiveReceipt; данные отдельных экземпляров здесь не создаются.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    companion object {
        /**
         * **Имя поля идентификатора страницы.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private const val PAGE = "archive.page.id"
        /**
         * **Поле идентификатора документа.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private const val DOCUMENT = "archive.document.id"
        /**
         * **Поле формата документа.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private const val FORMAT = "archive.document.format"
        /**
         * **Поле версии.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private const val SNAPSHOT = "archive.snapshot.id"
        /**
         * **Имя поля контрольной суммы.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private const val HASH = "archive.content.hash"
        /**
         * **Имя поля версии подтверждения.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private const val VERSION = "archive.receipt.version"
        /**
         * **Имя метки успешной записи.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private const val COMMITTED = "archive.committed"
        /**
         * **Имя метки ошибки записи.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private const val FAILED = "archive.write.failed"
        /** **Локальная метка явно обнаруженной отмены до записи.** */
        private const val CANCELLED = "archive.write.cancelled"
        /**
         * **Шаблон идентификатора версии.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private val id = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        /**
         * **Шаблон контрольной суммы.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private val hash = Regex("[0-9a-f]{64}")
        /**
         * **Имена служебных полей.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private val keys = listOf(PAGE, DOCUMENT, FORMAT, SNAPSHOT, HASH, VERSION, COMMITTED, FAILED, CANCELLED)

        /**
         * **Сбрасывает служебные поля до первой проверки нового ответа, в том числе при replay.**
         *
         * @param metadata метаданные
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @JvmStatic
        fun clear(metadata: Metadata) {
            keys.forEach { metadata.remove(it) }
        }

        /**
         * **Ошибка callback не доказывает rollback: при потере ответа commit мог состояться.**
         *
         * @param metadata метаданные
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @JvmStatic
        fun failed(metadata: Metadata) {
            clear(metadata)
            metadata.setValue(FAILED, "true")
        }

        /**
         * **Фиксирует подтверждённую отмену до записи.**
         * @param metadata локальные метаданные parser callback
         */
        @JvmStatic
        fun cancelled(metadata: Metadata) {
            failed(metadata)
            metadata.setValue(CANCELLED, "true")
        }

        /**
         * **Распознаёт однозначную отмену без подтверждения записи.**
         * @param metadata исходные метаданные parser callback
         * @return true при наличии явной метки отмены и отказа
         */
        @JvmStatic
        fun isCancellation(metadata: Metadata): Boolean =
            isFailure(metadata) && metadata.getValues(CANCELLED)?.singleOrNull() == "true"

        /**
         * **Проверка однозначной метки отказа записи.**
         *
         * @param metadata метаданные
         * @return true только при однозначной метке ошибки без подтверждения записи
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @JvmStatic
        fun isFailure(metadata: Metadata): Boolean =
            metadata.getValues(FAILED)?.singleOrNull() == "true" && !metadata.containsKey(COMMITTED)

        /**
         * **Публикует ссылку только после успешного readback и закрытия каталога.**
         *
         * @param metadata метаданные текущего ответа
         * @param archived точная проекция сохранённого снимка
         * @throws IllegalArgumentException при неполной или недопустимой проекции
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @JvmStatic
        fun publish(metadata: Metadata, archived: Map<String, *>) {
            /**
             * **Извлечение поля.**
             *
             * @param key ключ записи
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            fun field(key: String) = requireNotNull(archived[key] as? String)
            val text = archived.containsKey("document_id")
            val receipt = ArchiveReceipt(
                if (text) field("document_id") else field("page_id"),
                field("snapshot_id"),
                field("content_hash"),
                if (text) field("document_format") else null
            )
            metadata.setValue(if (text) DOCUMENT else PAGE, receipt.pageId)
            receipt.documentFormat?.let { metadata.setValue(FORMAT, it) }
            metadata.setValue(SNAPSHOT, receipt.snapshotId)
            metadata.setValue(HASH, receipt.digest)
            metadata.setValue(VERSION, "1")
            metadata.setValue(COMMITTED, "true")
        }

        /**
         * **Проверяет только форму ссылки из исходного tuple.**
         *
         * @param metadata исходные, не отфильтрованные для Frontier поля
         * @return ссылка для обязательной сверки с каталогом и blob
         * @throws IllegalArgumentException при неизвестной версии, конфликте или отсутствии полей
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @JvmStatic
        fun read(metadata: Metadata): ArchiveReceipt {
            /**
             * **Извлечение поля.**
             *
             * @param key ключ записи
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            fun field(key: String) = requireNotNull(metadata.getValues(key)?.singleOrNull())
            require(field(VERSION) == "1" && field(COMMITTED) == "true" && !metadata.containsKey(FAILED) && !metadata.containsKey(CANCELLED))
            val text = metadata.containsKey(DOCUMENT)
            require(text != metadata.containsKey(PAGE) && text == metadata.containsKey(FORMAT))
            return ArchiveReceipt(
                field(if (text) DOCUMENT else PAGE),
                field(SNAPSHOT),
                field(HASH),
                if (text) field(FORMAT) else null
            )
        }
    }
}
