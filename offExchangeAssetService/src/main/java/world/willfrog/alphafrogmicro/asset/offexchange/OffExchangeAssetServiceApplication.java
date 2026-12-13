package world.willfrog.alphafrogmicro.asset.offexchange;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableDubbo
@EnableScheduling
@MapperScan({
        "world.willfrog.alphafrogmicro.market.persistence.dao.offexchange",
        // 唯一例外：过渡期旧 DomesticFundService 的份额查询复用份额 DAO，
        // 该子包只放 EtfShareSizeDao 一个接口，不整包扫描场内 DAO。
        "world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.share"
})
public class OffExchangeAssetServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(OffExchangeAssetServiceApplication.class, args);
    }
}
