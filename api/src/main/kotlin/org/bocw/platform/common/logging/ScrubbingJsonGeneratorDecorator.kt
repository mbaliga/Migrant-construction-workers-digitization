package org.bocw.platform.common.logging

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.SerializableString
import com.fasterxml.jackson.core.util.JsonGeneratorDelegate
import net.logstash.logback.decorate.JsonGeneratorDecorator

/**
 * Installed on the LogstashEncoder (see logback-spring.xml): every string value written to a JSON log line (message,
 * stack trace, MDC, structured arguments) passes through [LogScrubber]; values under sensitive field names are masked whole.
 */
class ScrubbingJsonGeneratorDecorator : JsonGeneratorDecorator {
    override fun decorate(generator: JsonGenerator): JsonGenerator = ScrubbingGenerator(generator)

    private class ScrubbingGenerator(d: JsonGenerator) : JsonGeneratorDelegate(d, false) {
        private var sensitiveField = false

        override fun writeFieldName(name: String) {
            sensitiveField = LogScrubber.isSensitiveKey(name)
            super.writeFieldName(name)
        }

        override fun writeFieldName(name: SerializableString) {
            sensitiveField = LogScrubber.isSensitiveKey(name.value)
            super.writeFieldName(name)
        }

        private fun clean(text: String): String {
            val sensitive = sensitiveField
            sensitiveField = false
            return if (sensitive) LogScrubber.REDACTED else LogScrubber.scrub(text) ?: text
        }

        override fun writeString(text: String?) = super.writeString(text?.let(::clean))
        override fun writeString(text: CharArray, offset: Int, len: Int) = super.writeString(clean(String(text, offset, len)))
        override fun writeString(text: SerializableString?) = super.writeString(text?.value?.let(::clean))
        override fun writeRawValue(text: String?) = super.writeString(text?.let(::clean))
        override fun writeNumber(v: Int) { sensitiveField = false; super.writeNumber(v) }
        override fun writeNumber(v: Long) { sensitiveField = false; super.writeNumber(v) }
        override fun writeNumber(v: String?) { sensitiveField = false; super.writeNumber(v) }
        override fun writeBoolean(state: Boolean) { sensitiveField = false; super.writeBoolean(state) }
        override fun writeNull() { sensitiveField = false; super.writeNull() }
        override fun writeStartObject() { sensitiveField = false; super.writeStartObject() }
        override fun writeStartArray() { super.writeStartArray() }
    }
}
