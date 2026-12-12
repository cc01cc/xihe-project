package com.cc01cc.p.xihe.cp.policy;

import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public final class GrantPresetAdminViews {
    private GrantPresetAdminViews() {
    }
    public record AtomView(String name, String scopeClass, boolean capability, String resource,
                           String displayName, String description,
                           boolean agentPrincipalForbidden) {
        static AtomView of(PermissionAtomCatalog.Atom atom, String locale) {
            return of(atom, atom.canonicalResource(), locale);
        }
        static AtomView of(PermissionAtomCatalog.Atom atom, String resource, String locale) {
            return new AtomView(atom.name(), atom.scopeClass(), atom.capability(),
                    resource == null || resource.isBlank() ? atom.canonicalResource() : resource,
                    PermissionAtomLabels.label(atom.name(), locale),
                    PermissionAtomDescriptions.description(atom.name(), locale),
                    atom.agentPrincipalForbidden());
        }
    }
    public record CatalogView(List<AtomView> atoms, List<String> scopes,
                              List<DefaultGrantView> defaultGrants) {
    }
    public record DefaultGrantView(String roleName, String displayName, String description,
                                   List<String> atoms) {
    }
    public record RoleView(UUID id, String name, String displayName, String description,
                           boolean system, List<AtomView> atoms, long bindingCount) {
    }
    public record BindingView(UUID id, String subjectType, UUID subjectId,
                              @JsonProperty("presetId") UUID roleId,
                              String roleName, UUID grantedBy, Instant grantedAt,
                              boolean removable,
                              String removableReasonCode) {
    }
    public record BindingSetView(String scopeType, UUID scopeId, List<BindingView> bindings) {
    }
    public record RoleCreate(String name, String displayName, String description,
                             List<AtomInput> atoms) {
        public RoleCreate(String name, String displayName, String description,
                          Collection<? extends CharSequence> atoms) {
            this(name, displayName, description, AtomInput.textOnly(atoms));
        }
    }
    public record PresetUpdate(String name, String displayName, String description,
                             List<AtomInput> atoms) {
        public PresetUpdate(String name, String displayName, String description,
                          Collection<? extends CharSequence> atoms) {
            this(name, displayName, description, AtomInput.textOnly(atoms));
        }
    }
    public record BindingInput(String subjectType, UUID subjectId,
                               @JsonProperty("presetId") UUID roleId) {
    }
    @JsonDeserialize(using = AtomInput.Deserializer.class)
    public record AtomInput(String actionClass, String resource) {
        static List<AtomInput> textOnly(Collection<? extends CharSequence> atoms) {
            if (atoms == null) {
                return null;
            }
            return atoms.stream()
                    .map(atom -> atom == null ? null : new AtomInput(atom.toString(), null))
                    .toList();
        }
        public static final class Deserializer extends ValueDeserializer<AtomInput> {
            @Override
            public AtomInput deserialize(JsonParser parser, DeserializationContext context) {
                JsonToken token = parser.currentToken();
                if (token == JsonToken.VALUE_STRING) {
                    return new AtomInput(parser.getString(), null);
                }
                if (token == JsonToken.VALUE_NULL) {
                    return null;
                }
                if (token != JsonToken.START_OBJECT) {
                    throw DatabindException.from(parser,
                            "An atom must be a string or an object with actionClass/name and resource");
                }
                String actionClass = null;
                String resource = null;
                JsonToken next = parser.nextToken();
                while (next != null && next != JsonToken.END_OBJECT) {
                    String field = parser.currentName();
                    JsonToken valueToken = parser.nextToken();
                    String value = valueToken == JsonToken.VALUE_STRING ? parser.getString() : null;
                    switch (field) {
                        case "actionClass", "name" -> actionClass = value;
                        case "resource" -> resource = value;
                        default -> throw DatabindException.from(parser,
                                "Unknown atom field: " + field
                                        + " (expected actionClass/name and resource)");
                    }
                    next = parser.nextToken();
                }
                if (actionClass == null) {
                    throw DatabindException.from(parser,
                            "An atom object requires actionClass (or name)");
                }
                return new AtomInput(actionClass, resource);
            }
        }
    }
}
