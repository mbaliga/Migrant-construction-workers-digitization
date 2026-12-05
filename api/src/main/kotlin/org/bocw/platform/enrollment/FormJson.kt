package org.bocw.platform.enrollment

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.BeanDescription
import com.fasterxml.jackson.databind.DeserializationConfig
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JavaType
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializationConfig
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier
import com.fasterxml.jackson.module.kotlin.KotlinModule
import org.bocw.platform.common.ApiException
import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.Coded
import org.bocw.shared.form.FormXXVII
import org.springframework.http.HttpStatus

/**
 * JSON for the shared-model Form XXVII classes (`POST /v1/workers/from-form`). The shared model has no JSON annotations
 * (it is Kotlin-multiplatform-ready), so the api adapts it here: snake_case property names (`item5_dependants`), enums by their
 * stable `code` (`"SC"`, `"5y"`, `"thumb_impression"`), and the shared `LocalDate` as an ISO-8601 string. Unknown properties are
 * rejected so a typo cannot silently drop a value.
 */
object FormJson {
    private object LocalDateSerializer : JsonSerializer<LocalDate>() {
        override fun serialize(value: LocalDate, gen: JsonGenerator, serializers: com.fasterxml.jackson.databind.SerializerProvider) = gen.writeString(value.toString())
    }

    private object LocalDateDeserializer : JsonDeserializer<LocalDate>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LocalDate =
            LocalDate.parseIsoOrNull(p.valueAsString.orEmpty()) ?: throw JsonMappingException.from(p, "invalid date")
    }

    @Suppress("UNCHECKED_CAST")
    private class CodedDeserializer(private val type: Class<out Enum<*>>) : JsonDeserializer<Any>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Any {
            val text = p.valueAsString.orEmpty()
            return type.enumConstants.firstOrNull { (it as Coded).code == text } ?: throw JsonMappingException.from(p, "unknown code")
        }
    }

    private class CodedSerializer : JsonSerializer<Any>() {
        override fun serialize(value: Any, gen: JsonGenerator, serializers: com.fasterxml.jackson.databind.SerializerProvider) = gen.writeString((value as Coded).code)
    }

    private val module = SimpleModule("shared-model").apply {
        addSerializer(LocalDate::class.java, LocalDateSerializer)
        addDeserializer(LocalDate::class.java, LocalDateDeserializer)
        setDeserializerModifier(object : BeanDeserializerModifier() {
            override fun modifyEnumDeserializer(config: DeserializationConfig, type: JavaType, beanDesc: BeanDescription, deserializer: JsonDeserializer<*>): JsonDeserializer<*> =
                if (Coded::class.java.isAssignableFrom(type.rawClass)) @Suppress("UNCHECKED_CAST") CodedDeserializer(type.rawClass as Class<out Enum<*>>) else deserializer
        })
        setSerializerModifier(object : BeanSerializerModifier() {
            override fun modifyEnumSerializer(config: SerializationConfig, valueType: JavaType, beanDesc: BeanDescription, serializer: JsonSerializer<*>): JsonSerializer<*> =
                if (Coded::class.java.isAssignableFrom(valueType.rawClass)) CodedSerializer() else serializer
        })
    }

    /** `isBlank` helpers of the shared classes are computed, not part of the wire shape. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties("blank", "is_blank")
    private abstract class IgnoreBlank

    val mapper: ObjectMapper = ObjectMapper()
        .addMixIn(org.bocw.shared.form.FormDependantRow::class.java, IgnoreBlank::class.java)
        .addMixIn(org.bocw.shared.form.FormItem6Nominee::class.java, IgnoreBlank::class.java)
        .registerModule(KotlinModule.Builder().build())
        .registerModule(module)
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
        .configure(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, false)
        .configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false)

    /** Parses the request body; any failure is a generic 422 (the message of a Jackson error can echo the value). */
    fun parse(raw: String): FormXXVII = try {
        mapper.readValue(raw, FormXXVII::class.java)
    } catch (e: com.fasterxml.jackson.core.JsonProcessingException) {
        val field = (e as? JsonMappingException)?.path?.joinToString(".") { it.fieldName ?: "[${it.index}]" }?.ifEmpty { null } ?: "body"
        throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed",
            mapOf("errors" to listOf(mapOf("field" to field, "code" to "invalid_format", "severity" to "ERROR"))))
    }

    fun write(form: FormXXVII): String = mapper.writeValueAsString(form)
}
