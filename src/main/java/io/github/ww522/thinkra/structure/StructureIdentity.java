package io.github.ww522.thinkra.structure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** E02紧凑JSON/UTF-8/Java UUID v3契约；不改legacy片段公式，不负责账号授权。 */
public final class StructureIdentity {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Scope(UUID knowledgeBaseId, String sourceId) {
        public Scope {
            if (knowledgeBaseId == null || sourceId == null || sourceId.isBlank()) {
                throw new IllegalArgumentException("知识库及来源标识不能为空。");
            }
        }
    }

    public record EmbeddingProfile(String provider, String model, String revision, int dimensions, String distance) {
        public EmbeddingProfile {
            if (List.of(provider, model, revision, distance).stream().anyMatch(String::isBlank) || dimensions < 1) {
                throw new IllegalArgumentException("Embedding profile必须明确且维度为正数。");
            }
        }
    }

    public record Version(Scope scope, String sourceVersionId, String indexGenerationId, String format,
                          String byteHash, String textHash, String parserVersion, String normalizationVersion,
                          String sectionPolicy, String chunkingVersion, String enrichmentVersion,
                          EmbeddingProfile embeddingProfile) {}

    public static Version version(Scope scope, String format, String byteHash, String textHash,
                                  String parserVersion, String normalizationVersion, String sectionPolicy,
                                  String chunkingVersion, String enrichmentVersion, EmbeddingProfile embedding) {
        if (!byteHash.matches("[0-9a-f]{64}") || !textHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("原件/正文必须提供SHA-256，不能猜测旧资料字节指纹。");
        }
        if (List.of(format, parserVersion, normalizationVersion, sectionPolicy, chunkingVersion, enrichmentVersion)
                .stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("解析及结构版本不能为空。");
        }
        String source = id("source-version", scope.knowledgeBaseId().toString(), scope.sourceId(), format,
                byteHash, parserVersion, normalizationVersion, textHash);
        String generation = id("index-generation", source, sectionPolicy, chunkingVersion, enrichmentVersion,
                embedding.provider(), embedding.model(), embedding.revision(), embedding.dimensions(), embedding.distance());
        return new Version(scope, source, generation, format, byteHash, textHash, parserVersion, normalizationVersion,
                sectionPolicy, chunkingVersion, enrichmentVersion, embedding);
    }

    public static String id(String kind, Object... parts) {
        List<Object> frame = new ArrayList<>(List.of("e02-id-v1", kind));
        for (Object part : parts) {
            if (!(part instanceof String) && !(part instanceof Integer)) {
                throw new IllegalArgumentException("身份帧仅支持明确排序的字符串与整数。");
            }
            frame.add(part);
        }
        try {
            // String writer后转UTF-8，保留扩展Unicode，不把代理对改为另一套转义身份帧。
            return UUID.nameUUIDFromBytes(JSON.writeValueAsString(frame).getBytes(StandardCharsets.UTF_8)).toString();
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
