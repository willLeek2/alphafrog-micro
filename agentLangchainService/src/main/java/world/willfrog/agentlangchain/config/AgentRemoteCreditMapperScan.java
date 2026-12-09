package world.willfrog.agentlangchain.config;

import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;
import world.willfrog.agentlangchain.credit.RemoteCreditMapper;

/**
 * 只把带 {@link Mapper} 的积分映射接口交给 MyBatis。
 * {@code basePackageClasses} 仍指向 {@code credit} 包；未指定 {@code annotationClass}
 * 时，同包里带方法的业务接口也会被注册成映射。
 */
@Configuration
@MapperScan(basePackageClasses = RemoteCreditMapper.class, annotationClass = Mapper.class)
public class AgentRemoteCreditMapperScan {
}
