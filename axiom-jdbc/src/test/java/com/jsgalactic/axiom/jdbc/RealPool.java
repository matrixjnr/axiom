package com.jsgalactic.axiom.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

/** Creates isolated H2 databases behind real HikariCP pools for the adapter tests. */
final class RealPool {
  private static final AtomicInteger NEXT = new AtomicInteger();

  private RealPool() {}

  static HikariDataSource create(int maximumPoolSize) {
    var name = "axiom-jdbc-" + NEXT.incrementAndGet();
    var config = new HikariConfig();
    config.setJdbcUrl("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
    config.setUsername("sa");
    config.setPassword("");
    config.setMaximumPoolSize(maximumPoolSize);
    config.setMinimumIdle(0);
    config.setPoolName(name);
    return new HikariDataSource(config);
  }

  static void createOrders(DataSource source) throws SQLException {
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, note VARCHAR(64))");
    }
  }

  static long countOrders(DataSource source) throws SQLException {
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement();
        var result = statement.executeQuery("SELECT COUNT(*) FROM orders")) {
      result.next();
      return result.getLong(1);
    }
  }
}
