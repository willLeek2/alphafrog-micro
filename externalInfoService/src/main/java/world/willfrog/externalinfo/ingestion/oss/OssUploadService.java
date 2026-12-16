package world.willfrog.externalinfo.ingestion.oss;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.ServiceException;
import com.aliyun.oss.model.OSSObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import world.willfrog.externalinfo.ingestion.RagErrorCodes;
import world.willfrog.externalinfo.ingestion.RagOperationException;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * 通过 VPC 内网 endpoint 访问阿里云 OSS：上传文档正文、按窗口读取已存正文、检查对象存在性。
 *
 * <p>AK/SK 仅保存在服务端环境变量，本地脚本无需持有凭证。</p>
 */
@Service
@Slf4j
public class OssUploadService {

    private static final Pattern UNSAFE_CHARS = Pattern.compile("[^\\w\\u4e00-\\u9fff-]");

    /** 读取正文时的默认窗口（字符数）。 */
    static final long DEFAULT_READ_LIMIT = 200_000;

    /** 读取正文时的窗口上限（字符数）。 */
    static final long MAX_READ_LIMIT = 1_000_000;

    @Value("${alphafrog.rag.oss.endpoint}")
    private String endpoint;

    @Value("${alphafrog.rag.oss.bucket}")
    private String bucket;

    @Value("${alphafrog.rag.oss.access-key-id}")
    private String accessKeyId;

    @Value("${alphafrog.rag.oss.access-key-secret}")
    private String accessKeySecret;

    @Value("${alphafrog.rag.oss.path-prefix:alphafrog-rag}")
    private String pathPrefix;

    /**
     * 上传文档内容到 OSS，返回 object key。
     *
     * @param req 上传请求，包含文档类型、股票代码、日期、标题、内容、文件扩展名
     * @return object key，例如 "alphafrog-rag/ann/000001.SZ/20260315_标题.md"
     */
    public String uploadDoc(RagUploadDocRequest req) {
        String ext = (req.getFileExtension() != null && !req.getFileExtension().isBlank())
                ? req.getFileExtension() : ".md";
        String safeTitle = UNSAFE_CHARS.matcher(req.getTitle()).replaceAll("_");
        if (safeTitle.length() > 60) {
            safeTitle = safeTitle.substring(0, 60);
        }
        String tsCode = (req.getTsCode() != null && !req.getTsCode().isBlank())
                ? req.getTsCode() : "no_code";

        String ossKey = String.format("%s/%s/%s/%s_%s%s",
                pathPrefix, req.getDocType(), tsCode, req.getDate(), safeTitle, ext);

        OSS ossClient = buildOssClient();
        try {
            byte[] contentBytes = req.getContent().getBytes(StandardCharsets.UTF_8);
            ossClient.putObject(bucket, ossKey, new ByteArrayInputStream(contentBytes));
            log.info("[OssUploadService] Uploaded docType={} tsCode={} date={} ossKey={}",
                    req.getDocType(), tsCode, req.getDate(), ossKey);
        } finally {
            ossClient.shutdown();
        }

        return ossKey;
    }

