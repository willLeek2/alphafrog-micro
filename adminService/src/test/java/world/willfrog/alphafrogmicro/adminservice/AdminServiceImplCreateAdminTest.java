package world.willfrog.alphafrogmicro.adminservice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import world.willfrog.alphafrogmicro.admin.idl.AdminActionResponse;
import world.willfrog.alphafrogmicro.admin.idl.AdminCreateRequest;
import world.willfrog.alphafrogmicro.admin.idl.AdminDeleteRequest;
import world.willfrog.alphafrogmicro.admin.idl.AdminUser;
import world.willfrog.alphafrogmicro.admin.idl.ListUsersRequest;
import world.willfrog.alphafrogmicro.admin.idl.ListUsersResponse;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;

/**
 * 创建管理员的服务端规则：口令必须来自已配置的非空值，登录密码必须由调用者提供且满足强度。
 * 失败时不写入用户，用户列表保持原样。
 */
public class AdminServiceImplCreateAdminTest {

    private static final String TEST_MAGIC_PASSWORD = "test-magic-password";
    private static final String STRONG_PASSWORD = "GoodPass1";
    private static final String EXISTING_ADMIN = "existing-admin";
    private static final String NEW_ADMIN = "second-admin";

    private MemoryUserDao users;
    private RecordingPasswordEncoder passwordEncoder;
    private AdminServiceImpl service;

