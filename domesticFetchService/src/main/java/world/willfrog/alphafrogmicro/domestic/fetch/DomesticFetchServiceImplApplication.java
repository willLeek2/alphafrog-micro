package world.willfrog.alphafrogmicro.domestic.fetch;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosConfigBridge;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigsAutoConfiguration;
import world.willfrog.alphafrogmicro.common.fetchcatalog.FetchCatalogConfigLoader;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;


@SpringBootApplication(scanBasePackages = {
        "world.willfrog.alphafrogmicro.domestic.fetch"
})
@EnableDubbo
@EnableScheduling
@Import({NacosMemoryConfigsAutoConfiguration.class, NacosConfigBridge.class, FetchCatalogConfigLoader.class,
        AdminFetchConfig.class})
@MapperScan("world.willfrog.alphafrogmicro.market.persistence.dao")
public class DomesticFetchServiceImplApplication {
    public static void main(String[] args) {
        SpringApplication.run(DomesticFetchServiceImplApplication.class, args);
    }
}
