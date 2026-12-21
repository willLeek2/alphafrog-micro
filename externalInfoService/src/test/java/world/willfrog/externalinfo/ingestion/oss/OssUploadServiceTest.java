package world.willfrog.externalinfo.ingestion.oss;

import com.aliyun.oss.OSS;
import com.aliyun.oss.ServiceException;
import com.aliyun.oss.model.OSSObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.RagOperationException;
import world.willfrog.externalinfo.ingestion.oss.OssUploadService.OssReadResult;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OssUploadServiceTest {

    private static final String BUCKET = "test-bucket";
    private static final String PREFIX = "alphafrog-rag";

    private OSS oss;
    private OssUploadService service;

    @BeforeEach
    void setUp() {
        oss = mock(OSS.class);
        // 覆写受保护的客户端工厂方法注入桩客户端，测试不发起真实网络请求
        service = new OssUploadService() {
            @Override
            protected OSS buildOssClient() {
                return oss;
            }
        };
        ReflectionTestUtils.setField(service, "endpoint", "oss-internal.example");
        ReflectionTestUtils.setField(service, "bucket", BUCKET);
        ReflectionTestUtils.setField(service, "accessKeyId", "ak");
        ReflectionTestUtils.setField(service, "accessKeySecret", "sk");
        ReflectionTestUtils.setField(service, "pathPrefix", PREFIX);
    }

    private void stubObject(String content) {
        OSSObject object = new OSSObject();
        object.setObjectContent(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
        when(oss.getObject(eq(BUCKET), anyString())).thenReturn(object);
    }

    private static ServiceException serviceException(String errorCode) {
        // SDK 的 errorCode 字段私有且无公开 setter，用匿名子类固定错误码
        return new ServiceException("sdk error: " + errorCode) {
            @Override
            public String getErrorCode() {
                return errorCode;
            }
        };
    }

    // ── 路径与参数校验 ─────────────────────────────────────────

    @Test
    void readObjectShouldRejectBlankKeyWithoutTouchingClient() {
        for (String key : new String[]{null, "   "}) {
            RagOperationException failure = assertThrows(RagOperationException.class,
                    () -> service.readObject(key, 0, 0));
            assertEquals(RagErrorCodes.INVALID_REQUEST, failure.getErrorCode());
            assertEquals(400, failure.getHttpStatus());
        }
        verify(oss, never()).getObject(anyString(), anyString());
    }

    @Test
    void readObjectShouldRejectKeyOutsideKnowledgePrefix() {
        RagOperationException failure = assertThrows(RagOperationException.class,
                () -> service.readObject("other-bucket/doc.md", 0, 0));
        assertEquals(RagErrorCodes.INVALID_REQUEST, failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        verify(oss, never()).getObject(anyString(), anyString());
    }

    @Test
    void readObjectShouldRejectPathTraversal() {
        RagOperationException failure = assertThrows(RagOperationException.class,
                () -> service.readObject(PREFIX + "/../secret.md", 0, 0));
        assertEquals(RagErrorCodes.INVALID_REQUEST, failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        verify(oss, never()).getObject(anyString(), anyString());
    }

    @Test
    void readObjectShouldRejectNegativeOffset() {
        RagOperationException failure = assertThrows(RagOperationException.class,
                () -> service.readObject(PREFIX + "/ann/a.md", -1, 0));
        assertEquals(RagErrorCodes.INVALID_REQUEST, failure.getErrorCode());
        verify(oss, never()).getObject(anyString(), anyString());
    }

    @Test
    void readObjectShouldRejectOffsetBeyondTotalLength() {
        stubObject("0123456789");
        RagOperationException failure = assertThrows(RagOperationException.class,
                () -> service.readObject(PREFIX + "/ann/a.md", 20, 0));
        assertEquals(RagErrorCodes.INVALID_REQUEST, failure.getErrorCode());
        assertTrue(failure.getMessage().contains("超出全文长度"));
        verify(oss).shutdown();
    }

    // ── 窗口计算 ───────────────────────────────────────────────

    @Test
    void readObjectShouldReturnWindowWithNextOffset() {
        stubObject("0123456789");

        OssReadResult result = service.readObject(PREFIX + "/ann/a.md", 2, 3);

        assertEquals("234", result.content());
        assertEquals(2, result.offset());
        assertEquals(5, result.nextOffset());
        assertEquals(10, result.totalLength());
        assertTrue(result.truncated());
        verify(oss).getObject(BUCKET, PREFIX + "/ann/a.md");
        verify(oss).shutdown();
    }

    @Test
    void readObjectShouldReturnMinusOneNextOffsetWhenWindowCoversTail() {
        stubObject("0123456789");

        OssReadResult result = service.readObject(PREFIX + "/ann/a.md", 7, 100);

        assertEquals("789", result.content());
        assertEquals(-1, result.nextOffset());
        assertFalse(result.truncated());
    }

    @Test
    void readObjectShouldSliceByCharacterNotByByte() {
        // 全文 9 个字符（其中"河"是三字节 UTF-8）：按字符偏移保证不把汉字切成乱码
        stubObject("春风河绿岸，柳色新");

        OssReadResult result = service.readObject(PREFIX + "/ann/a.md", 2, 2);

        assertEquals("河绿", result.content());
        assertEquals(9, result.totalLength());
        assertEquals(4, result.nextOffset());
    }

    @Test
    void readObjectShouldUseDefaultLimitWhenLimitIsZero() {
        stubObject("0123456789");

        // limit=0 表示使用默认 20 万字符窗口，全文短于窗口时全量返回
        OssReadResult result = service.readObject(PREFIX + "/ann/a.md", 0, 0);

        assertEquals("0123456789", result.content());
        assertEquals(-1, result.nextOffset());
        assertFalse(result.truncated());
    }

    @Test
    void readObjectShouldClampLimitToMaxWindow() {
        char[] chars = new char[(int) (OssUploadService.MAX_READ_LIMIT + 5)];
        Arrays.fill(chars, 'a');
        stubObject(new String(chars));

        OssReadResult result = service.readObject(PREFIX + "/ann/big.md", 0, 5_000_000);

        // 超过 100 万字符上限按上限截断，下一页从上限处开始
        assertEquals(OssUploadService.MAX_READ_LIMIT, result.content().length());
        assertEquals(OssUploadService.MAX_READ_LIMIT, result.nextOffset());
        assertEquals(OssUploadService.MAX_READ_LIMIT + 5, result.totalLength());
        assertTrue(result.truncated());
    }

    // ── 异常映射 ───────────────────────────────────────────────

    @Test
    void readObjectShouldReturn404DocumentNotFoundOnNoSuchKey() {
        when(oss.getObject(eq(BUCKET), anyString()))
                .thenThrow(serviceException("NoSuchKey"));

        RagOperationException failure = assertThrows(RagOperationException.class,
                () -> service.readObject(PREFIX + "/ann/gone.md", 0, 0));
        assertEquals(RagErrorCodes.DOCUMENT_NOT_FOUND, failure.getErrorCode());
        assertEquals(404, failure.getHttpStatus());
        verify(oss).shutdown();
    }

    @Test
    void readObjectShouldReturn500OnOtherOssServiceException() {
        when(oss.getObject(eq(BUCKET), anyString()))
                .thenThrow(serviceException("AccessDenied"));

        RagOperationException failure = assertThrows(RagOperationException.class,
                () -> service.readObject(PREFIX + "/ann/a.md", 0, 0));
        assertEquals(RagErrorCodes.INTERNAL, failure.getErrorCode());
        assertEquals(500, failure.getHttpStatus());
        verify(oss).shutdown();
    }

    @Test
    void readObjectShouldReturn500OnUnexpectedClientFailure() {
        when(oss.getObject(eq(BUCKET), anyString()))
                .thenThrow(new IllegalStateException("连接超时"));

        RagOperationException failure = assertThrows(RagOperationException.class,
                () -> service.readObject(PREFIX + "/ann/a.md", 0, 0));
        assertEquals(RagErrorCodes.INTERNAL, failure.getErrorCode());
        assertEquals(500, failure.getHttpStatus());
        assertTrue(failure.getMessage().contains("连接超时"));
        verify(oss).shutdown();
    }

    // ── 存在性检查与上传 ───────────────────────────────────────

    @Test
    void doesObjectExistShouldDelegateAndShutdownClient() {
        when(oss.doesObjectExist(BUCKET, PREFIX + "/ann/a.md")).thenReturn(true);
        when(oss.doesObjectExist(BUCKET, PREFIX + "/ann/gone.md")).thenReturn(false);

        assertTrue(service.doesObjectExist(PREFIX + "/ann/a.md"));
        assertFalse(service.doesObjectExist(PREFIX + "/ann/gone.md"));
        verify(oss, times(2)).shutdown();
    }

    @Test
    void doesObjectExistWithSharedClientShouldNotShutdownCallerOwnedClient() {
        // 传入客户端的重载供一次对账建一个客户端反复查询：查完不关，关闭时机由调用方控制
        when(oss.doesObjectExist(BUCKET, PREFIX + "/ann/a.md")).thenReturn(true);
        when(oss.doesObjectExist(BUCKET, PREFIX + "/ann/b.md")).thenReturn(false);

        assertTrue(service.doesObjectExist(oss, PREFIX + "/ann/a.md"));
        assertFalse(service.doesObjectExist(oss, PREFIX + "/ann/b.md"));
        verify(oss, never()).shutdown();
    }

    @Test
    void newClientShouldDelegateToBuildOssClientWithoutClosing() {
        // newClient 是 buildOssClient 的公开入口：一次对账只建一个客户端、用完由调用方关闭
        assertSame(oss, service.newClient());
        verify(oss, never()).shutdown();
    }

    @Test
    void uploadDocShouldBuildKeyUnderPrefixAndShutdownClient() {
        RagUploadDocRequest request = new RagUploadDocRequest();
        request.setDocType("announcement");
        request.setTsCode("600519.SH");
        request.setDate("20260315");
        request.setTitle("年报摘要");
        request.setContent("正文内容");
        request.setFileExtension(".md");

        String ossKey = service.uploadDoc(request);

        assertEquals(PREFIX + "/announcement/600519.SH/20260315_年报摘要.md", ossKey);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(oss).putObject(eq(BUCKET), keyCaptor.capture(), any(InputStream.class));
        assertEquals(ossKey, keyCaptor.getValue());
        verify(oss).shutdown();
    }

    @Test
    void uploadDocShouldSanitizeTitleAndFallbackTsCode() {
        RagUploadDocRequest request = new RagUploadDocRequest();
        request.setDocType("research_report");
        request.setTsCode("  ");
        request.setDate("20260315");
        // 特殊字符与超长标题都要清洗，避免拼出非法对象键
        request.setTitle("研报/标题: v1?" + "长".repeat(80));
        request.setContent("正文");

        String ossKey = service.uploadDoc(request);

        assertTrue(ossKey.startsWith(PREFIX + "/research_report/no_code/20260315_"));
        String fileName = ossKey.substring(ossKey.lastIndexOf('/') + 1);
        String titlePart = fileName.substring("20260315_".length(), fileName.lastIndexOf('.'));
        // 标题清洗成安全字符并截到 60 字符
        assertEquals(60, titlePart.length());
        assertFalse(titlePart.contains("/") || titlePart.contains(":") || titlePart.contains("?"));
        verify(oss).putObject(eq(BUCKET), eq(ossKey), any(InputStream.class));
    }
}
