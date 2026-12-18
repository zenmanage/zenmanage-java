package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.util.List;

/**
 * Rules document root payload.
 */
public final class RulesResponse {
    private String version;
    /**
     * Set when the identifiers that context and segment rules list are digests. It travels with the
     * flags, through the cache too, because its salt is what made those digests.
     */
    @JsonProperty("identifier_hash")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private IdentifierHash identifierHash;
    @JsonDeserialize(contentUsing = LenientFlagDataDeserializer.class)
    private List<FlagData> flags;

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public IdentifierHash getIdentifierHash() {
        return identifierHash;
    }

    public void setIdentifierHash(IdentifierHash identifierHash) {
        this.identifierHash = identifierHash;
    }

    public List<FlagData> getFlags() {
        return flags;
    }

    public void setFlags(List<FlagData> flags) {
        this.flags = flags;
    }
}
