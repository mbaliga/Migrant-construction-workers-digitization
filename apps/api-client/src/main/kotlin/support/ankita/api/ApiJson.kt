package support.ankita.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

/**
 * One Json configuration for the whole client: the API is snake_case, unknown fields are ignored (the server may add
 * fields at any time), absent optional fields decode to their defaults and nulls are not written on encode, so a PATCH
 * body carries only the fields the user changed.
 */
val ApiJson: Json = Json {
    namingStrategy = JsonNamingStrategy.SnakeCase
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
    coerceInputValues = true
    isLenient = false
}
