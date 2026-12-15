package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;

import java.io.IOException;

/**
 * Reads a target that may not be an object. The API sends {@code target: []} for a flag with no
 * published value, which reads as no target instead of failing the file.
 */
final class LenientFlagTargetDeserializer extends StdDeserializer<FlagTarget> {
    LenientFlagTargetDeserializer() {
        super(FlagTarget.class);
    }

    @Override
    public FlagTarget deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            parser.skipChildren();
            return null;
        }

        return context.readValue(parser, FlagTarget.class);
    }
}
