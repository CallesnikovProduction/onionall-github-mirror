package dev.onionall.brawler.research

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure offline preparation of the owner's separate TR200 thematic CSV campaign.
 * The original technical R200 manifest is never loaded, overwritten or dispatched.
 * Strict CSV records round-trip as UTF-8 data; all 200 existing TR200 identities
 * remain intact. Unsupported comparative/project/book intents are explicitly
 * narrowed to the existing documentation intake and retain their original rubric.
 * No transport, archive, executor, approval or filesystem collaborator is available.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
object R200CampaignPreparation {
    const val MAX_CSV_BYTES = 256 * 1024
    private val json = ObjectMapper()
    private val columns = listOf("objective_id", "theme", "query", "intent", "expected_evidence", "source_policy", "download_policy")
    private val expectedIds = (1..200).map { "TR200-${it.toString().padStart(3, '0')}" }.toSet()
    private val suggested = setOf("DOCUMENTATION", "PUBLIC_DISCUSSION", "COMPARATIVE", "PROJECT", "BOOK_PUBLICATION")
    private val nativeIntents = setOf("DOCUMENTATION", "PUBLIC_DISCUSSION")

    /** Produces a schema-valid proposal and separate rubric, never authorization or research output. */
    @JvmStatic
    fun prepare(csv: ByteArray, campaignId: String): Map<String, Any?> {
        require(campaignId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) &&
            campaignId != "technical-research-r200") { "Require a separate thematic campaign identity" }
        require(csv.size in 1..MAX_CSV_BYTES) { "CSV input limited to 256 KiB" }
        val text = try { UTF_8.newDecoder().decode(ByteBuffer.wrap(csv)).toString().removePrefix("\uFEFF") }
        catch (_: CharacterCodingException) { throw IllegalArgumentException("CSV input must be UTF-8") }
        val records = parse(text)
        require(records.size == 201 && records.first() == columns && records.all { it.size == columns.size }) {
            "Require the exact seven-column header and 200 objectives"
        }
        val rows = records.drop(1)
        require(rows.map { it[0] }.toSet() == expectedIds && rows.map { it[0] }.distinct().size == 200) {
            "Require the exact unique TR200 objective identity set"
        }
        rows.forEach { row ->
            require(row[1].isNotBlank() && row[1] == row[1].trim() && row[1].length <= 160 && row[1].none { it.isISOControl() }) { "Invalid theme" }
            require(row[2].isNotBlank() && row[2].length <= 256 && row[2].none { it.isISOControl() }) { "Invalid objective query" }
            require(row[3] in suggested) { "Unsupported suggested intent" }
            require(row[4].isNotBlank() && row[4].length <= 2048 && row[4].none { it.isISOControl() && it != '\r' && it != '\n' }) { "Invalid evidence rubric" }
            require(row[5] == "EXPLICIT_APPROVED_PUBLIC_READ_ONLY" && row[6] == "DISCOVER_ONLY") { "Explicit read-only source and discover-only policies required" }
        }
        val queries = rows.map { it[2].trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT) }
        require(queries.distinct().size == 200) { "Require unique objective questions" }
        val themes = rows.groupingBy { it[1] }.eachCount()
        require(themes.size == 20 && themes.values.all { it == 10 }) { "Require twenty themes of ten objectives" }
        // Quoting/line-ending normalization is allowed; record values, order and Unicode must survive.
        val canonicalCsv = records.joinToString("\r\n", postfix = "\r\n") { record ->
            record.joinToString(",") { "\"" + it.replace("\"", "\"\"") + "\"" }
        }
        require(parse(canonicalCsv) == records && UTF_8.newEncoder().canEncode(canonicalCsv)) { "CSV record round-trip failed" }
        val budget = mapOf("depth" to 1, "pagesPerSeed" to 1, "globalPages" to 1,
            "totalSeconds" to 240, "sliceSeconds" to 30, "requestTimeoutMs" to 5000)
        val objectives = rows.map { row ->
            val forum = row[3] == "PUBLIC_DISCUSSION"
            mapOf("id" to row[0], "query" to row[2], "intent" to if (forum) "FORUM_RESEARCH" else "DOCUMENTATION_RESEARCH",
                "requirements" to mapOf("sourceTypes" to listOf(if (forum) "FORUM" else "DOCUMENTATION"),
                    "extract" to if (forum) listOf("TEXT", "POSTS", "QUOTATIONS") else listOf("TEXT", "QUOTATIONS")),
                "sourcePolicy" to "approved-sources", "downloadPolicy" to "DISCOVER_ONLY", "budget" to budget)
        }
        val manifest = mapOf("batchId" to campaignId, "executionProfile" to "bounded-research", "objectives" to objectives)
        val manifestBytes = json.writeValueAsBytes(manifest)
        require(manifestBytes.size <= ResearchBatchValidation.MAX_BYTES) { "Adapted manifest exceeds existing batch limit" }
        val validation = ResearchBatchValidation.validate(manifestBytes)
        require(validation["valid"] == true) { "Adapted manifest rejected by existing batch schema" }
        val hash = MessageDigest.getInstance("SHA-256").digest(csv).joinToString("") { "%02x".format(it) }
        val rubric = rows.map { row ->
            mapOf("id" to row[0], "theme" to row[1], "query" to row[2], "suggested_intent" to row[3],
                "expected_evidence" to row[4], "original_source_policy" to row[5], "download_policy" to row[6],
                "schema_intent" to if (row[3] == "PUBLIC_DISCUSSION") "FORUM_RESEARCH" else "DOCUMENTATION_RESEARCH",
                "semantics_full_supported" to (row[3] in nativeIntents),
                "adaptation" to if (row[3] in nativeIntents) "EXISTING_INTAKE_MAPPING" else "NARROWED_TO_DOCUMENTATION_EVIDENCE_ONLY")
        }
        val narrowed = rows.count { it[3] !in nativeIntents }
        return mapOf("schema_version" to 1, "campaign_id" to campaignId, "status" to if (narrowed > 0) "PARTIAL" else "VALIDATED_SCHEMA_ONLY",
            "stage_a_status" to if (narrowed > 0) "PARTIAL" else "VALIDATED_SCHEMA_ONLY", "batch_schema_status" to "VALID",
            "dry_run" to true, "execution" to "NOT_STARTED", "source_approval" to "NOT_GRANTED",
            "network_requests" to 0, "crawl_starts" to 0, "download_requests" to 0, "persistent_writes" to 0,
            "side_effect_contract" to "PURE_IN_MEMORY_ADAPTER_NO_IO_COLLABORATORS", "input_sha256" to hash,
            "input_bytes" to csv.size, "input_encoding" to "UTF-8", "csv_record_roundtrip_verified" to true,
            "objective_count" to rows.size, "themes" to themes, "suggested_intent_counts" to rows.groupingBy { it[3] }.eachCount(),
            "native_intake_objectives" to (200 - narrowed), "narrowed_objectives" to narrowed,
            "semantics_full_supported" to (narrowed == 0), "campaign_aggregate_pages_proposed" to 200,
            "aggregate_budget_approved" to false, "shared_budget_validation" to "NOT_EXPRESSIBLE_WITH_CURRENT_MAX_100",
            "automatic_partitioning" to false, "partition_option" to "Two separately approved batches of at most 100 objectives; not created or executed",
            "live_objectives_executed" to 0, "live_status" to "NOT_RUN_NO_EXACT_APPROVED_SOURCES",
            "manifest" to manifest, "manifest_bytes" to manifestBytes.size, "validation" to validation,
            "rubric" to mapOf("campaign_id" to campaignId, "input_csv_sha256" to hash, "objectives" to rubric))
    }

    /** Bounded RFC4180 quoting, escaped quotes, CRLF/LF records and quoted newlines. No guessing dialects. */
    private fun parse(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val fields = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var afterQuote = false
        var index = 0
        fun endField() {
            require(fields.size < 7) { "CSV column limit exceeded" }
            fields += field.toString(); field.setLength(0); afterQuote = false
        }
        fun endRow() {
            endField(); require(rows.size < 201) { "CSV record limit exceeded" }
            rows += fields.toList(); fields.clear()
        }
        while (index < text.length) {
            val char = text[index]
            if (quoted) {
                if (char == '"') {
                    if (index + 1 < text.length && text[index + 1] == '"') { field.append('"'); index++ }
                    else { quoted = false; afterQuote = true }
                } else field.append(char)
            } else when (char) {
                ',' -> endField()
                '\n' -> endRow()
                '\r' -> { require(index + 1 < text.length && text[index + 1] == '\n') { "Invalid CSV record separator" }; index++; endRow() }
                '"' -> { require(field.isEmpty() && !afterQuote) { "Unexpected CSV quote" }; quoted = true }
                else -> { require(!afterQuote) { "Unexpected content after CSV quote" }; field.append(char) }
            }
            require(field.length <= 2048) { "CSV field limit exceeded" }
            index++
        }
        require(!quoted) { "Unterminated CSV quoted field" }
        if (fields.isNotEmpty() || field.isNotEmpty() || afterQuote) endRow()
        return rows
    }
}
