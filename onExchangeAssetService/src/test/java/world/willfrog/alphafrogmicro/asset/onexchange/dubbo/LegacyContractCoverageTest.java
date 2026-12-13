package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import org.junit.Test;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticListedAssetService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockService;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * 旧契约覆盖的反射检查（代码关第 1 项）：
 * 第一阶段场内服务要同时发布三个旧查询接口的只读 RPC，
 * 这里不逐个硬编码方法名，而是直接遍历旧服务接口本身的方法，
 * 断言兼容实现类确实 override 了每一个同步 RPC，漏一个就失败。
 *
 * 旧 `DomesticFundService` 的 6 个 RPC 在 off-exchange-asset-service 模块，
 * 由那边的 FundLegacyContractCoverageTest 覆盖，合计 14 + 8 + 4 + 6 = 32。
 */
public class LegacyContractCoverageTest {

    @Test
    public void stockCompatOverridesEveryLegacyReadRpc() throws Exception {
        assertOverridesAll(DomesticStockServiceCompatImpl.class, DomesticStockService.class, 14);
    }

    @Test
    public void indexCompatOverridesEveryLegacyReadRpc() throws Exception {
        assertOverridesAll(DomesticIndexServiceCompatImpl.class, DomesticIndexService.class, 8);
    }

    @Test
    public void listedAssetCompatOverridesEveryLegacyReadRpc() throws Exception {
        assertOverridesAll(DomesticListedAssetServiceCompatImpl.class, DomesticListedAssetService.class, 4);
    }

    /**
     * 遍历旧服务接口的同步方法：
     * - 跳过生成的 *Async 方法（返回 CompletableFuture）；
     * - 忽略静态方法与非单参数方法；
     * - 对剩下的每一个方法，兼容实现类必须自己声明同名同参数的方法（不能靠基类默认实现兜底）。
     */
    private static void assertOverridesAll(Class<?> implClass,
                                           Class<?> serviceInterface,
                                           int expectedRpcCount) throws Exception {
        List<Method> blockingRpcs = new ArrayList<>();
        for (Method method : serviceInterface.getDeclaredMethods()) {
            if (method.getName().endsWith("Async")) {
                continue;
            }
            if (Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            if (CompletableFuture.class.isAssignableFrom(method.getReturnType())) {
                continue;
            }
            if (method.getParameterCount() != 1) {
                continue;
            }
            blockingRpcs.add(method);
        }

        assertEquals(serviceInterface.getSimpleName() + " 的同步 RPC 数量与对照表不一致",
                expectedRpcCount, blockingRpcs.size());

        for (Method rpc : blockingRpcs) {
            Method implMethod = implClass.getDeclaredMethod(rpc.getName(), rpc.getParameterTypes());
            assertEquals("兼容实现必须自己声明 " + rpc.getName() + "，不能依赖基类默认实现",
                    implClass, implMethod.getDeclaringClass());
            assertFalse("兼容实现的 " + rpc.getName() + " 不能是抽象方法",
                    Modifier.isAbstract(implMethod.getModifiers()));
        }
    }
}
