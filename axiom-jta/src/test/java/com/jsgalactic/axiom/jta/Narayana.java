package com.jsgalactic.axiom.jta;

import static com.arjuna.ats.jta.TransactionManager.transactionManager;

import com.arjuna.ats.arjuna.common.arjPropertyManager;
import com.arjuna.ats.arjuna.recovery.RecoveryManager;
import jakarta.transaction.TransactionManager;
import java.nio.file.Path;

/** Boots Narayana's public JTA entry point with an isolated object store for the test JVM. */
final class Narayana {
  private Narayana() {}

  static TransactionManager start(Path objectStore) throws Exception {
    useStore(objectStore);
    arjPropertyManager.getCoreEnvironmentBean().setNodeIdentifier("axiom-jta-test");
    arjPropertyManager.getCoordinatorEnvironmentBean().setTransactionStatusManagerEnable(false);
    return transactionManager();
  }

  /** Points the object store at one test's JUnit temp directory, which JUnit removes afterwards. */
  static void useStore(Path objectStore) {
    arjPropertyManager
        .getObjectStoreEnvironmentBean()
        .setObjectStoreDir(objectStore.toAbsolutePath().toString());
  }

  static void shutdown() {
    // Narayana clears the recovery implementation in terminate(), so waitForTermination() would
    // throw in a JVM where the recovery thread was never started (the status manager is disabled).
    RecoveryManager.manager().terminate();
  }
}