    @Before
    public void setUp() {
        users = new MemoryUserDao();
        passwordEncoder = new RecordingPasswordEncoder();
        User existing = new User();
        existing.setUsername(EXISTING_ADMIN);
        existing.setEmail("existing-admin@example.com");
        existing.setUserType(1127);
        existing.setStatus("ACTIVE");
        users.add(existing);
        service = new AdminServiceImpl(
                users.proxy(),
                null,
                null,
                passwordEncoder,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    @Test
    public void missingMagicPasswordRejectsCreateAndLeavesUserListUnchanged() throws Exception {
        AdminActionResponse response = create(NEW_ADMIN, STRONG_PASSWORD, "");

        assertFalse(response.getSuccess());
        assertEquals("Invalid magic password", response.getMessage());
        assertEquals(Collections.singletonList(EXISTING_ADMIN), listedUsernames());
        assertNull(users.find(NEW_ADMIN));
        passwordEncoder.assertNothingEncoded();
    }

    @Test
    public void emptyMagicPasswordDoesNotMatchEmptyRequest() throws Exception {
        setMagicPassword("");

        AdminActionResponse response = create(NEW_ADMIN, STRONG_PASSWORD, "");

        assertFalse(response.getSuccess());
        assertEquals("Invalid magic password", response.getMessage());
        assertEquals(Collections.singletonList(EXISTING_ADMIN), listedUsernames());
        passwordEncoder.assertNothingEncoded();
    }

    @Test
    public void blankMagicPasswordDoesNotMatchBlankRequest() throws Exception {
        setMagicPassword("   ");

        AdminActionResponse response = create(NEW_ADMIN, STRONG_PASSWORD, "   ");

        assertFalse(response.getSuccess());
        assertEquals("Invalid magic password", response.getMessage());
        assertEquals(Collections.singletonList(EXISTING_ADMIN), listedUsernames());
        passwordEncoder.assertNothingEncoded();
    }

    @Test
    public void mismatchedMagicPasswordRejectsCreate() throws Exception {
        setMagicPassword(TEST_MAGIC_PASSWORD);

        AdminActionResponse response = create(NEW_ADMIN, STRONG_PASSWORD, "other-magic-password");

        assertFalse(response.getSuccess());
        assertEquals("Invalid magic password", response.getMessage());
        assertEquals(Collections.singletonList(EXISTING_ADMIN), listedUsernames());
        passwordEncoder.assertNothingEncoded();
    }

    @Test
    public void emptyWhitespaceAndWeakPasswordsFailWithoutEncodingOrInsert() throws Exception {
        setMagicPassword(TEST_MAGIC_PASSWORD);
        List<String> rejectedPasswords = Arrays.asList(
                "",
                "        ",
                "   ",
                "password",
                "GoodPass",
                "GOODPASS1",
                "goodpass1",
                "Ab1");

        for (String password : rejectedPasswords) {
            AdminActionResponse response = create(NEW_ADMIN, password, TEST_MAGIC_PASSWORD);
            assertFalse("password should be rejected: [" + password + "]", response.getSuccess());
            assertNull(users.find(NEW_ADMIN));
        }

        assertEquals(Collections.singletonList(EXISTING_ADMIN), listedUsernames());
        passwordEncoder.assertNothingEncoded();
    }

    @Test
    public void matchingMagicAndStrongPasswordCreatesAnotherAdmin() throws Exception {
        setMagicPassword(TEST_MAGIC_PASSWORD);

        AdminActionResponse response = create(NEW_ADMIN, STRONG_PASSWORD, TEST_MAGIC_PASSWORD);

        assertTrue(response.getSuccess());
        assertEquals("Admin created successfully", response.getMessage());
        assertEquals(Arrays.asList(EXISTING_ADMIN, NEW_ADMIN), listedUsernames());
        User created = users.find(NEW_ADMIN);
        assertEquals(Integer.valueOf(1127), created.getUserType());
        assertEquals("internal_admin", created.getRoleKey());
        assertEquals("ACTIVE", created.getStatus());
        assertEquals("second-admin@example.com", created.getEmail());
        assertEquals(Collections.singletonList(STRONG_PASSWORD), passwordEncoder.rawPasswords);
        assertEquals("encoded:" + STRONG_PASSWORD, created.getPassword());
        assertTrue(passwordEncoder.matches(STRONG_PASSWORD, created.getPassword()));
    }

    @Test
    public void blankMagicPasswordDoesNotDeleteExistingAdmin() throws Exception {
        setMagicPassword("");

        AdminActionResponse response = service.deleteAdmin(AdminDeleteRequest.newBuilder()
                .setUsername(EXISTING_ADMIN)
                .setMagicPassword("")
                .build());

        assertFalse(response.getSuccess());
        assertEquals("Invalid magic password", response.getMessage());
        assertEquals(Collections.singletonList(EXISTING_ADMIN), listedUsernames());
    }

    private AdminActionResponse create(String username, String password, String magicPassword) {
        return service.createAdmin(AdminCreateRequest.newBuilder()
                .setUsername(username)
                .setPassword(password)
                .setEmail(username + "@example.com")
                .setMagicPassword(magicPassword)
                .build());
    }

    private List<String> listedUsernames() {
        ListUsersResponse response = service.listUsers(ListUsersRequest.newBuilder()
                .setPage(1)
                .setPageSize(20)
                .build());
        assertTrue(response.getSuccess());
        List<String> names = new ArrayList<>();
        for (AdminUser user : response.getUsersList()) {
            names.add(user.getUsername());
        }
        return names;
    }

    private void setMagicPassword(String value) throws Exception {
        Field field = AdminServiceImpl.class.getDeclaredField("magicPassword");
        field.setAccessible(true);
        field.set(service, value);
    }

    private static final class RecordingPasswordEncoder implements PasswordEncoder {
        private final List<String> rawPasswords = new ArrayList<>();

        @Override
        public String encode(CharSequence rawPassword) {
            String raw = rawPassword == null ? null : rawPassword.toString();
            rawPasswords.add(raw);
            return "encoded:" + raw;
        }

        @Override
        public boolean matches(CharSequence rawPassword, String encodedPassword) {
            return encodedPassword != null && encodedPassword.equals("encoded:" + rawPassword);
        }

        void assertNothingEncoded() {
            assertTrue(rawPasswords.isEmpty());
        }
    }

    private static final class MemoryUserDao implements InvocationHandler {
        private final List<User> users = new ArrayList<>();

        UserDao proxy() {
            return (UserDao) Proxy.newProxyInstance(
                    UserDao.class.getClassLoader(),
                    new Class<?>[] {UserDao.class},
                    this);
        }

        void add(User user) {
            users.add(user);
        }

        User find(String username) {
            for (User user : users) {
                if (username.equals(user.getUsername())) {
                    return user;
                }
            }
            return null;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) {
                if ("toString".equals(method.getName())) {
                    return "MemoryUserDao";
                }
                if ("hashCode".equals(method.getName())) {
                    return System.identityHashCode(proxy);
                }
                if ("equals".equals(method.getName())) {
                    return proxy == args[0];
                }
                return null;
            }
            if ("insertUser".equals(method.getName())) {
                users.add((User) args[0]);
                return 1;
            }
            if ("listUsers".equals(method.getName())) {
                return new ArrayList<>(users);
            }
            if ("countUsers".equals(method.getName())) {
                return users.size();
            }
            if ("deleteUserByUsernameAndType".equals(method.getName())) {
                String username = (String) args[0];
                users.removeIf(user -> username.equals(user.getUsername()));
                return 1;
            }
            Class<?> returnType = method.getReturnType();
            if (returnType == boolean.class) {
                return false;
            }
            if (returnType == int.class) {
                return 0;
            }
            if (returnType == long.class) {
                return 0L;
            }
            if (List.class.isAssignableFrom(returnType)) {
                return List.of();
            }
            return null;
        }
    }
}
