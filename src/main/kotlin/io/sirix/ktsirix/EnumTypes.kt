package io.sirix.ktsirix

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonValue

/**
 * Database and resource type.
 *
 * Two distinct strings belong to each type and the server does not accept them
 * interchangeably: [mediaType] goes in `Content-Type`/`Accept` headers, while
 * [wireName] is what a database listing reports under `type` (KC-SRV-01).
 */
public enum class DbType(
    public val mediaType: String,
    public val wireName: String,
) {
    JSON("application/json", "json"),
    XML("application/xml", "xml"),
    ;

    @JsonValue
    public fun toWire(): String = wireName

    public companion object {
        @JsonCreator
        @JvmStatic
        public fun fromWire(value: String): DbType =
            entries.firstOrNull { it.wireName.equals(value, ignoreCase = true) }
                ?: entries.firstOrNull { it.mediaType.equals(value, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unknown database type: '$value'")
    }
}

/**
 * Node-metadata mode for a read (`withMetaData`, KC-RES-06).
 *
 * The handler compares these **values** case-sensitively — `True` does not
 * select [KEY] or [KEY_AND_CHILD_COUNT] — so they are spelled exactly as the
 * server spells them.
 */
public enum class MetadataType(
    public val wireValue: String,
) {
    /** Full metadata: `nodeKey`, `hash`, `type`, `descendantCount`, `childCount`. */
    ALL("true"),

    /** `nodeKey` only. */
    KEY("nodeKey"),

    /** `nodeKey` plus `childCount` on structural nodes. */
    KEY_AND_CHILD_COUNT("nodeKeyAndChildCount"),
}

/**
 * Insertion mode for an update (`insert`, KC-RES-07).
 *
 * The parameter is required for JSON updates. [REPLACE] exists only on the XML
 * pipeline: a JSON resource is modified in place with a JSONiq
 * `replace json value of …` query instead.
 */
public enum class InsertPosition(
    public val wireValue: String,
    public val supportedForJson: Boolean,
) {
    AS_FIRST_CHILD("asFirstChild", true),
    AS_LEFT_SIBLING("asLeftSibling", true),
    AS_RIGHT_SIBLING("asRightSibling", true),
    REPLACE("replace", false),
    ;

    @JsonValue
    public fun toWire(): String = wireValue

    public companion object {
        @JsonCreator
        @JvmStatic
        public fun fromWire(value: String): InsertPosition =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unknown insert position: '$value'")
    }
}

/**
 * Node kinds reported by `withMetaData` (KC-TYP-02).
 *
 * A current server emits [OBJECT], [ARRAY], the fused `OBJECT_NAMED_*` members
 * and the four `*_VALUE` kinds. The legacy `OBJECT_KEY` and `OBJECT_*_VALUE`
 * kinds are still declared in `openapi.yaml`, so they are modelled too, and an
 * unrecognised kind decodes to [UNKNOWN] rather than failing the response.
 */
public enum class NodeType {
    OBJECT,
    ARRAY,
    OBJECT_NAMED_OBJECT,
    OBJECT_NAMED_ARRAY,
    OBJECT_NAMED_STRING,
    OBJECT_NAMED_NUMBER,
    OBJECT_NAMED_BOOLEAN,
    OBJECT_NAMED_NULL,
    STRING_VALUE,
    NUMBER_VALUE,
    BOOLEAN_VALUE,
    NULL_VALUE,

    /** Legacy, pre-fusion kinds that `openapi.yaml` still lists. */
    OBJECT_KEY,
    OBJECT_STRING_VALUE,
    OBJECT_NUMBER_VALUE,
    OBJECT_BOOLEAN_VALUE,
    OBJECT_NULL_VALUE,

    /** A kind this client release does not know. */
    UNKNOWN,
    ;

    public companion object {
        @JsonCreator
        @JvmStatic
        public fun fromWire(value: String): NodeType =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: UNKNOWN
    }
}

/** Value type of a diff operation (KC-TYP-04). */
public enum class DataType(
    public val wireValue: String,
) {
    JSON_FRAGMENT("jsonFragment"),
    STRING("string"),
    NUMBER("number"),
    BOOLEAN("boolean"),
    NULL("null"),
    ;

    @JsonValue
    public fun toWire(): String = wireValue

    public companion object {
        @JsonCreator
        @JvmStatic
        public fun fromWire(value: String): DataType =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unknown diff data type: '$value'")
    }
}

/**
 * Node-hash kind chosen when a resource is created (`hashType`, KC-RES-01).
 *
 * The server default is [NONE]; only a resource created with [ROLLING] or
 * [POSTORDER] serves an `ETag` and enforces the `If-Match` precondition.
 */
public enum class HashType {
    NONE,
    ROLLING,
    POSTORDER,
}

/** Which compiled-plan stage a query should report (`planStage`, EXPERIMENTAL). */
public enum class PlanStage(
    public val wireValue: String,
) {
    PARSED("parsed"),
    OPTIMIZED("optimized"),
    BOTH("both"),
    CANDIDATES("candidates"),
    ;

    @JsonValue
    public fun toWire(): String = wireValue
}
