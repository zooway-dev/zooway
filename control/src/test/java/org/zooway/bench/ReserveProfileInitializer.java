package org.zooway.bench;

import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.zooway.control.ControlApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Opt-in benchmark instrumentation. Tomcat writes one measurement beside the request ID. */
public class ReserveProfileInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    public static void main(String[] args) {
        var app = new SpringApplication(ControlApplication.class);
        app.addInitializers(new ReserveProfileInitializer());
        app.run(args);
    }

    @Override public void initialize(ConfigurableApplicationContext context) {
        context.getBeanFactory().addBeanPostProcessor(new BeanPostProcessor() {
            ProfilePool pool;
            @Override public Object postProcessBeforeInitialization(Object bean, String name) {
                if (name.equals("controlJdbc") || name.equals("controlTransactionManager")) {
                    if (pool == null) pool = new ProfilePool(context.getBean("controlDataSource", DataSource.class));
                    if (bean instanceof JdbcTemplate jdbc) jdbc.setDataSource(pool);
                    if (bean instanceof JdbcTransactionManager tx) tx.setDataSource(pool);
                }
                return bean;
            }
        });
    }

    private static final class ProfilePool extends DelegatingDataSource {
        ProfilePool(DataSource target) { super(target); }
        @Override public Connection getConnection() throws SQLException {
            if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) return super.getConnection();
            HttpServletRequest request = attrs.getRequest();
            if (!request.getRequestURI().equals("/internal/billing/wallet/reserve")) return super.getConnection();
            long start = System.nanoTime();
            Connection connection = super.getConnection();
            Timing timing = new Timing(request, connection, System.nanoTime() - start);
            return proxy(Connection.class, timing::connectionCall);
        }
    }

    private static final class Timing {
        final HttpServletRequest request;
        final Connection connection;
        final long borrow;
        final int pid;
        long sql, update, commit, walletStart, walletEnd;
        int statements, walletUpdates;

        Timing(HttpServletRequest request, Connection connection, long borrow) throws SQLException {
            this.request = request;
            this.connection = connection;
            this.borrow = borrow;
            pid = connection.unwrap(PGConnection.class).getBackendPID();
            if (request.getAttribute("reserveTiming") != null) throw new IllegalStateException("Unexpected second transaction");
        }

        Object connectionCall(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getName().equals("commit")) {
                long start = System.nanoTime();
                try { return invoke(connection, method, args); }
                finally { commit += System.nanoTime() - start; }
            }
            Object value = invoke(connection, method, args);
            if (value instanceof PreparedStatement stmt)
                return statement(PreparedStatement.class, stmt, (String) args[0]);
            if (value instanceof Statement stmt) return statement(Statement.class, stmt, "");
            if (method.getName().equals("close")) {
                request.setAttribute("reserveTiming", borrow + "," + sql + "," + update + "," + commit + "," +
                    pid + "," + walletStart + "," + walletEnd + "," + statements + "," + walletUpdates);
            }
            return value;
        }

        <T extends Statement> T statement(Class<T> type, T stmt, String prepared) {
            return proxy(type, (p, method, args) -> {
                if (!method.getName().startsWith("execute")) return invoke(stmt, method, args);
                String text = prepared.isEmpty() && args != null && args.length > 0 && args[0] instanceof String s ? s : prepared;
                boolean wallet = text.startsWith("UPDATE billing_wallet SET") && text.contains("reserved=reserved+");
                if (wallet) walletStart = System.currentTimeMillis();
                long start = System.nanoTime();
                try { return invoke(stmt, method, args); }
                finally {
                    long elapsed = System.nanoTime() - start;
                    sql += elapsed;
                    statements++;
                    if (wallet) {
                        walletEnd = System.currentTimeMillis();
                        update += elapsed;
                        walletUpdates++;
                    }
                }
            });
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (object, method, args) -> {
            if (method.getName().equals("equals")) return object == args[0];
            if (method.getName().equals("hashCode")) return System.identityHashCode(object);
            return calls.invoke(object, method, args);
        }));
    }
}
