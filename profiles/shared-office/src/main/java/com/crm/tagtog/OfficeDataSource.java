package com.crm.tagtog;

import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.*;
import java.sql.*;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/** Bind on the very same physical connection and transaction as the native SQL. */
@Configuration(proxyBeanMethods = false)
public class OfficeDataSource {
    @Bean(destroyMethod = "close")
    @ConfigurationProperties("spring.datasource.hikari")
    HikariDataSource officePool(DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
    }

    @Bean @Primary
    DataSource dataSource(HikariDataSource pool) {
        return new DelegatingDataSource(pool) {
            @Override public Connection getConnection() throws SQLException {
                return ScopedConnection.open(super.getConnection());
            }
            @Override public Connection getConnection(String user, String password) throws SQLException {
                return ScopedConnection.open(super.getConnection(user, password));
            }
        };
    }

    private static final class ScopedConnection implements InvocationHandler {
        private final Connection database;
        private String boundHash;

        ScopedConnection(Connection database) { this.database = database; }

        static Connection open(Connection database) {
            return (Connection) Proxy.newProxyInstance(OfficeDataSource.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, new ScopedConnection(database));
        }

        @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (name.equals("equals")) return proxy == args[0];
            if (name.equals("hashCode")) return System.identityHashCode(proxy);
            if (name.equals("commit") || name.equals("rollback") || name.equals("setAutoCommit") || name.equals("close")) boundHash = null;
            Object value = forward(method, database, args);
            if (!(value instanceof Statement statement) || !(name.equals("prepareStatement") ||
                    name.equals("createStatement") || name.equals("prepareCall"))) return value;
            Class<?> type = method.getReturnType();
            return Proxy.newProxyInstance(OfficeDataSource.class.getClassLoader(), new Class<?>[] {type},
                    (wrapper, action, values) -> {
                        if (action.getName().equals("getConnection")) return proxy;
                        if (action.getName().equals("equals")) return wrapper == values[0];
                        if (action.getName().equals("hashCode")) return System.identityHashCode(wrapper);
                        String hash = OfficeSessionFilter.currentHash();
                        if (hash == null || !action.getName().startsWith("execute")) return forward(action, statement, values);
                        if (!database.getAutoCommit()) {
                            if (!hash.equals(boundHash)) {
                                bind(hash);
                                boundHash = hash;
                            }
                            return forward(action, statement, values);
                        }
                        // Preserve one-statement autocommit for nontransactional JDBC and lazy ORM reads.
                        database.setAutoCommit(false);
                        try {
                            bind(hash);
                            Object result = forward(action, statement, values);
                            database.commit();
                            return result;
                        } catch (Throwable failure) {
                            try { database.rollback(); } catch (SQLException secondary) { failure.addSuppressed(secondary); }
                            throw failure;
                        } finally {
                            boundHash = null;
                            database.setAutoCommit(true);
                        }
                    });
        }

        private void bind(String hash) throws SQLException {
            try (PreparedStatement statement = database.prepareStatement("SELECT crm_control.bind_session(?)")) {
                statement.setString(1, hash);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) throw new SQLException("Office binding result missing");
                }
            }
        }

        private static Object forward(Method method, Object target, Object[] args) throws Throwable {
            try { return method.invoke(target, args); }
            catch (InvocationTargetException wrapped) { throw wrapped.getCause(); }
        }
    }
}
