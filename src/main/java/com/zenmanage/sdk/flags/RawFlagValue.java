package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wire-level value object supporting boolean/string/number/json payloads.
 */
@JsonDeserialize(using = RawFlagValue.Deserializer.class)
public final class RawFlagValue {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    // A key that is not set is not written, so a wrapper that holds nothing is still empty once the
    // file has been through the cache. Written as null, a missing json would read back as a JSON null.
    @JsonProperty("boolean")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean booleanValue;

    @JsonProperty("string")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String stringValue;

    @JsonProperty("number")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Double numberValue;

    @JsonProperty("json")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private JsonNode jsonValue;

    // What this SDK release can't read: keys it doesn't know, such as {"duration": "PT5S"}, and a
    // payload of the wrong shape under a key it does, such as {"string": {"a": 1}}. Kept, and written
    // back with the rest, so a value it can't read is not mistaken for an empty one, including after a
    // round trip through the cache.
    private final Map<String, Object> unknownValues = new LinkedHashMap<>();

    @JsonAnyGetter
    Map<String, Object> getUnknownValues() {
        return unknownValues;
    }

    public Boolean getBooleanValue() {
        return booleanValue;
    }

    public void setBooleanValue(Boolean booleanValue) {
        this.booleanValue = booleanValue;
    }

    public String getStringValue() {
        return stringValue;
    }

    public void setStringValue(String stringValue) {
        this.stringValue = stringValue;
    }

    public Double getNumberValue() {
        return numberValue;
    }

    public void setNumberValue(Double numberValue) {
        this.numberValue = numberValue;
    }

    public JsonNode getJsonValue() {
        return jsonValue;
    }

    public void setJsonValue(JsonNode jsonValue) {
        this.jsonValue = jsonValue;
    }

    /**
     * Reads one key of the wrapper. A payload that doesn't fit the type of its key is kept as unreadable
     * content instead of failing the whole file, so one odd value can't stop the other flags from loading.
     */
    private void read(String key, JsonNode node) {
        try {
            switch (key) {
                case "boolean":
                    booleanValue = OBJECT_MAPPER.convertValue(node, Boolean.class);
                    return;
                case "string":
                    stringValue = OBJECT_MAPPER.convertValue(node, String.class);
                    return;
                case "number":
                    numberValue = OBJECT_MAPPER.convertValue(node, Double.class);
                    return;
                case "json":
                    jsonValue = node;
                    return;
                default:
                    break;
            }
        } catch (IllegalArgumentException e) {
            // Not a value of its key's type: unreadable, below.
        }
        unknownValues.put(key, OBJECT_MAPPER.convertValue(node, Object.class));
    }

    /** Reads a wrapper key by key, so a value that can't be read is kept instead of aborting the file. */
    static final class Deserializer extends StdDeserializer<RawFlagValue> {
        private static final long serialVersionUID = 1L;

        Deserializer() {
            super(RawFlagValue.class);
        }

        @Override
        public RawFlagValue deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonNode tree = parser.readValueAsTree();
            if (!tree.isObject()) {
                throw MismatchedInputException.from(parser, RawFlagValue.class, "A flag value must be an object");
            }
            RawFlagValue value = new RawFlagValue();
            tree.fields().forEachRemaining(entry -> value.read(entry.getKey(), entry.getValue()));
            return value;
        }
    }

    /**
     * Whether the wrapper holds anything at all, readable or not. An empty wrapper is a rule or
     * target with no value to serve. One that holds a value this SDK can't read, in a wrapper it
     * doesn't know or under another type's key, has content but nothing {@link #hasValueFor} accepts.
     */
    boolean hasContent() {
        return booleanValue != null
            || stringValue != null
            || numberValue != null
            || jsonValue != null
            || !unknownValues.isEmpty();
    }

    /**
     * Whether the wrapper holds a value of the flag's type. The API keys a value by that type, so a
     * value under any other key, or under one this SDK doesn't know, can't be served.
     */
    boolean hasValueFor(FlagType type) {
        switch (type) {
            case BOOLEAN:
                return booleanValue != null;
            case STRING:
                return stringValue != null;
            case NUMBER:
                return numberValue != null;
            case JSON:
                return jsonValue != null;
            default:
                return false;
        }
    }

    /**
     * Collapse the wrapper down to a plain scalar Java value for the generic
     * accessors ({@code asBool()}/{@code asString()}/{@code asNumber()}/{@code getValue()}).
     *
     * <p>{@code json} is intentionally excluded here: those accessors expect a plain
     * scalar (Boolean/String/Double), and a decoded {@link JsonNode} does not fit that
     * contract. {@link Flag#asJson()} reads {@link #getJsonValue()} directly instead of
     * going through this method, so json values still round-trip correctly — they just
     * fall through to the same {@code ""} safe fallback the other accessors already use
     * for a type that isn't their own.</p>
     */
    public Object toJavaValue() {
        if (booleanValue != null) {
            return booleanValue;
        }

        if (stringValue != null) {
            return stringValue;
        }

        if (numberValue != null) {
            return numberValue;
        }

        return "";
    }

    public static RawFlagValue fromJavaValue(Object value) {
        RawFlagValue raw = new RawFlagValue();
        if (value instanceof Boolean) {
            raw.setBooleanValue((Boolean) value);
        } else if (value instanceof Number) {
            raw.setNumberValue(((Number) value).doubleValue());
        } else if (value instanceof JsonNode) {
            raw.setJsonValue((JsonNode) value);
        } else if (value instanceof Map || value instanceof List) {
            raw.setJsonValue(OBJECT_MAPPER.valueToTree(value));
        } else {
            raw.setStringValue(String.valueOf(value));
        }
        return raw;
    }
}
