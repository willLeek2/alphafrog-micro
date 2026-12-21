package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminIdempotencyDao;
import world.willfrog.alphafrogmicro.common.dao.agent.FetchAdvisoryLockDao;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 防止 Spring 启动时出现「Bean 有多个构造函数，却没有一个带 {@code @Autowired}，也没有无参构造函数」
 * 导致的 {@code BeanCreationException: No default constructor found}。
 *
 * <p>背景：v1.7 平台 01 的 {@link FetchIdempotencyService} 同时保留了公开的生产构造函数
 * （参数是 {@link PlatformTransactionManager}）和包内可见的测试构造函数（参数是
 * {@code TransactionTemplate}），但两者都没有 {@code @Autowired}。单元测试是直接 new 出来的所以一直通过，
 * 测试环境用 Spring 启动时才因为找不到构造器可用而失败。</p>
 *
 * <p>本测试不启动完整 Spring 上下文、不连接数据库/Nacos/Redis：
 * 第一项用最小的 Spring 容器真实走一遍构造器解析；第二项按 Spring 的构造器解析规则扫描
 * frontend 模块编译输出（target/classes）下的所有 Spring 托管类。</p>
 */
class FetchIdempotencyServiceSpringWiringTest {

    /**
     * 真实注册一个只包含 {@link FetchIdempotencyService} 和三个 mock 依赖的最小 Spring 容器，
     * 验证 Spring 能选中带 {@code @Autowired} 的生产构造函数并成功创建 Bean。
     *
     * <p>如果公开构造函数没有 {@code @Autowired}，这里会在 refresh 阶段失败
     * （与测试环境启动失败的原因一致）。</p>
     */
    @Test
    void springCreatesFetchIdempotencyServiceUsingAnnotatedConstructor() {
        AdminIdempotencyDao adminIdempotencyDao = mock(AdminIdempotencyDao.class);
        FetchAdvisoryLockDao advisoryLockDao = mock(FetchAdvisoryLockDao.class);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(AdminIdempotencyDao.class, () -> adminIdempotencyDao);
            context.registerBean(FetchAdvisoryLockDao.class, () -> advisoryLockDao);
            context.registerBean(PlatformTransactionManager.class, () -> transactionManager);
            context.registerBean(FetchIdempotencyService.class);
            context.refresh();

            FetchIdempotencyService service = context.getBean(FetchIdempotencyService.class);
            assertNotNull(service, "Spring 应该能用带 @Autowired 的构造函数创建 FetchIdempotencyService");
        }
    }

    /**
     * 扫描 frontend 模块生成的类，凡是 Spring 托管的类（带 {@code @Component} 及其派生注解
     * {@code @Service}、{@code @Configuration}、{@code @RestController} 等），如果有多个构造函数，
     * 必须满足 Spring 的构造器解析规则之一：
     * <ul>
     *   <li>至少一个构造函数带 {@code @Autowired}（或 {@code @Inject}）；或</li>
     *   <li>存在无参构造函数（Spring 在多个构造函数且都没有注解时会退回无参构造函数）。</li>
     * </ul>
     * 否则 Spring 启动时会在创建该 Bean 时报 {@code No default constructor found}。
     */
    @Test
    void allSpringComponentsInFrontendHaveResolvableConstructor() throws Exception {
        Path classesRoot = classesRoot();
        Path frontendPackageDir = classesRoot.resolve("world/willfrog/alphafrogmicro/frontend");
        assertTrue(Files.isDirectory(frontendPackageDir),
                "找不到 frontend 编译输出目录：" + frontendPackageDir + "（请先执行 mvn -pl frontend -am test-compile）");

        List<String> violations = new ArrayList<>();
        int componentCount = 0;
        boolean sawIdempotencyService = false;
        List<Path> classFiles;
        try (Stream<Path> walk = Files.walk(frontendPackageDir)) {
            classFiles = walk.filter(path -> path.toString().endsWith(".class"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }

        for (Path classFile : classFiles) {
            String relative = classesRoot.relativize(classFile).toString();
            String className = relative.substring(0, relative.length() - ".class".length())
                    .replace(classFile.getFileSystem().getSeparator(), ".");
            if (className.endsWith("package-info") || className.endsWith("module-info")) {
                continue;
            }
            Class<?> clazz;
            try {
                clazz = Class.forName(className, false, FetchIdempotencyService.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError error) {
                violations.add(className + "：加载类失败（" + error + "）");
                continue;
            }
            if (isSpringComponent(clazz)) {
                componentCount++;
                if (clazz == FetchIdempotencyService.class) {
                    sawIdempotencyService = true;
                }
                String violation = constructorViolation(clazz);
                if (violation != null) {
                    violations.add(violation);
                }
            }
        }

        assertTrue(sawIdempotencyService, "扫描没有发现 FetchIdempotencyService，说明扫描逻辑失效了");
        assertTrue(componentCount > 0, "没有扫描到任何 Spring 托管类，说明扫描逻辑失效了");
        assertTrue(violations.isEmpty(),
                () -> "以下 Spring 托管类的构造函数无法被 Spring 自动选中，启动时会报 No default constructor found，"
                        + "请给生产构造函数加 @Autowired（测试用构造函数不要加）：\n" + String.join("\n", violations));
    }

    private static Path classesRoot() throws URISyntaxException {
        return Paths.get(FetchIdempotencyService.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static boolean isSpringComponent(Class<?> clazz) {
        if (clazz.isAnnotation() || clazz.isInterface() || clazz.isEnum() || clazz.isAnonymousClass()
                || clazz.isLocalClass() || Modifier.isAbstract(clazz.getModifiers())) {
            return false;
        }
        // Spring 不会把非 static 的成员类当作独立组件；static 嵌套类可以。
        if (clazz.isMemberClass() && !Modifier.isStatic(clazz.getModifiers())) {
            return false;
        }
        return AnnotatedElementUtils.hasAnnotation(clazz, Component.class);
    }

    private static String constructorViolation(Class<?> clazz) {
        Constructor<?>[] constructors = Arrays.stream(clazz.getDeclaredConstructors())
                .filter(constructor -> !constructor.isSynthetic())
                .toArray(Constructor<?>[]::new);
        if (constructors.length <= 1) {
            return null;
        }
        boolean hasNoArg = Arrays.stream(constructors).anyMatch(constructor -> constructor.getParameterCount() == 0);
        boolean hasAutowired = Arrays.stream(constructors).anyMatch(FetchIdempotencyServiceSpringWiringTest::isInjectionAnnotated);
        if (hasNoArg || hasAutowired) {
            return null;
        }
        StringBuilder detail = new StringBuilder(clazz.getName()).append(" 有 ").append(constructors.length)
                .append(" 个构造函数，既没有无参构造函数，也没有带 @Autowired/@Inject 的构造函数：");
        for (Constructor<?> constructor : constructors) {
            detail.append("\n  - ").append(constructor.toGenericString());
        }
        return detail.toString();
    }

    private static boolean isInjectionAnnotated(Constructor<?> constructor) {
        if (constructor.isAnnotationPresent(Autowired.class)) {
            return true;
        }
        for (Annotation annotation : constructor.getDeclaredAnnotations()) {
            String name = annotation.annotationType().getName();
            if ("jakarta.inject.Inject".equals(name) || "javax.inject.Inject".equals(name)) {
                return true;
            }
        }
        return false;
    }
}
