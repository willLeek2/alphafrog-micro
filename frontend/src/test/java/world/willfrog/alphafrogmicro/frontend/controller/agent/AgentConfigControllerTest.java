package world.willfrog.alphafrogmicro.frontend.controller.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.service.config.ConfigProfileService;
import world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsResponse;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentAuthSupport;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AgentConfigControllerTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private AuthService authService;
    private ExternalInfoDubboService externalInfoDubboService;
    private Authentication authentication;

    @BeforeEach
    void setUp() {
        authService = mock(AuthService.class);
        externalInfoDubboService = mock(ExternalInfoDubboService.class);
        authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("user");
    }

    @Test
    void searchSourcesFiltersByAccountAllowListAndKeepsUnavailableEntries() throws Exception {
        stubUser(newUser("{\"allowedSearchSources\":[\"external_info\",\"extra_search\"]}"));
        ListExternalChannelsResponse remote = ListExternalChannelsResponse.newBuilder()
                .addChannels(protoDescriptor("external_info", "WEB_SEARCH", "backend_channel",
                        "外部资讯搜索", "实时网页搜索说明", true, "每次检索扣积分", 0, List.of()))
                .addChannels(protoDescriptor("extra_search", "WEB_SEARCH", "backend_channel",
                        "额外搜索", "暂不可用的搜索渠道", false, "渠道维护中", 0, List.of()))
                .addChannels(protoDescriptor("hidden_search", "WEB_SEARCH", "backend_channel",
                        "无权搜索", "不应返回给当前账号", true, "", 0, List.of()))
                .build();
        when(externalInfoDubboService.listExternalChannels(any(ListExternalChannelsRequest.class)))
                .thenReturn(remote);
        AgentConfigController controller = controller(resolver(true, ""));

        var response = controller.searchSources(authentication);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        List<Map<String, Object>> items = toItems(response.getData());
        assertEquals(Set.of("external_info", "extra_search"),
                items.stream().map(item -> item.get("id")).collect(Collectors.toSet()));
        Map<String, Object> external = itemById(items, "external_info");
        assertEquals(Set.of("id", "name", "desc", "available", "creditHint", "scopeType"), external.keySet());
        assertEquals("外部资讯搜索", external.get("name"));
        assertEquals("实时网页搜索说明", external.get("desc"));
        assertEquals(true, external.get("available"));
        assertEquals("每次检索扣积分", external.get("creditHint"));
        assertEquals("backend_channel", external.get("scopeType"));
        Map<String, Object> extra = itemById(items, "extra_search");
        assertEquals(false, extra.get("available"));
        assertEquals("额外搜索", extra.get("name"));

        ArgumentCaptor<ListExternalChannelsRequest> captor =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService).listExternalChannels(captor.capture());
        assertEquals("WEB_SEARCH", captor.getValue().getChannelFamily());
    }

    @Test
    void retrievalSourcesReturnEmptyWithoutRemoteCallWhenRagClosed() throws Exception {
        stubUser(newUser("{\"allowedRetrievalSources\":[\"announcement\",\"research_report\"]}"));
        AgentConfigController controller = controller(resolver(false, ""));

        var response = controller.retrievalSources(authentication);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertTrue(response.getData().isEmpty());
        verifyNoInteractions(externalInfoDubboService);
    }

    @Test
    void retrievalSourcesReturnAnnouncementAndResearchReportWhenRagOpen() throws Exception {
        // 白名单命中账号 99，验证总开关关闭但账号在白名单时同样开放
        stubUser(newUser("{\"allowedRetrievalSources\":[\"announcement\",\"research_report\"]}"));
        ListExternalChannelsResponse remote = ListExternalChannelsResponse.newBuilder()
                .addChannels(protoDescriptor("announcement", "KNOWLEDGE_BASE", "doc_type",
                        "上市公司公告", "沪深港公告原文", true, "", 5, List.of("announcement")))
                .addChannels(protoDescriptor("research_report", "KNOWLEDGE_BASE", "doc_type",
                        "券商研究报告", "行业与公司研报", false, "", 10, List.of("research_report")))
                .addChannels(protoDescriptor("news", "KNOWLEDGE_BASE", "doc_type",
                        "新闻资讯", "无权使用的知识库", true, "", 2, List.of("news")))
                .build();
        when(externalInfoDubboService.listExternalChannels(any(ListExternalChannelsRequest.class)))
                .thenReturn(remote);
        AgentConfigController controller = controller(resolver(false, "99"));

        var response = controller.retrievalSources(authentication);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        List<Map<String, Object>> items = toItems(response.getData());
        assertEquals(Set.of("announcement", "research_report"),
                items.stream().map(item -> item.get("id")).collect(Collectors.toSet()));
        Map<String, Object> announcement = itemById(items, "announcement");
        assertEquals(Set.of("id", "name", "desc", "available", "cost", "docTypes"), announcement.keySet());
        assertEquals("上市公司公告", announcement.get("name"));
        assertEquals("沪深港公告原文", announcement.get("desc"));
        assertEquals(true, announcement.get("available"));
        assertEquals(5, announcement.get("cost"));
        assertEquals(List.of("announcement"), announcement.get("docTypes"));
        Map<String, Object> report = itemById(items, "research_report");
        assertEquals("券商研究报告", report.get("name"));
        assertEquals("行业与公司研报", report.get("desc"));
        assertEquals(false, report.get("available"));
        assertEquals(10, report.get("cost"));
        assertEquals(List.of("research_report"), report.get("docTypes"));

        ArgumentCaptor<ListExternalChannelsRequest> captor =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService).listExternalChannels(captor.capture());
        assertEquals("KNOWLEDGE_BASE", captor.getValue().getChannelFamily());
    }

    @Test
    void searchSourcesDegradeToAllowedSourcesWhenRemoteThrowsRpcException() throws Exception {
        stubUser(newUser("{\"allowedSearchSources\":[\"external_info\",\"unknown_search\"]}"));
        when(externalInfoDubboService.listExternalChannels(any(ListExternalChannelsRequest.class)))
                .thenThrow(new RpcException("外部资讯服务调用失败"));
        AgentConfigController controller = controller(resolver(true, ""));

        var response = controller.searchSources(authentication);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        List<Map<String, Object>> items = toItems(response.getData());
        assertEquals(Set.of("external_info", "unknown_search"),
                items.stream().map(item -> item.get("id")).collect(Collectors.toSet()));
        assertTrue(items.stream().allMatch(item -> Boolean.FALSE.equals(item.get("available"))));
        Map<String, Object> external = itemById(items, "external_info");
        assertEquals("外部资讯搜索", external.get("name"));
        assertEquals("通过外部资讯服务检索公开网页资讯", external.get("desc"));
        assertEquals("backend_channel", external.get("scopeType"));
        Map<String, Object> unknown = itemById(items, "unknown_search");
        assertEquals("unknown_search", unknown.get("name"));
        assertEquals("backend_channel", unknown.get("scopeType"));
    }

    @Test
    void retrievalSourcesDegradeToAllowedSourcesWithKnownMetadataWhenRemoteFails() throws Exception {
        stubUser(newUser(
                "{\"allowedRetrievalSources\":[\"announcement\",\"research_report\",\"mystery_doc\"]}"));
        when(externalInfoDubboService.listExternalChannels(any(ListExternalChannelsRequest.class)))
                .thenThrow(new RpcException("外部资讯服务调用失败"));
        AgentConfigController controller = controller(resolver(true, ""));

        var response = controller.retrievalSources(authentication);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        List<Map<String, Object>> items = toItems(response.getData());
        assertEquals(3, items.size());
        assertTrue(items.stream().allMatch(item -> Boolean.FALSE.equals(item.get("available"))));
        Map<String, Object> announcement = itemById(items, "announcement");
        assertEquals("上市公司公告", announcement.get("name"));
        assertEquals("沪深港公告原文", announcement.get("desc"));
        assertEquals(5, announcement.get("cost"));
        assertEquals(List.of("announcement"), announcement.get("docTypes"));
        Map<String, Object> report = itemById(items, "research_report");
        assertEquals("券商研究报告", report.get("name"));
        assertEquals("行业与公司研报", report.get("desc"));
        assertEquals(10, report.get("cost"));
        assertEquals(List.of("research_report"), report.get("docTypes"));
        Map<String, Object> mystery = itemById(items, "mystery_doc");
        assertEquals("mystery_doc", mystery.get("name"));
        assertEquals(0, mystery.get("cost"));
        assertEquals(List.of("mystery_doc"), mystery.get("docTypes"));
    }

    @Test
    void unauthenticatedCallerReceivesUnauthorized() {
        when(authentication.isAuthenticated()).thenReturn(false);
        AgentConfigController controller = controller(resolver(true, ""));

        var search = controller.searchSources(authentication);
        var retrieval = controller.retrievalSources(authentication);

        assertEquals(ResponseCode.UNAUTHORIZED.getCode(), search.getCode());
        assertEquals("未登录或用户不存在", search.getMessage());
        assertEquals(ResponseCode.UNAUTHORIZED.getCode(), retrieval.getCode());
        assertEquals("未登录或用户不存在", retrieval.getMessage());
        verify(externalInfoDubboService, never()).listExternalChannels(any());
    }

    private AgentConfigController controller(UserCapabilityResolver resolver) {
        AgentConfigController controller = new AgentConfigController(new AgentAuthSupport(authService), resolver);
        ReflectionTestUtils.setField(controller, "agentDubboServiceLangchain", mock(AgentDubboService.class));
        ReflectionTestUtils.setField(controller, "externalInfoDubboService", externalInfoDubboService);
        return controller;
    }

    @SuppressWarnings("unchecked")
    private static UserCapabilityResolver resolver(boolean ragOpen, String allowlist) {
        ObjectProvider<ConfigProfileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return new UserCapabilityResolver(OBJECT_MAPPER, provider, ragOpen, allowlist);
    }

    private void stubUser(User user) {
        when(authService.getUserByUsername("user")).thenReturn(user);
    }

    private static User newUser(String overridesJson) {
        User user = new User();
        user.setUserId(99L);
        user.setUserType(1);
        user.setRoleKey("general_research");
        user.setPermissionOverridesJson(overridesJson);
        return user;
    }

    private static DynamicChannelDescriptor protoDescriptor(String id,
                                                            String family,
                                                            String scopeType,
                                                            String name,
                                                            String desc,
                                                            boolean available,
                                                            String creditHint,
                                                            int cost,
                                                            List<String> docTypes) {
        return DynamicChannelDescriptor.newBuilder()
                .setChannelId(id)
                .setChannelFamily(family)
                .setScopeType(scopeType)
                .setName(name)
                .setDesc(desc)
                .setAvailable(available)
                .setCreditHint(creditHint)
                .setCost(cost)
                .addAllDocTypes(docTypes)
                .build();
    }

    private static List<Map<String, Object>> toItems(List<?> data) throws Exception {
        String json = OBJECT_MAPPER.writeValueAsString(data);
        return OBJECT_MAPPER.readValue(json, new TypeReference<List<Map<String, Object>>>() {
        });
    }

    private static Map<String, Object> itemById(List<Map<String, Object>> items, String id) {
        return items.stream()
                .filter(item -> id.equals(item.get("id")))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void searchSourcesWithWhitelistedAllowlistOnlyContainsAuthorizedEntries() throws Exception {
        stubUser(newUser("{\"allowedSearchSources\":[\"external_info\"]}"));
        ListExternalChannelsResponse remote = ListExternalChannelsResponse.newBuilder()
                .addChannels(protoDescriptor("external_info", "WEB_SEARCH", "backend_channel",
                        "外部资讯搜索", "通过外部资讯服务检索公开网页资讯", false, "", 0, List.of()))
                .build();
        when(externalInfoDubboService.listExternalChannels(any(ListExternalChannelsRequest.class)))
                .thenReturn(remote);
        AgentConfigController controller = controller(resolver(true, ""));

        var response = controller.searchSources(authentication);

        List<Map<String, Object>> items = toItems(response.getData());
        assertEquals(1, items.size());
        assertEquals("external_info", items.get(0).get("id"));
        assertFalse((Boolean) items.get(0).get("available"));
    }
}
