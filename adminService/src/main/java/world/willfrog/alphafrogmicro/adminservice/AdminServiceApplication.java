package world.willfrog.alphafrogmicro.adminservice;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosConfigBridge;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigsAutoConfiguration;

@SpringBootApplication
@EnableDubbo
@EnableScheduling
@Import({NacosMemoryConfigsAutoConfiguration.class, NacosConfigBridge.class})
@MapperScan({
        "world.willfrog.alphafrogmicro.common.dao.admin",
        "world.willfrog.alphafrogmicro.common.dao.domestic.common",
        "world.willfrog.alphafrogmicro.common.dao.user",
        "world.willfrog.alphafrogmicro.common.dao.agent"
})
public class AdminServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(AdminServiceApplication.class, args);
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public ObjectMapper objectMapper() {
        return new ObjectMapper();
    }
}
