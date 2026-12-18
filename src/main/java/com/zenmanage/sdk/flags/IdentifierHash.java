package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * The marker a rules file carries when the identifiers of its context and segment rules are digests,
 * not the identifiers themselves ({@code identifier_hash} in the payload).
 *
 * <p>The salt is public: it is in every payload of the environment. Hashing keeps the list of
 * targeted identifiers from being read, but doesn't stop anyone confirming an identifier they
 * already have.
 *
 * <p>A marker is read and cached together with the flags it belongs to, never apart from them,
 * because its salt is what made the digests in those flags.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonDeserialize(using = IdentifierHash.Reader.class)
public final class IdentifierHash {
    /**
     * The one algorithm this release can match. Its name covers the whole function: SHA-256 of the
     * UTF-8 bytes of {@code salt + ":" + identifier}, written as 64 lowercase hex characters.
     */
    public static final String SHA_256 = "sha256";

    private final String algorithm;
    private final String salt;

    public IdentifierHash(String algorithm, String salt) {
        this.algorithm = algorithm;
        this.salt = salt;
    }

    /** The hash function's name. Anything but {@code sha256} is unknown to this release. */
    @JsonProperty("algorithm")
    public String getAlgorithm() {
        return algorithm;
    }

    /** The salt, as text exactly as it arrived. Null when the payload had none, or one that isn't a string. */
    @JsonProperty("salt")
    public String getSalt() {
        return salt;
    }

    /**
     * Whether this release can hash an identifier the way the file did. A marker it can't use is
     * still a marker: the file's context and segment rules then match nothing.
     */
    public boolean usable() {
        return SHA_256.equals(algorithm) && salt != null && !salt.isEmpty();
    }

    /**
     * The digest of an identifier: lowercase hex of SHA-256 of the UTF-8 bytes of
     * {@code salt + ":" + identifier}. The identifier is hashed as the caller gave it, with no
     * trimming, case folding or normalization. Only for a usable marker.
     */
    public String digest(String identifier) {
        try {
            byte[] sum = MessageDigest.getInstance("SHA-256")
                .digest((salt + ":" + identifier).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(sum.length * 2);
            for (byte b : sum) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException exception) {
            // Every Java platform has to provide SHA-256.
            throw new IllegalStateException(exception);
        }
    }

    /**
     * Reads the marker and never fails: a marker this release can't use must not fail the rules
     * file, whose attribute rules and rollouts still work. A marker that isn't an object, or whose
     * fields aren't strings, reads as one that can't be used.
     */
    static final class Reader extends StdDeserializer<IdentifierHash> {
        Reader() {
            super(IdentifierHash.class);
        }

        @Override
        public IdentifierHash deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonNode node = context.readTree(parser);
            return new IdentifierHash(text(node.get("algorithm")), text(node.get("salt")));
        }

        private static String text(JsonNode value) {
            return value != null && value.isTextual() ? value.textValue() : null;
        }
    }
}
