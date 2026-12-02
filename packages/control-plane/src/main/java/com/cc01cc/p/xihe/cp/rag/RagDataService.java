package com.cc01cc.p.xihe.cp.rag;


import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CP-owned RAG data operations.
 *
 * <p>Ingest and search use the Agent only for embeddings. The document,
 * partition, vector and audit rows never leave CP's PostgreSQL transaction.</p>
 */
@Service
public class RagDataService implements RagRunSearchPort {

    private static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_CHUNK_SIZE = 8_000;
    private static final int MAX_CHUNKS = 2_000;
    private static final int DEFAULT_CHUNK_SIZE = 1_000;
    private static final int DEFAULT_CHUNK_OVERLAP = 200;
    private static final int DEFAULT_TOP_K = 5;
    private static final int MAX_TOP_K = 50;
    private static final int MAX_DOCUMENTS = 500;

    static final String AUDIT_INGEST = "rag.ingest";
    static final String AUDIT_SEARCH = "rag.search";
    static final String AUDIT_STATS = "rag.stats";
    static final String AUDIT_DELETE = "rag.delete";

    private static final String PARTITION_WHERE =
            "workspace_id = ?"
                    + " AND connection_owner_type = ?"
                    + " AND connection_owner_id = ?"
                    + " AND provider_connection_id = ?"
                    + " AND api_type_id = ?"
                    + " AND api_type_version = ?"
                    + " AND model_id = ?"
                    + " AND dimension = ?";

    private final RagEmbeddingProfilePort profiles;
    private final RagEmbeddingCredentialPort credentials;
    private final RagEmbeddingPort embeddings;
    private final RagWorkspaceTransaction transactions;
    private final RagAudit audit;
    private final RagSettingsPort settings;
    private final ObjectMapper objectMapper;

    public RagDataService(
            RagEmbeddingProfilePort profiles,
            RagEmbeddingCredentialPort credentials,
            RagEmbeddingPort embeddings,
            RagWorkspaceTransaction transactions,
            RagAudit audit,
            RagSettingsPort settings,
            ObjectMapper objectMapper) {
        this.profiles = profiles;
        this.credentials = credentials;
        this.embeddings = embeddings;
        this.transactions = transactions;
        this.audit = audit;
        this.settings = settings;
        this.objectMapper = objectMapper;
    }

    public record SearchRequest(String query, Integer topK, Double minScore) {
    }

