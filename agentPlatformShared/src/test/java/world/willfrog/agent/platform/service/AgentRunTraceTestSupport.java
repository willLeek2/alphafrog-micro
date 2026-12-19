package world.willfrog.agent.platform.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运行轨迹长期留存单元测试共用的替身：可控时钟、记录型事务管理器、日志捕获与异步等待工具。
 */
final class AgentRunTraceTestSupport {

    private AgentRunTraceTestSupport() {
    }

    /** 可手动推进的毫秒时钟。 */
    static final class FakeClock implements LongSupplier {
        private final AtomicLong now;

        FakeClock(long initialMillis) {
            this.now = new AtomicLong(initialMillis);
        }

        void set(long millis) {
            now.set(millis);
        }

        void advance(long deltaMillis) {
            now.addAndGet(deltaMillis);
        }

        @Override
        public long getAsLong() {
            return now.get();
        }
    }

    /** 记录事务开始/提交/回滚次数以及当前是否处于事务内的轻量事务管理器，不连接真实数据库。 */
    static final class TrackingTransactionManager implements PlatformTransactionManager {
        private volatile boolean active;
        private int begins;
        private int commits;
        private int rollbacks;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            begins++;
            active = true;
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            commits++;
            active = false;
        }

        @Override
        public void rollback(TransactionStatus status) {
            rollbacks++;
            active = false;
        }

        int begins() {
            return begins;
        }

        int commits() {
            return commits;
        }

        int rollbacks() {
            return rollbacks;
        }

        /** 当前是否处于 getTransaction 之后、commit/rollback 之前的事务内。 */
        boolean isActive() {
            return active;
        }
    }

    /** 挂载到指定 logger 的 logback 列表捕获器。 */
    static final class LogCapture implements AutoCloseable {
        private final Logger logger;
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        LogCapture(String loggerName) {
            this.logger = (Logger) LoggerFactory.getLogger(loggerName);
            appender.start();
            logger.addAppender(appender);
        }

        List<ILoggingEvent> events() {
            return new ArrayList<>(appender.list);
        }

        List<String> messages() {
            List<String> out = new ArrayList<>();
            for (ILoggingEvent event : appender.list) {
                out.add(event.getFormattedMessage());
            }
            return out;
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
            appender.stop();
            appender.list.clear();
        }
    }

    static void await(String message, BooleanSupplier condition) {
        await(message, condition, 5000L);
    }

    static void await(String message, BooleanSupplier condition, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待被中断: " + message, e);
            }
        }
        assertTrue(condition.getAsBoolean(), message);
    }
}
