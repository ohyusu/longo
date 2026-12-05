package io.github.ohyusu.longo.durable.conformance;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

/**
 * Injects one acknowledgement failure after PostgreSQL has committed the actual receipt INSERT.
 */
final class DurableJdbcFaults {
    private final DataSource delegate;
    private final String operation;
    private final AtomicInteger injected = new AtomicInteger();

    private DurableJdbcFaults(DataSource delegate, String operation) {
        this.delegate = delegate;
        this.operation = operation;
    }

    static DurableJdbcFaults afterReceiptCommit(DataSource database, String operation) {
        return new DurableJdbcFaults(database, operation);
    }

    int injections() {
        return injected.get();
    }

    DataSource dataSource() {
        return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                           proxy,
                                                                                                                           method,
                                                                                                                           args
                                                                                                                   ) -> {
            Object value = invoke(method, delegate, args);
            return value instanceof Connection connection ? connection(connection) : value;
        });
    }

    private Connection connection(Connection connection) {
        boolean[] targetReceiptWritten = new boolean[1];
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    Object value = invoke(method, connection, args);
                    if (method.getName().equals("prepareStatement") && value instanceof PreparedStatement statement
                            && ((String) args[0]).startsWith("INSERT INTO cfa_durable_receipt")) {
                        return receiptStatement(connection, statement, targetReceiptWritten);
                    }
                    if (method.getName().equals("rollback")) {
                        targetReceiptWritten[0] = false;
                    } else if (method.getName().equals("commit") && targetReceiptWritten[0]) {
                        targetReceiptWritten[0] = false;
                        if (injected.compareAndSet(0, 1)) {
                            connection.close();
                            throw new SQLException("Injected lost acknowledgement after committed receipt transaction", "08006");
                        }
                    }
                    return value;
                });
    }

    private PreparedStatement receiptStatement(Connection connection, PreparedStatement statement,
            boolean[] targetReceiptWritten) {
        String[] boundOperation = new String[1];
        return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                    if (method.getName().equals("setString") && Integer.valueOf(4).equals(args[0])) {
                        boundOperation[0] = (String) args[1];
                    }
                    boolean target = method.getName().equals("executeUpdate")
                            && operation.equals(boundOperation[0]);
                    if (target && connection.getAutoCommit()) {
                        throw new AssertionError("Receipt fault requires the explicit receipt transaction");
                    }
                    Object value = invoke(method, statement, args);
                    if (target && Integer.valueOf(1).equals(value)) {
                        targetReceiptWritten[0] = true;
                    }
                    return value;
                });
    }

    static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
