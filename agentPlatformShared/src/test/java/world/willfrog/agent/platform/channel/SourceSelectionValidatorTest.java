package world.willfrog.agent.platform.channel;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.AgentSourceInvalidException;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.externalinfo.channel.ChannelFamily;
import world.willfrog.externalinfo.channel.ChannelScopeType;
import world.willfrog.externalinfo.channel.DynamicChannelDescriptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceSelectionValidatorTest {

    private static final DynamicChannelDescriptor EXTERNAL_INFO = new DynamicChannelDescriptor(
            "external_info", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL,
            "外部资讯搜索", "通过外部资讯服务检索公开网页资讯", true, "按所选搜索后端单次计费",
            "allowedSearchSources", 0, List.of());

    private static final DynamicChannelDescriptor OTHER_SEARCH = new DynamicChannelDescriptor(
            "other_search", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL,
            "其他搜索", "其他", true, "", "allowedSearchSources", 0, List.of());

    private static final DynamicChannelDescriptor ANNOUNCEMENT = new DynamicChannelDescriptor(
            "announcement", ChannelFamily.KNOWLEDGE_BASE, ChannelScopeType.DOC_TYPE,
            "上市公司公告", "沪深港公告原文", true, "", "allowedRetrievalSources", 5,
            List.of("announcement"));

    private static final DynamicChannelDescriptor RESEARCH_REPORT = new DynamicChannelDescriptor(
            "research_report", ChannelFamily.KNOWLEDGE_BASE, ChannelScopeType.DOC_TYPE,
            "券商研究报告", "行业与公司研报", true, "", "allowedRetrievalSources", 10,
            List.of("research_report"));

    private static final DynamicChannelDescriptor UNAVAILABLE_REPORT = new DynamicChannelDescriptor(
            "research_report", ChannelFamily.KNOWLEDGE_BASE, ChannelScopeType.DOC_TYPE,
            "券商研究报告", "行业与公司研报", false, "", "allowedRetrievalSources", 10,
            List.of("research_report"));

    private UserCapabilities capabilities(List<String> searchSources, List<String> retrievalSources) {
        return UserCapabilities.builder()
                .roleKey("general_research")
                .allowedSearchSources(searchSources)
                .allowedRetrievalSources(retrievalSources)
                .build();
    }

    private List<DynamicChannelDescriptor> catalog() {
        return List.of(EXTERNAL_INFO, OTHER_SEARCH, ANNOUNCEMENT, RESEARCH_REPORT);
    }

    @Test
    void disabledFeaturesIgnoreAndClearSources() {
        SourceSelectionValidator.RawSelection raw = new SourceSelectionValidator.RawSelection(
                false, List.of("bogus"), false, List.of("bogus_doc"));
        SourceSelectionValidator.NormalizedSelection result = SourceSelectionValidator.validate(
                raw, capabilities(List.of("external_info"), List.of("announcement")), true, catalog());

        assertFalse(result.webSearchEnabled());
        assertTrue(result.webSearchSources().isEmpty());
        assertFalse(result.smartRetrievalEnabled());
        assertTrue(result.smartRetrievalSources().isEmpty());
    }

    @Test
    void omittedSourcesAreAutoFilledWithAllowedAndAvailableChannels() {
        DynamicChannelDescriptor unavailableOther = new DynamicChannelDescriptor(
                "other_search", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL,
                "其他搜索", "其他", false, "", "allowedSearchSources", 0, List.of());
        SourceSelectionValidator.RawSelection raw = new SourceSelectionValidator.RawSelection(
                true, null, true, null);
        SourceSelectionValidator.NormalizedSelection result = SourceSelectionValidator.validate(
                raw,
                capabilities(List.of("external_info", "other_search"), List.of("announcement", "research_report")),
                true,
                List.of(EXTERNAL_INFO, unavailableOther, ANNOUNCEMENT, RESEARCH_REPORT));

        assertTrue(result.webSearchEnabled());
        assertEquals(List.of("external_info"), result.webSearchSources());
        assertTrue(result.smartRetrievalEnabled());
        assertEquals(List.of("announcement", "research_report"), result.smartRetrievalSources());
    }

    @Test
    void explicitEmptyArrayIsRejected() {
        SourceSelectionValidator.RawSelection raw = new SourceSelectionValidator.RawSelection(
                true, List.of(), false, null);
        assertThrows(AgentSourceInvalidException.class, () -> SourceSelectionValidator.validate(
                raw, capabilities(List.of("external_info"), List.of()), true, catalog()));
    }

    @Test
    void unknownSourceIsRejectedAsInvalid() {
        SourceSelectionValidator.RawSelection raw = new SourceSelectionValidator.RawSelection(
                true, List.of("bogus"), false, null);
        AgentSourceInvalidException ex = assertThrows(AgentSourceInvalidException.class,
                () -> SourceSelectionValidator.validate(
                        raw, capabilities(List.of("external_info"), List.of()), true, catalog()));
        assertTrue(ex.getMessage().contains("不存在"));
    }

    @Test
    void existingButForbiddenSourceIsPermissionDenied() {
        SourceSelectionValidator.RawSelection raw = new SourceSelectionValidator.RawSelection(
                true, List.of("other_search"), false, null);
        assertThrows(AgentPermissionDeniedException.class, () -> SourceSelectionValidator.validate(
                raw, capabilities(List.of("external_info"), List.of()), true, catalog()));
    }

    @Test
    void unavailableSourceIsRejectedAsInvalid() {
        SourceSelectionValidator.RawSelection raw = new SourceSelectionValidator.RawSelection(
                true, List.of("external_info"), true, List.of("research_report"));
        AgentSourceInvalidException ex = assertThrows(AgentSourceInvalidException.class,
                () -> SourceSelectionValidator.validate(
                        raw,
                        capabilities(List.of("external_info"), List.of("research_report")),
                        true,
                        List.of(EXTERNAL_INFO, UNAVAILABLE_REPORT)));
        assertTrue(ex.getMessage().contains("不可用"));
    }

    @Test
    void omittedSourcesWithNoAvailableAllowedChannelIsRejected() {
        DynamicChannelDescriptor unavailable = new DynamicChannelDescriptor(
                "external_info", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL,
                "外部资讯搜索", "", false, "", "allowedSearchSources", 0, List.of());
        SourceSelectionValidator.RawSelection raw = new SourceSelectionValidator.RawSelection(
                true, null, false, null);
        assertThrows(AgentSourceInvalidException.class, () -> SourceSelectionValidator.validate(
                raw, capabilities(List.of("external_info"), List.of()), true, List.of(unavailable)));
    }

    @Test
    void ragClosedRejectsSmartRetrievalOrRagSources() {
        SourceSelectionValidator.RawSelection enableRaw = new SourceSelectionValidator.RawSelection(
                false, null, true, null);
        assertThrows(AgentPermissionDeniedException.class, () -> SourceSelectionValidator.validate(
                enableRaw, capabilities(List.of("external_info"), List.of("announcement")), false, catalog()));

        SourceSelectionValidator.RawSelection sourcesRaw = new SourceSelectionValidator.RawSelection(
                false, null, false, List.of("announcement"));
        assertThrows(AgentPermissionDeniedException.class, () -> SourceSelectionValidator.validate(
                sourcesRaw, capabilities(List.of("external_info"), List.of("announcement")), false, catalog()));

        SourceSelectionValidator.RawSelection disabledRaw = new SourceSelectionValidator.RawSelection(
                true, List.of("external_info"), false, null);
        SourceSelectionValidator.NormalizedSelection normalized = SourceSelectionValidator.validate(
                disabledRaw, capabilities(List.of("external_info"), List.of("announcement")), false, catalog());
        assertTrue(normalized.webSearchEnabled());
        assertFalse(normalized.smartRetrievalEnabled());
        assertTrue(normalized.smartRetrievalSources().isEmpty());
    }

    @Test
    void ragOpenRetrievalSelectionIsFilteredAndDeduped() {
        SourceSelectionValidator.RawSelection raw = new SourceSelectionValidator.RawSelection(
                false, null, true, List.of("announcement", "announcement", " research_report "));
        SourceSelectionValidator.NormalizedSelection normalized = SourceSelectionValidator.validate(
                raw, capabilities(List.of(), List.of("announcement", "research_report")), true, catalog());
        assertTrue(normalized.smartRetrievalEnabled());
        assertEquals(List.of("announcement", "research_report"), normalized.smartRetrievalSources());

        SourceSelectionValidator.RawSelection forbidden = new SourceSelectionValidator.RawSelection(
                false, null, true, List.of("research_report"));
        assertThrows(AgentPermissionDeniedException.class, () -> SourceSelectionValidator.validate(
                forbidden, capabilities(List.of(), List.of("announcement")), true, catalog()));
    }

    @Test
    void protoDescriptorsAreConverted() {
        var proto = world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor.newBuilder()
                .setChannelId("announcement")
                .setChannelFamily("KNOWLEDGE_BASE")
                .setScopeType("doc_type")
                .setName("上市公司公告")
                .setDesc("沪深港公告原文")
                .setAvailable(true)
                .setCost(5)
                .addDocTypes("announcement")
                .build();
        var unknown = world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor.newBuilder()
                .setChannelId("x")
                .setChannelFamily("SOMETHING")
                .setScopeType("weird")
                .build();

        List<DynamicChannelDescriptor> converted = SourceSelectionValidator.fromProtoDescriptors(List.of(proto, unknown));

        assertEquals(2, converted.size());
        assertEquals(ChannelFamily.KNOWLEDGE_BASE, converted.get(0).channelFamily());
        assertEquals(ChannelScopeType.DOC_TYPE, converted.get(0).scopeType());
        assertEquals(5, converted.get(0).cost());
        assertEquals(List.of("announcement"), converted.get(0).docTypes());
        assertEquals(ChannelFamily.CUSTOM_PROVIDER, converted.get(1).channelFamily());
        assertEquals(ChannelScopeType.BACKEND_CHANNEL, converted.get(1).scopeType());
    }
}
