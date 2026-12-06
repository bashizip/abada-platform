package com.abada.engine.core.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A process's {@code metadata.entity} block (ADR-004, task B2): the Business
 * Entity type it works on, how ({@code create} only until B3/B4), when it
 * seals ({@code end}) and the mapping from entity fields to expressions over
 * the instance variables. The mapping is an allow-list: only mapped fields
 * enter the entity, never a copy of the instance variables.
 */
public record EntityBindingMeta(String typeKey, Mode mode, SealOn sealOn, Map<String, String> mapping) {
    public enum Mode {
        CREATE, CHANGE, READ;

        public String wireName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public enum SealOn {
        END;

        public String wireName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public EntityBindingMeta {
        mapping = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(mapping));
    }
}
