package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;

import java.io.IOException;

/**
 * Reads one entry of {@code flags} so that an entry this SDK can't read never fails the whole file.
 * Such an entry keeps only its key, and {@link FlagManager} treats it as missing.
 */
final class LenientFlagDataDeserializer extends StdDeserializer<FlagData> {
    LenientFlagDataDeserializer() {
        super(FlagData.class);
    }

    @Override
    public FlagData deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        JsonNode node = context.readTree(parser);

        try {
            return context.readTreeAsValue(node, FlagData.class);
        } catch (IOException | RuntimeException exception) {
            FlagData unreadable = new FlagData();
            if (node.path("key").isTextual()) {
                unreadable.setKey(node.path("key").asText());
            }
            return unreadable;
        }
    }
}