    /**
     * 读取知识库对象正文的一个字符窗口，供读原文接口与补偿扫描使用。
     *
     * <p>每次新建客户端读整个对象再按字符截取窗口；offset / limit 的单位是字符
     * （Java 的 String 字符），避免把一个汉字切成两半。limit 为 0 时取默认 20 万字符，
     * 超过 100 万按 100 万截断。</p>
     *
     * @throws RagOperationException INVALID_REQUEST（路径越权或 offset 越界）、
     *                              DOCUMENT_NOT_FOUND（对象不存在）、INTERNAL（其他读取失败）
     */
    public OssReadResult readObject(String ossKey, long offset, long limit) {
        if (ossKey == null || ossKey.isBlank()) {
            throw new RagOperationException(RagErrorCodes.INVALID_REQUEST, 400, "ossKey is required");
        }
        String key = ossKey.trim();
        String prefix = pathPrefix + "/";
        // 含 ".." 的路径一律拒绝是有意的取舍：文件名本身带 ".." 的合法对象也会被拒绝，
        // 换来的是不依赖各对象存储实现路径规范化的差异、彻底杜绝前缀穿越
        if (!key.startsWith(prefix) || key.contains("..")) {
            throw new RagOperationException(RagErrorCodes.INVALID_REQUEST, 400,
                    "只允许读取知识库前缀 " + prefix + " 下的对象，且路径不得包含 ..");
        }
        if (offset < 0) {
            throw new RagOperationException(RagErrorCodes.INVALID_REQUEST, 400, "offset 不能为负数");
        }
        long effectiveLimit = limit <= 0 ? DEFAULT_READ_LIMIT : Math.min(limit, MAX_READ_LIMIT);

        OSS ossClient = buildOssClient();
        try {
            OSSObject object = ossClient.getObject(bucket, key);
            String full;
            try (InputStream in = object.getObjectContent()) {
                full = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            long totalLength = full.length();
            if (offset > totalLength) {
                throw new RagOperationException(RagErrorCodes.INVALID_REQUEST, 400,
                        "offset " + offset + " 超出全文长度 " + totalLength);
            }
            long end = Math.min(offset + effectiveLimit, totalLength);
            String content = full.substring((int) offset, (int) end);
            long nextOffset = end < totalLength ? end : -1;
            return new OssReadResult(content, offset, nextOffset, totalLength, nextOffset != -1);
        } catch (RagOperationException e) {
            throw e;
        } catch (ServiceException e) {
            // 本仓库的 OSS SDK 版本没有 NoSuchKeyException 类，对象不存在以错误码 NoSuchKey（HTTP 404）出现
            if ("NoSuchKey".equalsIgnoreCase(e.getErrorCode())) {
                log.info("[OssUploadService] 对象不存在: {}", key);
                throw new RagOperationException(RagErrorCodes.DOCUMENT_NOT_FOUND, 404,
                        "对象不存在: " + key);
            }
            log.warn("[OssUploadService] 读取对象失败: key={}, errorCode={}", key, e.getErrorCode());
            throw new RagOperationException(RagErrorCodes.INTERNAL, 500,
                    "对象存储读取失败: " + e.getErrorCode());
        } catch (Exception e) {
            log.warn("[OssUploadService] 读取对象失败: key={}, error={}", key, e.getMessage());
            throw new RagOperationException(RagErrorCodes.INTERNAL, 500,
                    "对象存储读取失败: " + safeMessage(e), e);
        } finally {
            ossClient.shutdown();
        }
    }

    /** 检查知识库对象是否存在；查询本身失败时异常向上抛，由调用方区分"缺失"与"检查失败"。 */
    public boolean doesObjectExist(String ossKey) {
        String key = ossKey == null ? "" : ossKey.trim();
        OSS ossClient = buildOssClient();
        try {
            return ossClient.doesObjectExist(bucket, key);
        } finally {
            ossClient.shutdown();
        }
    }

    /**
     * 用调用方传入的客户端检查对象是否存在；不负责关闭客户端。
     *
     * <p>供一次对账建一个客户端、反复查询多条记录的场景使用，避免每条记录
     * 都重新建连与 TLS 握手；关闭时机由建客户端的调用方统一控制。</p>
     */
    public boolean doesObjectExist(OSS ossClient, String ossKey) {
        String key = ossKey == null ? "" : ossKey.trim();
        return ossClient.doesObjectExist(bucket, key);
    }

    /**
     * 新建一个供批量操作复用的内网 OSS 客户端，由调用方用完后自行 shutdown。
     *
     * <p>内部仍走受保护的 {@link #buildOssClient()}，测试注入桩客户端的口子不变；
     * 对账这类一次要查上百条记录的调用方，只用建一次客户端。</p>
     */
    public OSS newClient() {
        return buildOssClient();
    }

    /** 新建内网 OSS 客户端；拆成独立方法便于测试注入桩客户端（与上传同口径）。 */
    protected OSS buildOssClient() {
        return new OSSClientBuilder().build(endpoint, accessKeyId, accessKeySecret);
    }

    /** 读取正文窗口的结果。 */
    public record OssReadResult(String content, long offset, long nextOffset, long totalLength,
                                boolean truncated) {
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
