package world.willfrog.alphafrogmicro.frontend.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.admin.idl.AdminService;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.RateLimitingService;
import world.willfrog.alphafrogmicro.frontend.service.agent.AdminArchiveStream;
import world.willfrog.alphafrogmicro.frontend.service.agent.WorkspaceArchiveObjectFetcher;
import world.willfrog.alphafrogmicro.frontend.service.agent.WorkspaceArchiveOssUnavailableException;
import world.willfrog.alphafrogmicro.frontend.service.agent.WorkspaceArchiveSizeMismatchException;
import world.willfrog.alphafrogmicro.frontend.service.agent.WorkspaceArchiveWebService;
import world.willfrog.alphafrogmicro.frontend.service.debug.AuthObservabilityManager;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminControllerWorkspaceArchiveProxyTest {

    @Mock
    private AuthService authService;
    @Mock
    private RateLimitingService rateLimitingService;
    @Mock
    private UserDao userDao;
    @Mock
    private AuthObservabilityManager authObservabilityManager;
    @Mock
    private AdminService adminService;
    @Mock
    private UserCapabilityResolver userCapabilityResolver;
    @Mock
    private AdminUserAccessService adminUserAccessService;
    @Mock
    private WorkspaceArchiveWebService workspaceArchiveWebService;

    private AdminController controller;

    @BeforeEach
    void setUp() {
        controller = new AdminController(
                authService, rateLimitingService, userDao, authObservabilityManager, userCapabilityResolver,
                adminUserAccessService);
        ReflectionTestUtils.setField(controller, "adminService", adminService);
        ReflectionTestUtils.setField(controller, "workspaceArchiveWebService", workspaceArchiveWebService);
    }

    @Test
    void viewWorkspaceVersionReturnsForbiddenJsonForNonAdmin() throws Exception {
        Authentication authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("normal-user");
        User user = new User();
        user.setUserType(1);
        user.setStatus("ACTIVE");
        when(userDao.getUserByUsername("normal-user")).thenReturn(List.of(user));
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller.viewWorkspaceVersion(authentication, response, "run-1", "v1");

        assertEquals(403, response.getStatus());
        assertEquals("application/json;charset=UTF-8", response.getContentType());
        assertTrue(response.getContentAsString(StandardCharsets.UTF_8).contains("\"error\":\"Forbidden\""));
        verify(workspaceArchiveWebService, never()).openAdminArchiveStream(any(), any(), any());
    }

    @Test
    void viewWorkspaceVersionStreamsBytesAndHeaders() throws Exception {
        byte[] payload = "hello world!".getBytes(StandardCharsets.US_ASCII);
        AtomicBoolean closed = new AtomicBoolean();
        AdminArchiveStream stream = new AdminArchiveStream(
                opened(payload, payload.length, closed),
                payload.length,
                sha256(payload),
                "run-1",
                "v1");
        stubAdmin();
        when(workspaceArchiveWebService.openAdminArchiveStream(eq("19"), eq("run-1"), eq("v1")))
                .thenReturn(stream);
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller.viewWorkspaceVersion(adminAuthentication(), response, "run-1", "v1");

        assertEquals(200, response.getStatus());
        assertEquals("application/gzip", response.getContentType());
        assertEquals(String.valueOf(payload.length), response.getHeader("Content-Length"));
        assertEquals("attachment; filename=\"workspace-archive.tgz\"", response.getHeader("Content-Disposition"));
        assertArrayEquals(payload, response.getContentAsByteArray());
        assertTrue(closed.get());
    }

    @Test
    void viewWorkspaceVersionReturnsBadGatewayJsonWhenSizeDiffers() throws Exception {
        stubAdmin();
        when(workspaceArchiveWebService.openAdminArchiveStream(eq("19"), eq("run-1"), eq("v1")))
                .thenThrow(new WorkspaceArchiveSizeMismatchException("归档对象大小与版本记录不一致"));
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller.viewWorkspaceVersion(adminAuthentication(), response, "run-1", "v1");

        assertEquals(502, response.getStatus());
        assertEquals("application/json;charset=UTF-8", response.getContentType());
        assertTrue(response.getContentAsString(StandardCharsets.UTF_8)
                .contains("归档对象大小与版本记录不一致"));
        assertFalse(response.containsHeader("Content-Disposition"));
    }

    @Test
    void viewWorkspaceVersionOmitsSignedUrlFromUnavailableJson() throws Exception {
        stubAdmin();
        when(workspaceArchiveWebService.openAdminArchiveStream(eq("19"), eq("run-1"), eq("v1")))
                .thenThrow(new WorkspaceArchiveOssUnavailableException(
                        "读取失败 https://oss.example/obj?Expires=1&Signature=secret"));
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller.viewWorkspaceVersion(adminAuthentication(), response, "run-1", "v1");

        assertEquals(503, response.getStatus());
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("\"error\":\"读取归档内容失败\""));
        assertFalse(body.contains("https://"));
        assertFalse(body.contains("Signature"));
        assertFalse(body.contains("Expires"));
        assertFalse(body.contains("oss.example"));
    }

    @Test
    void viewWorkspaceVersionReturnsBadGatewayJsonWhenDigestDiffersBeforeCommit() throws Exception {
        byte[] payload = "hello world!".getBytes(StandardCharsets.US_ASCII);
        AtomicBoolean closed = new AtomicBoolean();
        AdminArchiveStream stream = new AdminArchiveStream(
                opened(payload, payload.length, closed),
                payload.length,
                "deadbeef",
                "run-1",
                "v1");
        stubAdmin();
        when(workspaceArchiveWebService.openAdminArchiveStream(eq("19"), eq("run-1"), eq("v1")))
                .thenReturn(stream);
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller.viewWorkspaceVersion(adminAuthentication(), response, "run-1", "v1");

        assertEquals(502, response.getStatus());
        assertEquals("application/json;charset=UTF-8", response.getContentType());
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("\"error\":\"读取归档内容失败\""));
        assertFalse(body.contains("hello"));
        assertFalse(response.containsHeader("Content-Disposition"));
        assertTrue(closed.get());
    }

    @Test
    void viewWorkspaceVersionClosesOutputWhenDigestDiffersAfterCommit() throws Exception {
        byte[] payload = new byte[64];
        java.util.Arrays.fill(payload, (byte) 'a');
        AtomicBoolean closed = new AtomicBoolean();
        AdminArchiveStream stream = new AdminArchiveStream(
                opened(payload, payload.length, closed),
                payload.length,
                "deadbeef",
                "run-1",
                "v1");
        stubAdmin();
        when(workspaceArchiveWebService.openAdminArchiveStream(eq("19"), eq("run-1"), eq("v1")))
                .thenReturn(stream);
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setBufferSize(1);

        assertThrows(IOException.class, () ->
                controller.viewWorkspaceVersion(adminAuthentication(), response, "run-1", "v1"));

        byte[] body = response.getContentAsByteArray();
        assertTrue(body.length < payload.length);
        assertFalse(new String(body, StandardCharsets.UTF_8).contains("\"error\""));
        assertFalse(new String(body, StandardCharsets.UTF_8).contains("{"));
        assertTrue(closed.get());
    }

    @Test
    void viewWorkspaceVersionDoesNotAppendErrorJsonWhenUpstreamBreaksAfterCommit() throws Exception {
        byte[] prefix = "partial-archive-bytes".getBytes(StandardCharsets.US_ASCII);
        AtomicBoolean closed = new AtomicBoolean();
        InputStream failing = new InputStream() {
            private int index;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                if (index >= prefix.length) {
                    throw new IOException("upstream reset https://oss.example/obj?Signature=secret");
                }
                int remaining = prefix.length - index;
                int copy = Math.min(length, remaining);
                System.arraycopy(prefix, index, buffer, offset, copy);
                index += copy;
                return copy;
            }
        };
        AdminArchiveStream stream = new AdminArchiveStream(
                new WorkspaceArchiveObjectFetcher.OpenedArchiveObject(failing, prefix.length + 40L, () -> closed.set(true)),
                prefix.length + 40L,
                "deadbeef",
                "run-1",
                "v1");
        stubAdmin();
        when(workspaceArchiveWebService.openAdminArchiveStream(eq("19"), eq("run-1"), eq("v1")))
                .thenReturn(stream);
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setBufferSize(1);

        IOException thrown = assertThrows(IOException.class, () ->
                controller.viewWorkspaceVersion(adminAuthentication(), response, "run-1", "v1"));

        assertFalse(thrown.getMessage().contains("Signature"));
        byte[] body = response.getContentAsByteArray();
        assertTrue(body.length < prefix.length + 40L);
        assertFalse(new String(body, StandardCharsets.UTF_8).contains("\"error\""));
        assertTrue(closed.get());
    }

    private void stubAdmin() {
        User admin = new User();
        admin.setUserType(1127);
        admin.setStatus("ACTIVE");
        admin.setUserId(19L);
        when(authService.getUserByUsername("admin-user")).thenReturn(admin);
    }

    private Authentication adminAuthentication() {
        Authentication authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("admin-user");
        User user = new User();
        user.setUserType(1127);
        user.setStatus("ACTIVE");
        user.setUserId(19L);
        when(userDao.getUserByUsername("admin-user")).thenReturn(List.of(user));
        return authentication;
    }

    private static WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened(
            byte[] payload, long contentLength, AtomicBoolean closed) {
        return new WorkspaceArchiveObjectFetcher.OpenedArchiveObject(
                new ByteArrayInputStream(payload), contentLength, () -> closed.set(true));
    }

    private static String sha256(byte[] payload) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
    }
}
