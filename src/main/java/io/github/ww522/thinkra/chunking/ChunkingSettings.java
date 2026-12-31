package io.github.ww522.thinkra.chunking;

/** 字符按Unicode码点计；token采用CL100K_BASE估计，不等于供应商计费token。 */
public record ChunkingSettings(int maxChars, int overlapChars, int maxTokens, int maxChunks) {
    public ChunkingSettings {
        if (maxChars < 32
                || maxChars > 8000
                || overlapChars < 0
                || overlapChars >= maxChars / 2
                || maxTokens < 16
                || maxTokens > 8000
                || maxChunks < 1
                || maxChunks > 200) {
            throw new IllegalArgumentException("Invalid RAG chunking limits");
        }
    }

    public static ChunkingSettings defaults() {
        return new ChunkingSettings(500, 80, 800, 200);
    }

    public String pipelineVersion() {
        return "structure-recursive-v1-c"
                + maxChars
                + "-o"
                + overlapChars
                + "-t"
                + maxTokens
                + "-n"
                + maxChunks
                + "-keywords5";
    }
}
