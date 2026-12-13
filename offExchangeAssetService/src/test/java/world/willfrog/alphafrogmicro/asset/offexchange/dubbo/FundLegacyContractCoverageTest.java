package world.willfrog.alphafrogmicro.asset.offexchange.dubbo;

import org.junit.Test;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundService;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * 旧契约覆盖的反射检查（代码关第 1 项）：
 * 场外服务第一阶段要同时发布旧 DomesticFundService 的 6 个只读 RPC。
 * 这里直接遍历旧服务接口本身的方法，断言兼容实现类确实 override 了每一个同步 RPC，
 * 漏一个就失败。场内三个旧接口（14+8+4=26 个）由 onExchangeAssetService 模块的
 * LegacyContractCoverageTest 覆盖，合计 32。
 */
public class FundLegacyContractCoverageTest {

    @Test
    public void fundCompatOverridesEveryLegacyReadRpc() throws Exception {
        List<Method> blockingRpcs = new ArrayList<>();
        for (Method method : DomesticFundService.class.getDeclaredMethods()) {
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

        assertEquals("DomesticFundService 的同步 RPC 数量与对照表不一致", 6, blockingRpcs.size());

        for (Method rpc : blockingRpcs) {
            Method implMethod = DomesticFundServiceCompatImpl.class.getDeclaredMethod(
                    rpc.getName(), rpc.getParameterTypes());
            assertEquals("兼容实现必须自己声明 " + rpc.getName() + "，不能依赖基类默认实现",
                    DomesticFundServiceCompatImpl.class, implMethod.getDeclaringClass());
            assertFalse("兼容实现的 " + rpc.getName() + " 不能是抽象方法",
                    Modifier.isAbstract(implMethod.getModifiers()));
        }
    }
}
