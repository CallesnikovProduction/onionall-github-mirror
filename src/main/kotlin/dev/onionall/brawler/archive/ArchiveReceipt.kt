package dev.onionall.brawler.archive

import org.apache.stormcrawler.Metadata

/**
 * <b>Ссылка на конкретную версию в каталоге, а не доказательство её сохранности.</b>
 *
 * <p>Живёт только в исходном tuple между parser и status bolt. Не является
 * идентификатором попытки или разрешением Frontier. HTML и текст используют
 * разные пространства объектов, поэтому выбор должен быть однозначным.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
internal class ArchiveReceipt private constructor(
    val pageId: String,
    val snapshotId: String,
    val digest: String,
    val documentFormat: String?
) {
    init {
        require(id.matches(pageId) && id.matches(snapshotId) && hash.matches(digest))
        require(documentFormat == null || documentFormat == "PLAIN_TEXT" || documentFormat == "MARKDOWN")
    }

    companion object {
        private const val PAGE = "archive.page.id"
        private const val DOCUMENT = "archive.document.id"
        private const val FORMAT = "archive.document.format"
        private const val SNAPSHOT = "archive.snapshot.id"
        private const val HASH = "archive.content.hash"
        private const val VERSION = "archive.receipt.version"
        private const val COMMITTED = "archive.committed"
        private const val FAILED = "archive.write.failed"
        private val id = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        private val hash = Regex("[0-9a-f]{64}")
        private val keys = listOf(PAGE, DOCUMENT, FORMAT, SNAPSHOT, HASH, VERSION, COMMITTED, FAILED)

        /** Сбрасывает служебные поля до первой проверки нового ответа, в том числе при replay. */
        @JvmStatic
        fun clear(metadata: Metadata) {
            keys.forEach { metadata.remove(it) }
        }

        /** Ошибка callback не доказывает rollback: при потере ответа commit мог состояться. */
        @JvmStatic
        fun failed(metadata: Metadata) {
            clear(metadata)
            metadata.setValue(FAILED, "true")
        }

        @JvmStatic
        fun isFailure(metadata: Metadata): Boolean =
            metadata.getValues(FAILED)?.singleOrNull() == "true" && !metadata.containsKey(COMMITTED)

        /**
         * <b>Публикует ссылку только после успешного readback и закрытия каталога.</b>
         *
         * @param metadata метаданные текущего ответа
         * @param archived точная проекция сохранённого снимка
         * @throws IllegalArgumentException при неполной или недопустимой проекции
         */
        @JvmStatic
        fun publish(metadata: Metadata, archived: Map<String, *>) {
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
         * <b>Проверяет только форму ссылки из исходного tuple.</b>
         *
         * @param metadata исходные, не отфильтрованные для Frontier поля
         * @return ссылка для обязательной сверки с каталогом и blob
         * @throws IllegalArgumentException при неизвестной версии, конфликте или отсутствии полей
         */
        @JvmStatic
        fun read(metadata: Metadata): ArchiveReceipt {
            fun field(key: String) = requireNotNull(metadata.getValues(key)?.singleOrNull())
            require(field(VERSION) == "1" && field(COMMITTED) == "true" && !metadata.containsKey(FAILED))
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
