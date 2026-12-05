package org.bocw.platform.capture

import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Component
import org.yaml.snakeyaml.Yaml

/** How a scan is sent to the ml-worker: template name, page and the per-field script hints ("te" / "en"). */
data class OcrPlan(val template: String, val page: Int, val scriptHints: Map<String, String>)

/**
 * Reads `ml-worker/templates/ts_form_xxvii.yaml` (copied onto the classpath at build time, see api/build.gradle.kts) so the api
 * derives `doc_type -> page` and `script_hints` from the exact file the ml-worker uses. Only keys and hints are read, never boxes.
 */
@Component
class OcrTemplates {
    private val plans: Map<String, OcrPlan> = load("capture/templates/ts_form_xxvii.yaml")

    /** Plan for a scan of [docType], or null when the document type has no OCR template (stored, never OCR'd). */
    fun planFor(docType: String): OcrPlan? = plans[docType]

    fun docTypes(): Set<String> = plans.keys

    @Suppress("UNCHECKED_CAST")
    private fun load(path: String): Map<String, OcrPlan> {
        val root = ClassPathResource(path).inputStream.use { Yaml().load<Map<String, Any?>>(it) }
        val template = root["template"] as String
        val out = linkedMapOf<String, OcrPlan>()
        for (page in root["pages"] as List<Map<String, Any?>>) {
            val hints = linkedMapOf<String, String>()
            (page["zones"] as? List<Map<String, Any?>>)?.forEach { hints[it["key"] as String] = it["script_hint"] as String }
            (page["checkbox_groups"] as? List<Map<String, Any?>>)?.forEach { hints[it["key"] as String] = it["script_hint"] as String }
            (page["tables"] as? List<Map<String, Any?>>)?.forEach { t ->
                val rows = (t["rows"] as Number).toInt()
                for (r in 0 until rows) for (c in t["columns"] as List<Map<String, Any?>>) hints["${t["key"]}[$r].${c["field"]}"] = c["script_hint"] as String
            }
            out[page["doc_type"] as String] = OcrPlan(template, (page["page"] as Number).toInt(), hints)
        }
        return out
    }
}
