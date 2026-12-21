package world.willfrog.externalinfo.channel;

import java.util.ArrayList;
import java.util.List;

/**
 * 渠道提供者执行查询的统一入参。
 * 网页搜索与知识库检索共用同一结构，后续接入的新数据源按需读取其中字段。
 */
public record ChannelQueryRequest(
        String channelId,
        String query,
        String scene,
        String backend,
        String strength,
        boolean skipHotCache,
        boolean skipRagPrefetch,
        String timeRangeStart,
        String timeRangeEnd,
        int maxResults,
        String runId,
        String userId,
        byte[] runtimeCallContext,
        byte[] promptSelection,
        List<String> allowedSources,
        List<String> ragPrefetchDocTypes,
        String docType,
        List<String> docTypes,
        String tsCode,
        String indName,
        int topK
) {

    public ChannelQueryRequest {
        channelId = nvl(channelId);
        query = nvl(query);
        scene = nvl(scene);
        backend = nvl(backend);
        strength = nvl(strength);
        timeRangeStart = nvl(timeRangeStart);
        timeRangeEnd = nvl(timeRangeEnd);
        runId = nvl(runId);
        userId = nvl(userId);
        runtimeCallContext = runtimeCallContext == null ? new byte[0] : runtimeCallContext.clone();
        promptSelection = promptSelection == null ? new byte[0] : promptSelection.clone();
        allowedSources = allowedSources == null ? List.of() : List.copyOf(allowedSources);
        ragPrefetchDocTypes = ragPrefetchDocTypes == null ? List.of() : List.copyOf(ragPrefetchDocTypes);
        docType = nvl(docType);
        docTypes = docTypes == null ? List.of() : List.copyOf(docTypes);
        tsCode = nvl(tsCode);
        indName = nvl(indName);
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String channelId;
        private String query;
        private String scene;
        private String backend;
        private String strength;
        private boolean skipHotCache;
        private boolean skipRagPrefetch;
        private String timeRangeStart;
        private String timeRangeEnd;
        private int maxResults;
        private String runId;
        private String userId;
        private byte[] runtimeCallContext;
        private byte[] promptSelection;
        private List<String> allowedSources;
        private List<String> ragPrefetchDocTypes;
        private String docType;
        private List<String> docTypes;
        private String tsCode;
        private String indName;
        private int topK;

        public Builder channelId(String value) {
            this.channelId = value;
            return this;
        }

        public Builder query(String value) {
            this.query = value;
            return this;
        }

        public Builder scene(String value) {
            this.scene = value;
            return this;
        }

        public Builder backend(String value) {
            this.backend = value;
            return this;
        }

        public Builder strength(String value) {
            this.strength = value;
            return this;
        }

        public Builder skipHotCache(boolean value) {
            this.skipHotCache = value;
            return this;
        }

        public Builder skipRagPrefetch(boolean value) {
            this.skipRagPrefetch = value;
            return this;
        }

        public Builder timeRangeStart(String value) {
            this.timeRangeStart = value;
            return this;
        }

        public Builder timeRangeEnd(String value) {
            this.timeRangeEnd = value;
            return this;
        }

        public Builder maxResults(int value) {
            this.maxResults = value;
            return this;
        }

        public Builder runId(String value) {
            this.runId = value;
            return this;
        }

        public Builder userId(String value) {
            this.userId = value;
            return this;
        }

        public Builder runtimeCallContext(byte[] value) {
            this.runtimeCallContext = value;
            return this;
        }

        public Builder promptSelection(byte[] value) {
            this.promptSelection = value;
            return this;
        }

        public Builder allowedSources(List<String> value) {
            this.allowedSources = value == null ? null : new ArrayList<>(value);
            return this;
        }

        public Builder ragPrefetchDocTypes(List<String> value) {
            this.ragPrefetchDocTypes = value == null ? null : new ArrayList<>(value);
            return this;
        }

        public Builder docType(String value) {
            this.docType = value;
            return this;
        }

        public Builder docTypes(List<String> value) {
            this.docTypes = value == null ? null : new ArrayList<>(value);
            return this;
        }

        public Builder tsCode(String value) {
            this.tsCode = value;
            return this;
        }

        public Builder indName(String value) {
            this.indName = value;
            return this;
        }

        public Builder topK(int value) {
            this.topK = value;
            return this;
        }

        public ChannelQueryRequest build() {
            return new ChannelQueryRequest(channelId, query, scene, backend, strength, skipHotCache,
                    skipRagPrefetch, timeRangeStart, timeRangeEnd, maxResults, runId, userId,
                    runtimeCallContext, promptSelection, allowedSources, ragPrefetchDocTypes,
                    docType, docTypes, tsCode, indName, topK);
        }
    }
}
