package world.willfrog.agent.platform.form;

/**
 * 技能目录摘要提供者：供使用上报填写 {@code skill_catalog_digest} 与 {@code skill_catalog_digest_error}。
 *
 * <p>接口放在共享模块以保持依赖方向（上报器不依赖沙箱客户端）；实现放在 agentLangchainService，
 * 经 Dubbo 调沙箱 {@code GetSkillCatalogDigest} 并缓存 60 秒。实现不存在或调用失败时返回
 * {@link Digest#unavailable(String)}，不抛异常、不阻断上报。</p>
 */
public interface SkillCatalogDigestProvider {

    /** 摘要结果：成功时 error 为空；失败时 digest 为空、error 写明原因。 */
    record Digest(String digest, String error) {
        public static Digest available(String digest) {
            return new Digest(digest == null ? "" : digest, "");
        }

        public static Digest unavailable(String error) {
            return new Digest("", error == null ? "" : error);
        }
    }

    /** 读取当前技能目录摘要；不可用时返回带原因的空摘要。 */
    Digest currentDigest();
}
