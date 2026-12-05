package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import com.alibaba.compileflow.engine.ProcessDefinition;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PostgresContextManagedProcessTest {
    byte[] bytes(ProcessDefinition.Classpath definition)throws Exception {
        try(var input=getClass().getClassLoader().getResourceAsStream(definition.resourcePath())) {
            assertThat(input).isNotNull();return input.readAllBytes();
        }
    }
    @Test void exactManagedGraphHostsTheOriginalContextController()throws Exception {
        var definition=DurableManagedProcess.DEFINITION;
        PostgresSessionContextOperations.requireControllerProcess(definition.code(),definition.modelType().name(),bytes(definition));
    }
    @Test void plainOrForeignGraphCannotBorrowTheManagedIdentity()throws Exception {
        var plain=DurableAgentProcess.DEFINITION;var managed=DurableManagedProcess.DEFINITION;
        byte[] basic=bytes(plain),controller=bytes(managed);
        assertThatThrownBy(()->PostgresSessionContextOperations.requireControllerProcess(managed.code(),managed.modelType().name(),basic)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->PostgresSessionContextOperations.requireControllerProcess(plain.code(),plain.modelType().name(),controller)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->PostgresSessionContextOperations.requireControllerProcess("another-process",managed.modelType().name(),controller)).isInstanceOf(RuntimeException.class);
    }
    @Test void changedBytesOrModelTypeAreRejectedBeforeControllerBinding()throws Exception {
        var definition=DurableManagedProcess.DEFINITION;byte[] original=bytes(definition),changed=original.clone();changed[changed.length-1]^=1;
        assertThatThrownBy(()->PostgresSessionContextOperations.requireControllerProcess(definition.code(),"BPMN",original)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->PostgresSessionContextOperations.requireControllerProcess(definition.code(),definition.modelType().name(),changed)).isInstanceOf(RuntimeException.class);
    }
}
