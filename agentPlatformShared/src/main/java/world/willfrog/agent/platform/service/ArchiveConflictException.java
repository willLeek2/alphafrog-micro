package world.willfrog.agent.platform.service;

import java.util.List;

/**
 * 同序号归档已存在，且正文或元数据与本次写入不同。固定原因码为 {@link ArchiveStepFailure#ARCHIVE_CONFLICT}。
 */
public class ArchiveConflictException extends ArchiveStepFailure {

    private final String runId;
    private final int seq;
    private final List<String> differingFields;

    public ArchiveConflictException(String runId, int seq, List<String> differingFields) {
        super(ARCHIVE_CONFLICT);
        this.runId = runId;
        this.seq = seq;
        this.differingFields = differingFields == null ? List.of() : List.copyOf(differingFields);
    }

    public String runId() {
        return runId;
    }

    public int seq() {
        return seq;
    }

    public List<String> differingFields() {
        return differingFields;
    }
}
