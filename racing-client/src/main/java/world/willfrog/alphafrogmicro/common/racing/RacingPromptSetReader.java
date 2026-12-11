package world.willfrog.alphafrogmicro.common.racing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptTemplateRenderer;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionBody;
import world.willfrog.racing.idl.PromptInstructionSource;
import world.willfrog.racing.idl.PromptSelection;
import world.willfrog.racing.idl.PromptSetMember;
import world.willfrog.racing.idl.PromptSetVersion;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptVersion;
import world.willfrog.racing.idl.PromptVersionRead;
import world.willfrog.racing.idl.PromptVersionRef;
import world.willfrog.racing.idl.ReadPromptSetVersionRequest;
import world.willfrog.racing.idl.ReadPromptVersionsRequest;
import world.willfrog.racing.idl.RootIdentity;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.TargetIdentity;

/** 按已确认的根集合读取所需片段及其来源；已缓存的不可变版本不再远程读取。 */
public final class RacingPromptSetReader {
    private final RacingPromptClient client;
    private final RacingPromptVersionCache cache;

    public RacingPromptSetReader(RacingPromptClient client) {
        this(client, new RacingPromptVersionCache());
    }

    public RacingPromptSetReader(RacingPromptClient client, RacingPromptVersionCache cache) {
        this.client = Objects.requireNonNull(client, "client");
        this.cache = Objects.requireNonNull(cache, "cache");
    }

    /** 业务提供片段名称和预期用途，用于核对集合成员。 */
    public Map<String, PromptVersionBody> readFragments(RuntimeCallContext context, PromptSelection binding,
                                                       Map<String, String> expectedPurposes) {
        require(context != null && binding != null && !binding.getSelectionId().isBlank(),
                "读取集合片段缺少已确认根选择");
        require(expectedPurposes != null && !expectedPurposes.isEmpty(), "读取集合片段缺少业务用途清单");
        Map<String, String> expected = new LinkedHashMap<>(expectedPurposes);
        expected.forEach((fragment, purpose) -> require(fragment != null && !fragment.isBlank()
                && purpose != null && !purpose.isBlank(), "业务片段名称及预期用途不能为空"));
        require(context.hasRoot() && context.hasTarget(), "读取集合片段缺少根或逻辑目标");
        require(binding.hasRoot() && sameRoot(binding.getRoot(), context.getRoot()),
                "传入的集合绑定与当前根归属不一致");
        require(binding.hasTarget() && sameLogicalTarget(binding.getTarget(), context.getTarget()),
                "传入的集合绑定与当前逻辑目标不一致");
        require(binding.hasSelectedTarget() && binding.getSelectedTarget().hasPromptSetVersion(),
                "根选择不是具体集合版本");
        PromptSetVersionRef setRef = binding.getSelectedTarget().getPromptSetVersion();
        require(setRef.getVersion() > 0, "根选择缺少不可变集合版本号");

        PromptSetVersion set = readSet(context, setRef);
        Map<String, PromptSetMember> members = new LinkedHashMap<>();
        set.getMembersList().forEach(member -> members.put(member.getFragmentName(), member));
        List<PromptSetMember> requiredMembers = new ArrayList<>();
        List<PromptVersionRead> versionReads = new ArrayList<>();
        expected.forEach((fragment, purpose) -> {
            PromptSetMember member = members.get(fragment);
            require(member != null, "所选集合缺少业务片段：" + fragment);
            require(purpose.equals(member.getExpectedPurpose()), "所选集合片段用途不符：" + fragment);
            requiredMembers.add(member);
            versionReads.add(PromptVersionRead.newBuilder().setVersion(member.getVersion()).setExpectedPurpose(purpose).build());
        });
        List<PromptVersion> versions = readVersions(context, versionReads);
        Map<String, PromptVersionBody> result = new LinkedHashMap<>();
        for (int i = 0; i < requiredMembers.size(); i++) {
            PromptSetMember member = requiredMembers.get(i);
            PromptInstructionSource source = PromptInstructionSource.newBuilder().setVersion(member.getVersion())
                    .setSelectionId(binding.getSelectionId()).setSelectionKey(binding.getSelectionKey())
                    .setPromptSetVersion(set.getReference()).setFragmentName(member.getFragmentName()).build();
            if (binding.getOrigin().hasExperiment()) {
                source = source.toBuilder().setExperiment(binding.getOrigin().getExperiment()).build();
            } else {
                source = source.toBuilder().setOrdinaryDefaultSource(binding.getOrigin().getValueSource()).build();
            }
            result.put(member.getFragmentName(), RacingPromptClient.toVersionBody(versions.get(i), source));
        }
        return Collections.unmodifiableMap(result);
    }

