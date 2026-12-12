package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class PluginIndexDdlExecutor {
    private static final Logger log = LoggerFactory.getLogger(PluginIndexDdlExecutor.class);
    static final String ACTION = "plugin.install";
    static final String RESOURCE_TYPE = "plugin_index_declaration";
    private static final String LOCK_TIMEOUT = "3s";
    private static final String STATEMENT_TIMEOUT = "5s";
    private static final int MAX_ERROR_LENGTH = 1000;
    private final JdbcTemplate jdbc;
    private final AuditLogger auditLogger;
    private final TransactionTemplate recordTx;
    public PluginIndexDdlExecutor(JdbcTemplate jdbc, AuditLogger auditLogger,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.auditLogger = auditLogger;
        this.recordTx = new TransactionTemplate(transactionManager);
        this.recordTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    @Transactional(propagation = Propagation.MANDATORY)
    public List<String> applyForBinding(UUID bindingId, List<PluginIndexDeclaration> declarations,
            String actorUserId, String workspaceId) {
        if (bindingId == null) {
            throw new IllegalArgumentException("bindingId is required");
        }
        if (declarations == null || declarations.isEmpty()) {
            return List.of();
        }
        List<PluginIndexDeclaration> rejected = new ArrayList<>();
        for (PluginIndexDeclaration declaration : declarations) {
            if (!PluginIndexNaming.isDeclarable(declaration)) {
                rejected.add(declaration);
            }
        }
        if (!rejected.isEmpty()) {
            CpApiException rejection = new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                    PluginManifestValidator.ERROR_CODE,
                    "declared index is not installable: " + describe(rejected.get(0)));
            recordRejection(bindingId, rejected, actorUserId, workspaceId,
                    rejection.getMessage());
            throw rejection;
        }
        try {
            jdbc.execute("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'");
            jdbc.execute("SET LOCAL statement_timeout = '" + STATEMENT_TIMEOUT + "'");
            List<String> names = new ArrayList<>(declarations.size());
            for (PluginIndexDeclaration declaration : declarations) {
                String name = PluginIndexNaming.physicalName(bindingId, declaration.collection(),
                        declaration.name());
                createIndex(bindingId, declaration, name);
                names.add(name);
            }
            for (PluginIndexDeclaration declaration : declarations) {
                markApplied(bindingId, declaration);
            }
            auditLogger.recordDurableChange(actorUserId, workspaceId, ACTION, RESOURCE_TYPE,
                    bindingId.toString(), "result=applied indexes=" + String.join(",", names));
            log.info("plugin index declarations applied binding={} indexes={}", bindingId, names);
            return names;
        } catch (RuntimeException failure) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            recordFailure(bindingId, declarations, actorUserId, workspaceId, failure.getMessage());
            throw failure;
        }
    }
    @Transactional(propagation = Propagation.MANDATORY)
    public int dropForBinding(UUID bindingId) {
        List<String[]> rows = jdbc.query("SELECT collection, index_name"
                        + " FROM plugin_index_declarations WHERE binding_id = ?"
                        + " ORDER BY collection, index_name",
                (rs, index) -> new String[] {rs.getString(1), rs.getString(2)}, bindingId);
        int swept = 0;
        for (String[] row : rows) {
            String name;
            try {
                name = PluginIndexNaming.physicalName(bindingId, row[0], row[1]);
            } catch (IllegalArgumentException e) {
                log.warn("skipping unrecomputable plugin index name binding={} collection={}"
                        + " index={}", bindingId, row[0], row[1], e);
                continue;
            }
            jdbc.execute("DROP INDEX IF EXISTS " + name);
            swept++;
        }
        if (swept > 0) {
            log.info("plugin indexes dropped binding={} swept={}", bindingId, swept);
        }
        return swept;
    }
    private void createIndex(UUID bindingId, PluginIndexDeclaration declaration, String name) {
        Existing existing = findExisting(bindingId, declaration);
        if (existing != null && existing.matches(declaration)
                && physicalExpressionMatches(name, declaration)) {
            return;
        }
        if (existing != null) {
            jdbc.execute("DROP INDEX IF EXISTS " + name);
        }
        jdbc.execute(createStatement(bindingId, declaration, name));
    }
    private boolean physicalExpressionMatches(String name, PluginIndexDeclaration declaration) {
        List<String> definitions = jdbc.query("SELECT indexdef FROM pg_indexes WHERE indexname = ?",
                (rs, index) -> rs.getString(1), name);
        return !definitions.isEmpty() && physicalCastsMatch(definitions.get(0), declaration);
    }
    static boolean physicalCastsMatch(String definition, PluginIndexDeclaration declaration) {
        String text = definition == null ? "" : definition;
        for (PluginIndexDeclaration.DeclaredField field : declaration.fields()) {
            Matcher element = Pattern.compile(
                    "\\(\\s*doc\\s*->>\\s*'" + Pattern.quote(field.name()) + "'::text\\s*\\)")
                    .matcher(text);
            if (!element.find()) {
                return false;
            }
            if (!Objects.equals(followingCast(text, element.end()), castMarker(field.type()))) {
                return false;
            }
        }
        return true;
    }
    private static String followingCast(String text, int from) {
        int i = from;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == ' ' || c == ')') {
                i++;
                continue;
            }
            if (c == ':' && i + 1 < text.length() && text.charAt(i + 1) == ':') {
                int end = i + 2;
                while (end < text.length() && Character.isLetter(text.charAt(end))) {
                    end++;
                }
                String marker = text.substring(i + 2, end);
                return "timestamp".equals(marker) ? "timestamptz" : marker;
            }
            break;
        }
        return null;
    }
    private static String castMarker(String type) {
        return switch (type) {
            case "string", "date" -> null;
            case "number" -> "numeric";
            case "boolean" -> "boolean";
            default -> throw new IllegalArgumentException("undeclared plugin field type: " + type);
        };
    }
    static String createStatement(UUID bindingId, PluginIndexDeclaration declaration,
            String name) {
        StringBuilder sql = new StringBuilder("CREATE ");
        if (declaration.unique()) {
            sql.append("UNIQUE ");
        }
        sql.append("INDEX IF NOT EXISTS ").append(name).append(" ON plugin_records (");
        for (int i = 0; i < declaration.fields().size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(columnExpression(declaration.fields().get(i)));
        }
        sql.append(") WHERE ").append(predicate(bindingId.toString(), declaration.collection()));
        return sql.toString();
    }
    static String columnExpression(PluginIndexDeclaration.DeclaredField field) {
        String doc = "(doc ->> '" + field.name() + "')";
        return switch (field.type()) {
            case "string", "date" -> doc;
            case "number" -> "(" + doc + "::numeric)";
            case "boolean" -> "(" + doc + "::boolean)";
            default -> throw new IllegalArgumentException(
                    "undeclared plugin field type: " + field.type());
        };
    }
    private void markApplied(UUID bindingId, PluginIndexDeclaration declaration) {
        jdbc.update("INSERT INTO plugin_index_declarations (binding_id, collection, index_name,"
                        + " fields, unique_flag, state, applied_at, error)"
                        + " VALUES (?, ?, ?, ?, ?, 'applied', NOW(), NULL)"
                        + " ON CONFLICT (binding_id, collection, index_name) DO UPDATE SET"
                        + " fields = EXCLUDED.fields, unique_flag = EXCLUDED.unique_flag,"
                        + " state = 'applied', applied_at = NOW(), error = NULL",
                (PreparedStatement statement) -> bindDeclaration(statement, bindingId, declaration));
    }
    private void markFailed(UUID bindingId, PluginIndexDeclaration declaration, String error) {
        jdbc.update("INSERT INTO plugin_index_declarations (binding_id, collection, index_name,"
                        + " fields, unique_flag, state, applied_at, error)"
                        + " VALUES (?, ?, ?, ?, ?, 'failed', NULL, ?)"
                        + " ON CONFLICT (binding_id, collection, index_name) DO UPDATE SET"
                        + " fields = EXCLUDED.fields, unique_flag = EXCLUDED.unique_flag,"
                        + " state = 'failed', applied_at = NULL, error = EXCLUDED.error",
                (PreparedStatement statement) -> {
                    bindDeclaration(statement, bindingId, declaration);
                    statement.setString(6, truncate(error));
                });
    }
    private void bindDeclaration(PreparedStatement statement, UUID bindingId,
            PluginIndexDeclaration declaration) throws SQLException {
        statement.setObject(1, bindingId);
        statement.setString(2, declaration.collection());
        statement.setString(3, declaration.name());
        statement.setArray(4, statement.getConnection().createArrayOf("text",
                declaration.fieldNames().toArray(new String[0])));
        statement.setBoolean(5, declaration.unique());
    }
    private Existing findExisting(UUID bindingId, PluginIndexDeclaration declaration) {
        List<Existing> found = jdbc.query("SELECT fields, unique_flag, state"
                        + " FROM plugin_index_declarations"
                        + " WHERE binding_id = ? AND collection = ? AND index_name = ?",
                (rs, index) -> new Existing(
                        List.of((String[]) rs.getArray(1).getArray()),
                        rs.getBoolean(2), rs.getString(3)),
                bindingId, declaration.collection(), declaration.name());
        return found.isEmpty() ? null : found.get(0);
    }
    private static String predicate(String bindingId, String collection) {
        return "binding_id = '" + bindingId + "' AND collection = '" + collection + "'";
    }
    private void recordFailure(UUID bindingId, List<PluginIndexDeclaration> declarations,
            String actorUserId, String workspaceId, String failure) {
        String error = truncate(failure);
        try {
            recordTx.executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL lock_timeout TO DEFAULT");
                for (PluginIndexDeclaration declaration : declarations) {
                    try {
                        markFailed(bindingId, declaration, error);
                    } catch (RuntimeException e) {
                        log.warn("could not record failed plugin index binding={} declaration={}",
                                bindingId, describe(declaration), e);
                    }
                }
                auditLogger.recordDurableChange(actorUserId, workspaceId, ACTION, RESOURCE_TYPE,
                        bindingId.toString(), "result=failed error=" + error);
            });
        } catch (RuntimeException e) {
            log.error("could not record plugin index failure binding={}", bindingId, e);
        }
    }
    private void recordRejection(UUID bindingId, List<PluginIndexDeclaration> rejected,
            String actorUserId, String workspaceId, String reason) {
        try {
            recordTx.executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL lock_timeout TO DEFAULT");
                auditLogger.recordDurableChange(actorUserId, workspaceId, ACTION, RESOURCE_TYPE,
                        bindingId.toString(), "result=rejected error=" + truncate(reason)
                                + " declarations=" + describeAll(rejected));
            });
        } catch (RuntimeException e) {
            log.error("could not record plugin index rejection binding={}", bindingId, e);
        }
    }
    private static String describe(PluginIndexDeclaration declaration) {
        return declaration.collection() + "/" + declaration.name() + " fields="
                + declaration.fields();
    }
    private static String describeAll(List<PluginIndexDeclaration> declarations) {
        List<String> described = new ArrayList<>(declarations.size());
        for (PluginIndexDeclaration declaration : declarations) {
            described.add(describe(declaration));
        }
        return String.join("; ", described);
    }
    private static String truncate(String value) {
        if (value == null) {
            return "index DDL failed";
        }
        return value.length() > MAX_ERROR_LENGTH ? value.substring(0, MAX_ERROR_LENGTH) : value;
    }
    private record Existing(List<String> fields, boolean unique, String state) {
        boolean matches(PluginIndexDeclaration declaration) {
            return "applied".equals(state) && unique == declaration.unique()
                    && fields.equals(declaration.fieldNames());
        }
    }
}