    public Map<String, Object> ingest(UUID userId, UUID workspaceId, String filename,
                                      byte[] content, Integer chunkSize, Integer chunkOverlap) {
        requireWorkspace(workspaceId);
        UUID docId = UUID.randomUUID();
        int chunkCount = 0;
        try {
            if (content == null || content.length == 0) {
                throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Uploaded file is empty");
            }
            if (content.length > MAX_FILE_BYTES) {
                throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Uploaded file is too large");
            }
            RagEmbeddingProfile profile = profiles.resolveForRag(userId, workspaceId);
            int resolvedSize = chunkSize == null
                    ? settingInt(userId, workspaceId, "chunkSize", DEFAULT_CHUNK_SIZE)
                    : chunkSize;
            int resolvedOverlap = chunkOverlap == null
                    ? settingInt(userId, workspaceId, "chunkOverlap", DEFAULT_CHUNK_OVERLAP)
                    : chunkOverlap;
            if (resolvedSize < 1 || resolvedSize > MAX_CHUNK_SIZE || resolvedOverlap < 0) {
                throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "chunkSize/chunkOverlap is outside the supported range");
            }
            List<RagChunker.Chunk> chunks = RagChunker.chunk(
                    new String(content, StandardCharsets.UTF_8), resolvedSize, resolvedOverlap);
            if (chunks.isEmpty()) {
                throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Uploaded file contains no indexable text");
            }
            if (chunks.size() > MAX_CHUNKS) {
                throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "Uploaded file produces too many chunks");
            }
            chunkCount = chunks.size();
            List<float[]> vectors = embedAll(profile, userId, workspaceId,
                    chunks.stream().map(RagChunker.Chunk::text).toList());
            String safeFilename = filename == null || filename.isBlank() ? "upload" : filename;
            int auditedChunks = chunkCount;
            transactions.execute(workspaceId, jdbc -> {
                insertChunks(jdbc, profile, docId, safeFilename, chunks, vectors);
                audit.success(userId, workspaceId, AUDIT_INGEST, docId, auditedChunks, null);
                return null;
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "ok");
            result.put("docId", docId.toString());
            result.put("chunks", chunkCount);
            return result;
        } catch (RuntimeException e) {
            audit.failure(userId, workspaceId, AUDIT_INGEST, docId,
                    chunkCount == 0 ? null : chunkCount, null);
            throw e;
        }
    }

    public Map<String, Object> search(UUID userId, UUID workspaceId, SearchRequest request) {
        return searchInternal(null, userId, workspaceId, request);
    }

    @Override
    public Map<String, Object> searchForRun(UUID runId, UUID userId, UUID workspaceId,
                                            String query, int topK, double minScore) {
        if (runId == null) {
            throw new RagProblem(HttpStatus.BAD_REQUEST, "RAG_RUN_REQUIRED", "Run is required");
        }
        return searchInternal(runId, userId, workspaceId, new SearchRequest(query, topK, minScore));
    }

    private Map<String, Object> searchInternal(UUID runId, UUID userId, UUID workspaceId, SearchRequest request) {
        requireWorkspace(workspaceId);
        if (request == null || request.query() == null || request.query().isBlank()) {
            throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "query is required");
        }
        int hits = 0;
        try {
            RagEmbeddingProfile profile = profiles.resolveForRag(userId, workspaceId);
            int topK = request.topK() == null
                    ? settingInt(userId, workspaceId, "topK", DEFAULT_TOP_K)
                    : request.topK();
            if (topK < 1 || topK > MAX_TOP_K) {
                throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "topK is outside the supported range");
            }
            double minScore = request.minScore() == null
                    ? settingDouble(userId, workspaceId, "minScore", 0.0)
                    : request.minScore();
            if (!Double.isFinite(minScore) || minScore < 0.0 || minScore > 1.0) {
                throw new RagProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "minScore must be between 0 and 1");
            }
            List<float[]> vectors = embedAll(profile, userId, workspaceId, List.of(request.query()), runId);
            String vector = vectorLiteral(vectors.get(0));
            List<Map<String, Object>> results = transactions.execute(workspaceId, jdbc -> {
                List<Map<String, Object>> rows = searchRows(jdbc, profile, vector, topK, minScore);
                audit.success(userId, workspaceId, AUDIT_SEARCH, null, null, rows.size());
                return rows;
            });
            hits = results.size();
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("results", results);
            return response;
        } catch (RuntimeException e) {
            audit.failure(userId, workspaceId, AUDIT_SEARCH, null, null, hits);
            throw e;
        }
    }

    public Map<String, Object> stats(UUID userId, UUID workspaceId) {
        requireWorkspace(workspaceId);
        try {
            RagEmbeddingProfile profile = profiles.resolveForRag(userId, workspaceId);
            Map<String, Object> response = transactions.execute(workspaceId, jdbc -> {
                Integer total = jdbc.queryForObject(
                        "SELECT COUNT(DISTINCT doc_id) FROM document_chunks WHERE " + PARTITION_WHERE,
                        Integer.class,
                        partitionArgs(profile));
                List<Map<String, Object>> documents = jdbc.query(
                        "SELECT doc_id, MAX(filename) AS filename, COUNT(*) AS chunks"
                                + " FROM document_chunks WHERE " + PARTITION_WHERE
                                + " GROUP BY doc_id ORDER BY doc_id LIMIT ?",
                        (rows, index) -> {
                            Map<String, Object> document = new LinkedHashMap<>();
                            document.put("id", rows.getObject("doc_id", UUID.class).toString());
                            document.put("filename", rows.getString("filename"));
                            document.put("chunks", rows.getInt("chunks"));
                            return document;
                        },
                        append(partitionArgs(profile), MAX_DOCUMENTS));
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("totalDocuments", total == null ? 0 : total);
                body.put("documents", documents);
                audit.success(userId, workspaceId, AUDIT_STATS, null, null,
                        total == null ? 0 : total);
                return body;
            });
            return response == null ? Map.of("totalDocuments", 0, "documents", List.of()) : response;
        } catch (RuntimeException e) {
            audit.failure(userId, workspaceId, AUDIT_STATS, null, null, null);
            throw e;
        }
    }

    public Map<String, Object> delete(UUID userId, UUID workspaceId, String rawDocId) {
        requireWorkspace(workspaceId);
        UUID docId = parseDocId(rawDocId);
        boolean deleted;
        try {
            RagEmbeddingProfile profile = profiles.resolveForRag(userId, workspaceId);
            deleted = transactions.execute(workspaceId, jdbc -> {
                int changed = jdbc.update(
                        "DELETE FROM document_chunks WHERE " + PARTITION_WHERE + " AND doc_id = ?",
                        append(partitionArgs(profile), docId));
                if (changed > 0) {
                    audit.success(userId, workspaceId, AUDIT_DELETE, docId, changed, null);
                } else {
                    audit.failure(userId, workspaceId, AUDIT_DELETE, docId, null, null);
                }
                return changed > 0;
            });
        } catch (RuntimeException e) {
            audit.failure(userId, workspaceId, AUDIT_DELETE, docId, null, null);
            throw e;
        }
        if (!deleted) {
            throw new RagProblem(HttpStatus.NOT_FOUND, "RAG_DOCUMENT_NOT_FOUND",
                    "Document not found");
        }
        return Map.of("deleted", true);
    }

    private List<float[]> embedAll(RagEmbeddingProfile profile,
                                   UUID userId, UUID workspaceId, List<String> texts) {
        return embedAll(profile, userId, workspaceId, texts, null);
    }

    private List<float[]> embedAll(RagEmbeddingProfile profile,
                                   UUID userId, UUID workspaceId, List<String> texts, UUID runId) {
        List<float[]> vectors = new ArrayList<>(texts.size());
        int start = 0;
        while (start < texts.size()) {
            int end = start;
            int chars = 0;
            while (end < texts.size()
                    && end - start < RagEmbeddingPort.MAX_BATCH_TEXTS) {
                int next = texts.get(end).length();
                if (end > start && chars + next > RagEmbeddingPort.MAX_BATCH_CHARS) {
                    break;
                }
                chars += next;
                end++;
            }
            if (end == start) {
                end++;
            }
            String lease = credentials.issueRagLease(
                    profile,
                    userId.toString(),
                    workspaceId.toString(),
                    null,
                    runId == null ? null : runId.toString());
            vectors.addAll(runId == null
                    ? embeddings.embed(profile, lease, texts.subList(start, end))
                    : embeddings.embedForRun(profile, lease, texts.subList(start, end), runId.toString()));
            start = end;
        }
        return List.copyOf(vectors);
    }

    private void insertChunks(JdbcTemplate jdbc, RagEmbeddingProfile profile,
                              UUID docId, String filename, List<RagChunker.Chunk> chunks,
                              List<float[]> vectors) {
        if (chunks.size() != vectors.size()) {
            throw new IllegalStateException("Embedding count does not match chunk count");
        }
        List<Object[]> rows = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            RagChunker.Chunk chunk = chunks.get(i);
            Map<String, Object> metadata = Map.of(
                    "chunk_index", chunk.index(),
                    "start_char", chunk.startChar(),
                    "end_char", chunk.endChar());
            rows.add(new Object[] {
                    UUID.randomUUID(),
                    chunk.text(),
                    vectorLiteral(vectors.get(i)),
                    json(metadata),
                    profile.workspaceId(),
                    profile.connectionOwnerType(),
                    profile.connectionOwnerId(),
                    UUID.fromString(profile.providerConnectionId()),
                    profile.apiTypeId(),
                    profile.apiTypeVersion(),
                    profile.modelId(),
                    profile.dimension(),
                    docId,
                    filename
            });
        }
        jdbc.batchUpdate(
                "INSERT INTO document_chunks"
                        + " (id, content, embedding, metadata, workspace_id, connection_owner_type,"
                        + " connection_owner_id, provider_connection_id, api_type_id,"
                        + " api_type_version, model_id, dimension, doc_id, filename)"
                        + " VALUES (?, ?, CAST(? AS vector), CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                rows);
    }

    private List<Map<String, Object>> searchRows(JdbcTemplate jdbc,
                                                 RagEmbeddingProfile profile,
                                                 String vector, int topK, double minScore) {
        Object[] args = new Object[] {
                vector,
                profile.workspaceId(),
                profile.connectionOwnerType(),
                profile.connectionOwnerId(),
                UUID.fromString(profile.providerConnectionId()),
                profile.apiTypeId(),
                profile.apiTypeVersion(),
                profile.modelId(),
                profile.dimension(),
                vector,
                topK
        };
        List<Map<String, Object>> output = new ArrayList<>();
        jdbc.query(
                "SELECT id, doc_id, filename, content, metadata::text AS metadata_json,"
                        + " (embedding <=> CAST(? AS vector)) AS distance"
                        + " FROM document_chunks WHERE " + PARTITION_WHERE
                        + " ORDER BY embedding <=> CAST(? AS vector) LIMIT ?",
                rows -> {
                    double score = round4(1.0 - rows.getDouble("distance"));
                    if (score >= minScore) {
                        Map<String, Object> result = new LinkedHashMap<>();
                        result.put("id", rows.getObject("id", UUID.class).toString());
                        result.put("docId", rows.getObject("doc_id", UUID.class).toString());
                        result.put("filename", rows.getString("filename"));
                        result.put("text", rows.getString("content"));
                        result.put("metadata", metadata(rows.getString("metadata_json")));
                        result.put("score", score);
                        output.add(result);
                    }
                },
                args);
        return List.copyOf(output);
    }

    private Object[] partitionArgs(RagEmbeddingProfile profile) {
        return new Object[] {
                profile.workspaceId(),
                profile.connectionOwnerType(),
                profile.connectionOwnerId(),
                UUID.fromString(profile.providerConnectionId()),
                profile.apiTypeId(),
                profile.apiTypeVersion(),
                profile.modelId(),
                profile.dimension()
        };
    }

    private Map<String, Object> metadata(String raw) {
        try {
            return raw == null || raw.isBlank()
                    ? Map.of()
                    : objectMapper.readValue(raw, new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            throw new IllegalStateException("Stored RAG metadata is not valid JSON", e);
        }
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Could not serialize RAG metadata", e);
        }
    }

    private int settingInt(UUID userId, UUID workspaceId, String key, int fallback) {
        String raw = settings.resolve("rag", key, userId, workspaceId);
        try {
            return raw == null || raw.isBlank() ? fallback : Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private double settingDouble(UUID userId, UUID workspaceId, String key, double fallback) {
        String raw = settings.resolve("rag", key, userId, workspaceId);
        try {
            return raw == null || raw.isBlank() ? fallback : Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static UUID parseDocId(String rawDocId) {
        try {
            return UUID.fromString(rawDocId);
        } catch (RuntimeException e) {
            throw new RagProblem(HttpStatus.NOT_FOUND, "RAG_DOCUMENT_NOT_FOUND",
                    "Document not found");
        }
    }

    private static void requireWorkspace(UUID workspaceId) {
        if (workspaceId == null) {
            throw new RagProblem(HttpStatus.CONFLICT, "WORKSPACE_CONTEXT_REQUIRED", "Workspace context is required");
        }
    }

    private static Object[] append(Object[] values, Object extra) {
        Object[] output = new Object[values.length + 1];
        System.arraycopy(values, 0, output, 0, values.length);
        output[values.length] = extra;
        return output;
    }

    private static String vectorLiteral(float[] vector) {
        StringBuilder literal = new StringBuilder(vector.length * 8).append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                literal.append(',');
            }
            literal.append(Float.toString(vector[i]));
        }
        return literal.append(']').toString();
    }

    private static double round4(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }
}