    /** 读取集合全部成员正文；命中缓存的版本不再远程读取。 */
    public Map<String, String> readMemberBodies(RuntimeCallContext context, PromptSetVersionRef version) {
        PromptSetVersion set = readSet(context, version);
        List<PromptVersionRead> versionReads = new ArrayList<>();
        List<String> names = new ArrayList<>();
        set.getMembersList().forEach(member -> {
            names.add(member.getFragmentName());
            versionReads.add(PromptVersionRead.newBuilder().setVersion(member.getVersion())
                    .setExpectedPurpose(member.getExpectedPurpose()).build());
        });
        require(!names.isEmpty(), "默认集合没有成员");
        List<PromptVersion> versions = readVersions(context, versionReads);
        Map<String, String> bodies = new LinkedHashMap<>();
        for (int i = 0; i < names.size(); i++) {
            bodies.put(names.get(i), versions.get(i).getBody());
        }
        return Collections.unmodifiableMap(bodies);
    }

    /** 命中缓存则不再远程读取集合版本定义。 */
    public PromptSetVersion readSet(RuntimeCallContext context, PromptSetVersionRef version) {
        require(context != null && version != null && version.getVersion() > 0, "读取集合缺少上下文或明确版本");
        PromptSetVersion cached = cache.set(version);
        if (cached != null) {
            return cached;
        }
        PromptSetVersion loaded = client.readSet(ReadPromptSetVersionRequest.newBuilder().setContext(context)
                .setVersion(version).build());
        cache.putSet(loaded);
        return loaded;
    }

    /** 仅返回所请求片段的来源；渲染失败时停止读取。 */
    public Map<String, PromptText> renderFragments(RuntimeCallContext context, PromptSelection binding,
                                                  Map<String, String> expectedPurposes,
                                                  Map<String, Map<String, String>> values) {
        Map<String, PromptVersionBody> bodies = readFragments(context, binding, expectedPurposes);
        Map<String, PromptText> rendered = new LinkedHashMap<>();
        bodies.forEach((fragment, body) -> rendered.put(fragment, PromptTemplateRenderer.render(body,
                values == null ? Map.of() : values.getOrDefault(fragment, Map.of()))));
        return Collections.unmodifiableMap(rendered);
    }

    private List<PromptVersion> readVersions(RuntimeCallContext context, List<PromptVersionRead> items) {
        List<PromptVersion> result = new ArrayList<>(items.size());
        List<Integer> missing = new ArrayList<>();
        ReadPromptVersionsRequest.Builder request = ReadPromptVersionsRequest.newBuilder().setContext(context);
        for (int i = 0; i < items.size(); i++) {
            PromptVersionRead item = items.get(i);
            PromptVersion cached = cache.version(item.getVersion());
            if (cached != null) {
                require(sameVersion(item.getVersion(), cached.getReference()), "缓存提示词的资源范围或版本不一致");
                require(item.getExpectedPurpose().equals(cached.getPurpose()), "提示词用途不一致");
                result.add(cached);
            } else {
                result.add(null);
                missing.add(i);
                request.addVersions(item);
            }
        }
        if (missing.isEmpty()) {
            return result;
        }
        List<PromptVersion> loaded = client.readVersions(request.build());
        require(loaded.size() == missing.size(), "提示词返回数量与请求不一致");
        for (int i = 0; i < missing.size(); i++) {
            PromptVersion version = loaded.get(i);
            cache.putVersion(version);
            result.set(missing.get(i), version);
        }
        return result;
    }

    private static boolean sameVersion(PromptVersionRef expected, PromptVersionRef actual) {
        return expected.getScope().getEnvironment().equals(actual.getScope().getEnvironment())
                && expected.getScope().getScopeInstanceId().equals(actual.getScope().getScopeInstanceId())
                && expected.getPromptId().equals(actual.getPromptId())
                && expected.getVersion() == actual.getVersion();
    }

    private static boolean sameRoot(RootIdentity expected, RootIdentity actual) {
        return expected.getOwnerNamespace().equals(actual.getOwnerNamespace())
                && expected.getOwnerKind().equals(actual.getOwnerKind())
                && expected.getOwnerScopeInstanceId().equals(actual.getOwnerScopeInstanceId())
                && expected.getOwnerRouteTag().equals(actual.getOwnerRouteTag())
                && expected.getRootId().equals(actual.getRootId());
    }

    private static boolean sameLogicalTarget(TargetIdentity expected, TargetIdentity actual) {
        return expected.getEnvironment().equals(actual.getEnvironment())
                && expected.getTargetScopeInstanceId().equals(actual.getTargetScopeInstanceId())
                && expected.getTargetRouteTag().equals(actual.getTargetRouteTag());
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_UNREADABLE, reason);
        }
    }
}
