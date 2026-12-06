package io.github.jambolo.transmogrifier.project

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonTransformingSerializer

/** The property that holds the top-level fields a class doesn't declare; see [KeepUnknownFields]. */
internal const val UNKNOWN_FIELDS = "unknownFields"

/**
 * Reads the top-level fields that [T] doesn't declare into its [UNKNOWN_FIELDS] property and writes them back at the
 * top level, so fields from another implementation, or a newer version, survive import and export unchanged (sharing
 * specification, section 5). A field that is itself named [UNKNOWN_FIELDS] is kept like any other unknown field.
 */
internal class KeepUnknownFields<T : Any>(serializer: KSerializer<T>) :
    JsonTransformingSerializer<T>(serializer) {
    private val known: Set<String> =
        List(descriptor.elementsCount, descriptor::getElementName).toSet() - UNKNOWN_FIELDS

    override fun transformDeserialize(element: JsonElement): JsonElement {
        if (element !is JsonObject) return element
        val unknown = element.filterKeys { it !in known }
        if (unknown.isEmpty()) return element
        val declared = element.filterKeys { it in known }
        return JsonObject(declared + (UNKNOWN_FIELDS to JsonObject(unknown)))
    }

    override fun transformSerialize(element: JsonElement): JsonElement {
        if (element !is JsonObject) return element
        val unknown = element[UNKNOWN_FIELDS] as? JsonObject ?: return element
        return JsonObject((element - UNKNOWN_FIELDS) + unknown.filterKeys { it !in known })
    }
}
