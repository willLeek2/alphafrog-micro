package world.willfrog.agent.platform.childrun;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.mapper.ChildRunIntentMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code cancelUnacceptedIfParentChanged} 与 {@code requestCancellation} 标注了
 * {@code MANDATORY}：事务之外直接调用会抛错，必须先进入短事务。
 */
class MybatisChildRunIntentStoreMandatoryTransactionTest {

    @Test
    void mandatoryStoreMethodFailsOutsideTransactionAndWorksInsideOne() {
        ChildRunIntentMapper mapper = mock(ChildRunIntentMapper.class);
        when(mapper.findByChildRunId("child-1")).thenReturn(null);
        ThreadBoundTransactionManager tm = new ThreadBoundTransactionManager();
        ProxyFactory factory = new ProxyFactory(new MybatisChildRunIntentStore(mapper));
        factory.addAdvice(new TransactionInterceptor(tm, new AnnotationTransactionAttributeSource()));
        ChildRunIntentStore store = (ChildRunIntentStore) factory.getProxy();

        assertThatThrownBy(() -> store.requestCancellation("child-1"))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("propagation 'mandatory'");
        assertThatThrownBy(() -> store.cancelUnacceptedIfParentChanged(1L))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("propagation 'mandatory'");
        verify(mapper, never()).findByChildRunId(anyString());

        Boolean result = new TransactionTemplate(tm)
                .execute(status -> store.requestCancellation("child-1"));
        assertThat(result).isFalse();
        verify(mapper).findByChildRunId("child-1");
    }

    static class ThreadBoundTransactionManager extends AbstractPlatformTransactionManager {
        private final ThreadLocal<Object> current = new ThreadLocal<>();

        @Override
        protected Object doGetTransaction() {
            return new TxHandle(current.get());
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return ((TxHandle) transaction).resource != null;
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            Object resource = new Object();
            ((TxHandle) transaction).resource = resource;
            current.set(resource);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            current.remove();
        }

        static final class TxHandle {
            Object resource;

            TxHandle(Object resource) {
                this.resource = resource;
            }
        }
    }
}
