package world.willfrog.alphafrogmicro.common.component;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.model.IndexesQuery;
import com.meilisearch.sdk.model.Results;
import com.meilisearch.sdk.model.Settings;
import com.meilisearch.sdk.model.TaskInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ensurePrimaryKey 的主键回读校验测试。
 *
 * MeiliSearch SDK 的 waitForTask 遇到任务 FAILED 也不会抛异常，
 * 所以重建后必须回读主键，只有结果与期望值一致才算成功。
 */
class MeiliSearchIndexManagerEnsurePrimaryKeyTest {

    private static final String INDEX_NAME = "test-index";
    private static final String EXPECTED_PRIMARY_KEY = "id";
    private static final String OLD_PRIMARY_KEY = "ts_code";

    @Test
    void succeedsWhenRebuiltPrimaryKeyMatchesExpected() throws Exception {
        Client client = mock(Client.class);
        Index existingIndex = mock(Index.class);
        Index rebuiltIndex = mock(Index.class);
        stubExistingIndex(client, existingIndex);
        // 重建前后两次 getIndex：第一次读到旧主键，重建后读到新主键
        when(client.getIndex(INDEX_NAME)).thenReturn(existingIndex, rebuiltIndex);
        when(existingIndex.getPrimaryKey()).thenReturn(OLD_PRIMARY_KEY);
        when(rebuiltIndex.getPrimaryKey()).thenReturn(EXPECTED_PRIMARY_KEY);
        when(existingIndex.getSettings()).thenReturn(new Settings());

        TaskInfo deleteTask = mock(TaskInfo.class);
        when(deleteTask.getTaskUid()).thenReturn(1);
        when(client.deleteIndex(INDEX_NAME)).thenReturn(deleteTask);

        TaskInfo createTask = mock(TaskInfo.class);
        when(createTask.getTaskUid()).thenReturn(2);
        when(client.createIndex(INDEX_NAME, EXPECTED_PRIMARY_KEY)).thenReturn(createTask);

        when(client.index(INDEX_NAME)).thenReturn(existingIndex, rebuiltIndex);
        TaskInfo settingsTask = mock(TaskInfo.class);
        when(settingsTask.getTaskUid()).thenReturn(3);
        when(rebuiltIndex.updateSettings(any(Settings.class))).thenReturn(settingsTask);

        MeiliSearchIndexManager manager =
                new MeiliSearchIndexManager(client, INDEX_NAME, null, null, null);

        assertTrue(manager.ensurePrimaryKey(EXPECTED_PRIMARY_KEY));
        // 删除、创建、恢复设置三个任务都被等待过
        verify(existingIndex).waitForTask(eq(1), anyInt(), anyInt());
        verify(rebuiltIndex).waitForTask(eq(2), anyInt(), anyInt());
        verify(rebuiltIndex).waitForTask(eq(3), anyInt(), anyInt());
    }

    @Test
    void throwsWhenRebuiltPrimaryKeyStillMismatched() throws Exception {
        Client client = mock(Client.class);
        Index existingIndex = mock(Index.class);
        Index rebuiltIndex = mock(Index.class);
        stubExistingIndex(client, existingIndex);
        when(client.getIndex(INDEX_NAME)).thenReturn(existingIndex, rebuiltIndex);
        when(existingIndex.getPrimaryKey()).thenReturn(OLD_PRIMARY_KEY);
        // 任务等待都正常返回，但 MeiliSearch 实际没有把主键改过来
        when(rebuiltIndex.getPrimaryKey()).thenReturn(OLD_PRIMARY_KEY);
        when(existingIndex.getSettings()).thenReturn(new Settings());

        TaskInfo deleteTask = mock(TaskInfo.class);
        when(deleteTask.getTaskUid()).thenReturn(1);
        when(client.deleteIndex(INDEX_NAME)).thenReturn(deleteTask);

        TaskInfo createTask = mock(TaskInfo.class);
        when(createTask.getTaskUid()).thenReturn(2);
        when(client.createIndex(INDEX_NAME, EXPECTED_PRIMARY_KEY)).thenReturn(createTask);

        when(client.index(INDEX_NAME)).thenReturn(existingIndex, rebuiltIndex);
        TaskInfo settingsTask = mock(TaskInfo.class);
        when(settingsTask.getTaskUid()).thenReturn(3);
        when(rebuiltIndex.updateSettings(any(Settings.class))).thenReturn(settingsTask);

        MeiliSearchIndexManager manager =
                new MeiliSearchIndexManager(client, INDEX_NAME, null, null, null);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> manager.ensurePrimaryKey(EXPECTED_PRIMARY_KEY));
        assertTrue(error.getMessage().contains("不一致"),
                "主键回读不一致时必须抛出 IllegalStateException");
    }

    @SuppressWarnings("unchecked")
    private static void stubExistingIndex(Client client, Index existingIndex) throws Exception {
        Results<Index> indexes = mock(Results.class);
        when(indexes.getResults()).thenReturn(new Index[]{existingIndex});
        when(existingIndex.getUid()).thenReturn(INDEX_NAME);
        when(client.getIndexes(any(IndexesQuery.class))).thenReturn(indexes);
    }
}
