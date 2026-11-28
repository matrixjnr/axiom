package example.modules;

import static com.arjuna.ats.jta.TransactionManager.transactionManager;

import com.arjuna.ats.arjuna.common.arjPropertyManager;
import com.arjuna.ats.arjuna.recovery.RecoveryManager;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Persistence;
import jakarta.transaction.TransactionManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import javax.sql.DataSource;

/** Constructs the real providers the examples own: H2, HikariCP, Hibernate and Narayana. */
public final class Providers {
  private Providers() {}

  /**
   * Opens a HikariCP pool over an isolated in-memory H2 database with a ready JDBC table.
   *
   * @param name unique database and pool name
   * @return a pool owned by the caller
   */
  public static HikariDataSource jdbc(String name) {
    var config = new HikariConfig();
    config.setJdbcUrl("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
    config.setUsername("sa");
    config.setPassword("");
    config.setMaximumPoolSize(4);
    config.setMinimumIdle(0);
    config.setPoolName(name);
    var pool = new HikariDataSource(config);
    try (Connection connection = pool.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE jdbc_events (id BIGINT PRIMARY KEY, note VARCHAR(64))");
    } catch (SQLException failure) {
      pool.close();
      throw new IllegalStateException("Could not create the example table", failure);
    }
    return pool;
  }

  /**
   * Returns the number of rows written through the counted JDBC wrapper.
   *
   * @param source pool to query
   * @return number of events
   * @throws SQLException if the query fails
   */
  public static long jdbcEvents(DataSource source) throws SQLException {
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement();
        var result = statement.executeQuery("SELECT COUNT(*) FROM jdbc_events")) {
      result.next();
      return result.getLong(1);
    }
  }

  /**
   * Boots a real Hibernate persistence unit over its own in-memory H2 database.
   *
   * @param name unique database name
   * @return a factory owned by the caller
   */
  public static EntityManagerFactory persistence(String name) {
    var properties = new HashMap<String, Object>();
    properties.put("jakarta.persistence.jdbc.url", "jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
    return Persistence.createEntityManagerFactory("axiom-examples", properties);
  }

  /**
   * Returns the number of persisted orders, read from a fresh EntityManager.
   *
   * @param factory application-owned factory
   * @return number of orders in the database
   */
  public static long orders(EntityManagerFactory factory) {
    try (EntityManager manager = factory.createEntityManager()) {
      return manager.createQuery("select count(o) from Order o", Long.class).getSingleResult();
    }
  }

  /**
   * Creates a private directory for Narayana's object store.
   *
   * @return a directory the caller removes on shutdown
   * @throws IOException if the directory cannot be created
   */
  public static Path objectStore() throws IOException {
    return Files.createTempDirectory("axiom-jta-example");
  }

  /**
   * Boots Narayana's public JTA entry point with an isolated object store.
   *
   * @param store private object store directory
   * @return the application-owned transaction manager
   * @throws Exception if Narayana cannot be configured
   */
  public static TransactionManager jta(Path store) throws Exception {
    arjPropertyManager
        .getObjectStoreEnvironmentBean()
        .setObjectStoreDir(store.toAbsolutePath().toString());
    arjPropertyManager.getCoreEnvironmentBean().setNodeIdentifier("axiom-examples");
    arjPropertyManager.getCoordinatorEnvironmentBean().setTransactionStatusManagerEnable(false);
    return transactionManager();
  }

  /** Stops Narayana's recovery manager before the application removes its object store. */
  public static void shutdownJta() {
    RecoveryManager.manager().terminate();
  }

  /**
   * Removes a temporary object store directory recursively.
   *
   * @param store directory to remove
   * @throws IOException if a file cannot be deleted
   */
  public static void delete(Path store) throws IOException {
    if (store == null || !Files.exists(store)) {
      return;
    }
    try (var paths = Files.walk(store)) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
