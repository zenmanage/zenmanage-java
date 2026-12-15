package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;

import java.io.IOException;

/**
 * Reads a target or value that may not be an object. The API writes {@code []} where there is none,
 * such as {@code target: []} for a flag with no published value. It reads as null instead of failing
 * whatever holds it.
 */
abstract class ObjectOrNullDeserializer<T> extends StdDeserializer<T> {
    private final Class<T> type;

    private ObjectOrNullDeserializer(Class<T> type) {
        super(type);
        this.type = type;
    }

    @Override
    public T deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            parser.skipChildren();
            return null;
        }

        return context.readValue(parser, type);
    }

    static final class OfFlagTarget extends ObjectOrNullDeserializer<FlagTarget> {
        OfFlagTarget() {
            super(FlagTarget.class);
        }
    }

    static final class OfTargetValue extends ObjectOrNullDeserializer<TargetValue> {
        OfTargetValue() {
            super(TargetValue.class);
        }
    }

    static final class OfRuleValue extends ObjectOrNullDeserializer<RuleValue> {
        OfRuleValue() {
            super(RuleValue.class);
        }
    }
}
