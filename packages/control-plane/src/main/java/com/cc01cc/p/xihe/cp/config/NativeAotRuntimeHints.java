package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.UserResponse;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import com.cc01cc.p.xihe.cp.files.dto.BatchUploadResult;
import com.cc01cc.p.xihe.cp.files.dto.UploadFailure;
import org.apache.coyote.AbstractProtocol;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.flywaydb.core.internal.exception.sqlExceptions.FlywaySqlNoDriversForInteractiveAuthException;
import org.flywaydb.core.internal.exception.sqlExceptions.FlywaySqlNoIntegratedAuthException;
import org.flywaydb.core.internal.exception.sqlExceptions.FlywaySqlServerUntrustedCertificateSqlException;
import org.springframework.aot.hint.ExecutableMode;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.core.io.ClassPathResource;
import org.springframework.lang.NonNull;
import java.sql.SQLException;

public class NativeAotRuntimeHints implements RuntimeHintsRegistrar {
    private static final String[] EXACT_RESOURCES = {
        "api-input-types/api-input-types.json",
        "provider-catalog/providers.json",
        "META-INF/maven/com.cc01cc.p.xihe/control-plane/pom.properties",
    };
    private static final String CONFIG_SCHEMA_PATTERN = "config-schemas/*.json";
    private static final Class<?>[] JSON_RESPONSE_POJOS = {
        AttachmentInfo.class,
        BatchUploadResult.class,
        UploadFailure.class,
    };
    private static final String[] JSON_RECORD_TYPES = {
        "com.cc01cc.p.xihe.cp.provider.ProviderConnectionService$ProviderConnectionView",
        "com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService$CredentialGrant",
        "com.cc01cc.p.xihe.cp.event.WorkspaceEvent",
        "com.cc01cc.p.xihe.cp.chat.RunTraceReadService$TraceResponse",
        "com.cc01cc.p.xihe.cp.chat.RunTraceReadService$TraceEvent",
        "com.cc01cc.p.xihe.cp.chat.RunTraceReadService$TraceProvenance",
        "com.cc01cc.p.xihe.cp.chat.RunTraceReadService$TraceSource",
        "com.cc01cc.p.xihe.cp.chat.RunTraceReadService$Usage",
        "com.cc01cc.p.xihe.cp.chat.FollowUpQueueSnapshot",
        "com.cc01cc.p.xihe.cp.chat.FollowUpItemView",
        "com.cc01cc.p.xihe.cp.checkpoint.AgentGraphCheckpointService$LineageView",
        "com.cc01cc.p.xihe.cp.service.RunCheckpointService$View",
        "com.cc01cc.p.xihe.cp.service.RunCheckpointService$RevertView",
        "com.cc01cc.p.xihe.cp.service.SessionBranchActionService$BranchList",
        "com.cc01cc.p.xihe.cp.service.SessionBranchActionService$BranchView",
        "com.cc01cc.p.xihe.cp.service.SessionDerivedStateService$Response",
        "com.cc01cc.p.xihe.cp.service.SessionDerivedStateService$ActiveChild",
        "com.cc01cc.p.xihe.cp.service.SessionDerivedStateService$TerminalNotice",
        "com.cc01cc.p.xihe.cp.runtime.RuntimeExecutionSpecController$WorkspaceExecutionSpecResponse",
        "com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient$ChangedFile",
        "com.cc01cc.p.xihe.cp.chat.SessionRequests$CreateSessionRequest",
        "com.cc01cc.p.xihe.cp.chat.SessionController$UpdateSessionRequest",
        "com.cc01cc.p.xihe.cp.checkpoint.AgentGraphCheckpointService$LineageRequest",
        "com.cc01cc.p.xihe.cp.checkpoint.AgentGraphCheckpointService$PutCheckpointRequest",
        "com.cc01cc.p.xihe.cp.checkpoint.AgentGraphCheckpointService$PutWritesRequest",
        "com.cc01cc.p.xihe.cp.checkpoint.AgentGraphCheckpointService$WriteValue",
        "com.cc01cc.p.xihe.cp.runtime.RuntimeHeartbeatState$RuntimeHeartbeatRequest",
        "com.cc01cc.p.xihe.cp.runtime.RuntimeWorkspaceEventController$PublishWorkspaceEventRequest",
        "com.cc01cc.p.xihe.cp.provider.ProviderConnectionController$ConnectionRequest",
        "com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseController$RedeemRequest",
    };
    private static final String[] JWT_STRING_LOADED_TYPES = {
        "io.jsonwebtoken.impl.DefaultJwtBuilder$Supplier",
        "io.jsonwebtoken.impl.DefaultJwtParserBuilder$Supplier",
        "io.jsonwebtoken.impl.DefaultJwtHeaderBuilder$Supplier",
        "io.jsonwebtoken.impl.DefaultClaimsBuilder$Supplier",
        "io.jsonwebtoken.impl.security.StandardSecureDigestAlgorithms",
        "io.jsonwebtoken.impl.security.StandardKeyOperations",
        "io.jsonwebtoken.impl.security.DefaultKeyOperationBuilder$Supplier",
        "io.jsonwebtoken.impl.security.DefaultKeyOperationPolicyBuilder$Supplier",
    };
    private static final String[] JWT_SERVICE_PROVIDERS = {
        "io.jsonwebtoken.jackson.io.JacksonSerializer",
        "io.jsonwebtoken.jackson.io.JacksonDeserializer",
        "io.jsonwebtoken.impl.compression.DeflateCompressionAlgorithm",
        "io.jsonwebtoken.impl.compression.GzipCompressionAlgorithm",
    };
    private static final String[] JWT_SERVICE_FILES = {
        "META-INF/services/io.jsonwebtoken.io.Serializer",
        "META-INF/services/io.jsonwebtoken.io.Deserializer",
        "META-INF/services/io.jsonwebtoken.CompressionCodec",
    };
    @Override
    public void registerHints(@NonNull RuntimeHints hints, ClassLoader classLoader) {
        hints.reflection().registerType(AbstractProtocol.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(AbstractHttp11Protocol.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(AuthResponse.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(UserResponse.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        for (Class<?> type : JSON_RESPONSE_POJOS) {
            hints.reflection().registerType(type, MemberCategory.INVOKE_PUBLIC_METHODS);
        }
        for (String name : JSON_RECORD_TYPES) {
            hints.reflection()
                    .registerType(
                            TypeReference.of(name),
                            MemberCategory.INVOKE_PUBLIC_METHODS,
                            MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
        }
        for (String path : EXACT_RESOURCES) {
            hints.resources().registerResource(new ClassPathResource(path));
        }
        hints.resources().registerPattern(CONFIG_SCHEMA_PATTERN);
        hints.reflection()
                .registerMethod(
                        methodOf(FlywaySqlServerUntrustedCertificateSqlException.class), ExecutableMode.INVOKE)
                .registerMethod(methodOf(FlywaySqlNoIntegratedAuthException.class), ExecutableMode.INVOKE)
                .registerMethod(methodOf(FlywaySqlNoDriversForInteractiveAuthException.class), ExecutableMode.INVOKE);
        for (String name : JWT_STRING_LOADED_TYPES) {
            hints.reflection().registerType(TypeReference.of(name), MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
        }
        for (String name : JWT_SERVICE_PROVIDERS) {
            hints.reflection().registerType(TypeReference.of(name), MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
        }
        for (String path : JWT_SERVICE_FILES) {
            hints.resources().registerResource(new ClassPathResource(path));
        }
    }
    private static java.lang.reflect.Method methodOf(Class<?> owner) {
        try {
            return owner.getMethod("isFlywaySpecificVersionOf", SQLException.class);
        } catch (NoSuchMethodException exception) {
            throw new IllegalStateException(
                    "Required Flyway reflection target is missing: " + owner.getName() + ".isFlywaySpecificVersionOf",
                    exception);
        }
    }
}
