package world.willfrog.agentlangchain.control.dualpool;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 调度容量「不限」的判断：两个水位都为 −1 才跳过判定。
 *
 * <p>0 的含义保持不变（未完成数 ≥ 0 恒成立，等于一直暂停），不能被当成不限；只写一个 −1
 * 或写成更小的负数由配置解析按错误处理，到不了这条判断。</p>
 */
class DatabaseDualPoolWorkHandlerCapacityTest {

    @Test
    void bothMinusOneMeansUnlimited() {
        assertThat(DatabaseDualPoolWorkHandler.capacityUnlimited(-1, -1)).isTrue();
    }

    @Test
    void zeroKeepsTheMeaningOfAlwaysPaused() {
        assertThat(DatabaseDualPoolWorkHandler.capacityUnlimited(0, 0)).isFalse();
        assertThat(DatabaseDualPoolWorkHandler.capacityUnlimited(0, -1)).isFalse();
        assertThat(DatabaseDualPoolWorkHandler.capacityUnlimited(-1, 0)).isFalse();
    }

    @Test
    void normalWatermarksAreNotUnlimited() {
        assertThat(DatabaseDualPoolWorkHandler.capacityUnlimited(128, 96)).isFalse();
        assertThat(DatabaseDualPoolWorkHandler.capacityUnlimited(100, 100)).isFalse();
    }

    @Test
    void valuesBelowMinusOneAreNotUnlimitedEither() {
        assertThat(DatabaseDualPoolWorkHandler.capacityUnlimited(-2, -2)).isFalse();
    }
}
