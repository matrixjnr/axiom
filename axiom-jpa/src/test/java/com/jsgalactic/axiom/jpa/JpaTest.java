package com.jsgalactic.axiom.jpa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.context.Context;
import com.jsgalactic.axiom.context.Middleware;
import com.jsgalactic.axiom.http.Request;
import com.jsgalactic.axiom.http.Response;
import jakarta.persistence.EntityManager;
import jakarta.persistence.spi.PersistenceProvider;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;

/** Deterministic tests of the boundary against a real Hibernate persistence unit on H2. */
class JpaTest {
  private static final long WAIT_SECONDS = 5;

  @Test
  void buildingDoesNotOpenAnEntityManager() {
    var factory = TestFactory.create();
    try {
      var jpa = Jpa.builder().entityManagerFactory(factory).build();
      assertThat(jpa.entityManagers()).isNotNull();
      assertThat(factory.isOpen()).isTrue();
      assertThat(TestFactory.count(factory)).isZero();
    } finally {
      factory.close();
    }
  }

  @Test
  void successfulResponseCommitsAndClosesTheRequestManager() throws Exception {
    var factory = TestFactory.create();
    var jpa = Jpa.builder().entityManagerFactory(factory).build();
    var managers = jpa.entityManagers();
    var seen = new AtomicReference<EntityManager>();
    var contextSeen = new AtomicReference<Context>();
    try (var app = Axiom.create()) {
      app.use(jpa.transaction());
      app.get(
          "/ok",
          ctx -> {
            contextSeen.set(ctx);
            EntityManager manager = jpa.entityManager(ctx);
            seen.set(manager);
            TestFactory.persist(manager, 1L);
            return ctx.text("ok");
          });
      app.start();
      assertThat(app.handle(Request.get("/ok")).status()).isEqualTo(200);
    }
    assertThat(managers.has(contextSeen.get())).isFalse();
    assertThat(seen.get().isOpen()).isFalse();
    assertThat(TestFactory.count(factory)).isEqualTo(1);
    assertThat(TestFactory.name(factory, 1L)).isEqualTo("item-1");
    assertThat(factory.isOpen()).isTrue();
    factory.close();
    assertThat(factory.isOpen()).isFalse();
  }

  @Test
  void conflictResponseRollsBackAndLeavesNoRow() throws Exception {
    var factory = TestFactory.create();
    var jpa = Jpa.builder().entityManagerFactory(factory).build();
    var managers = jpa.entityManagers();
    var contextSeen = new AtomicReference<Context>();
    var seen = new AtomicReference<EntityManager>();
    try (var app = Axiom.create()) {
      app.use(jpa.transaction());
      app.get(
          "/conflict",
          ctx -> {
            contextSeen.set(ctx);
            EntityManager manager = jpa.entityManager(ctx);
            seen.set(manager);
            TestFactory.persist(manager, 2L);
            return ctx.status(409).text("conflict");
          });
      app.start();
      assertThat(app.handle(Request.get("/conflict")).status()).isEqualTo(409);
    }
    assertThat(managers.has(contextSeen.get())).isFalse();
    assertThat(seen.get().isOpen()).isFalse();
    assertThat(TestFactory.count(factory)).isZero();
    factory.close();
  }

  @Test
  void exceptionRollsBackAndClosesWithoutSwallowingTheFailure() throws Exception {
    var factory = TestFactory.create();
    var jpa = Jpa.builder().entityManagerFactory(factory).build();
    var seen = new AtomicReference<EntityManager>();
    try (var app = Axiom.create()) {
      app.use(jpa.transaction());
      app.get(
          "/fail",
          ctx -> {
            EntityManager manager = jpa.entityManager(ctx);
            seen.set(manager);
            TestFactory.persist(manager, 3L);
            throw new IllegalStateException("boom");
          });
      app.start();
      assertThatThrownBy(() -> app.handle(Request.get("/fail")))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("boom");
    }
    assertThat(seen.get().isOpen()).isFalse();
    assertThat(TestFactory.count(factory)).isZero();
    factory.close();
  }

  @Test
  void afterErrorDecorationStillLeavesNoLiveRequestManager() throws Exception {
    var factory = TestFactory.create();
    var jpa = Jpa.builder().entityManagerFactory(factory).build();
    var seen = new AtomicReference<EntityManager>();
    Middleware decorator =
        new Middleware() {
          @Override
          public Response handle(Context context, Next next) throws Exception {
            return next.run();
          }

          @Override
          public Response afterError(Context context, Response response) {
            return response.withHeader("X-Decorated", "yes");
          }
        };
    try (var app = Axiom.create()) {
      app.use(decorator);
      app.use(jpa.transaction());
      app.get(
          "/mapped",
          ctx -> {
            seen.set(jpa.entityManager(ctx));
            TestFactory.persist(jpa.entityManager(ctx), 4L);
            throw new IllegalStateException("mapped");
          });
      app.error(IllegalStateException.class, (ctx, failure) -> ctx.status(409).text("mapped"));
      app.start();
      var response = app.handle(Request.get("/mapped"));
      assertThat(response.status()).isEqualTo(409);
      assertThat(response.headers()).containsEntry("X-Decorated", "yes");
    }
    assertThat(seen.get().isOpen()).isFalse();
    assertThat(TestFactory.count(factory)).isZero();
    factory.close();
  }

  @Test
  void afterErrorClosesABindingThatHasNotFinished() throws Exception {
    var factory = TestFactory.create();
    var jpa = Jpa.builder().entityManagerFactory(factory).build();
    var middleware = jpa.transaction();
    var context = contextWithoutJpa();
    var manager = factory.createEntityManager();
    var binding = jpa.entityManagers().bind(context, manager);
    binding.transaction = manager.getTransaction();
    binding.transaction.begin();
    TestFactory.persist(manager, 5L);
    assertThat(jpa.entityManagers().has(context)).isTrue();

    var response = Response.of(500, null);
    assertThat(middleware.afterError(context, response)).isSameAs(response);
    assertThat(jpa.entityManagers().has(context)).isFalse();
    assertThat(manager.isOpen()).isFalse();
    assertThat(TestFactory.count(factory)).isZero();
    assertThat(middleware.afterError(context, response)).isSameAs(response);
    factory.close();
  }

  @Test
  void readOnlyDefersFlushingAndAlwaysRollsBack() throws Exception {
    var factory = TestFactory.create();
    var configured = Jpa.builder().entityManagerFactory(factory).readOnly().build();
    try (var app = Axiom.create()) {
      app.use(configured.transaction());
      app.get(
          "/read",
          ctx -> {
            TestFactory.persist(configured.entityManager(ctx), 6L);
            return ctx.text("ok");
          });
      app.start();
      assertThat(app.handle(Request.get("/read")).status()).isEqualTo(200);
    }
    assertThat(TestFactory.count(factory)).isZero();

    try (var explicitApp = Axiom.create()) {
      var explicit = Jpa.builder().entityManagerFactory(factory).build();
      explicitApp.use(explicit.readOnlyTransaction());
      explicitApp.get(
          "/read",
          ctx -> {
            EntityManager manager = explicit.entityManager(ctx);
            TestFactory.persist(manager, 7L);
            return ctx.text("ok");
          });
      explicitApp.start();
      assertThat(explicitApp.handle(Request.get("/read")).status()).isEqualTo(200);
    }
    assertThat(TestFactory.count(factory)).isZero();
    factory.close();
  }

  @Test
  void rollbackRulesChooseTheNearestMatchingExceptionClass() throws Exception {
    var factory = TestFactory.create();
    var jpa =
        Jpa.builder()
            .entityManagerFactory(factory)
            .commitOn(BusinessRejection.class)
            .rollbackOn(SpecificRejection.class)
            .build();
    try (var app = Axiom.create()) {
      app.use(jpa.transaction());
      app.get(
          "/business",
          ctx -> throwAfterPersist(jpa.entityManager(ctx), 8L, new BusinessRejection()));
      app.get(
          "/specific",
          ctx -> throwAfterPersist(jpa.entityManager(ctx), 9L, new SpecificRejection()));
      app.get(
          "/default",
          ctx -> throwAfterPersist(jpa.entityManager(ctx), 10L, new IllegalArgumentException()));
      app.error(BusinessRejection.class, (ctx, failure) -> ctx.status(200).text("mapped"));
      app.start();
      assertThat(app.handle(Request.get("/business")).status()).isEqualTo(200);
      // The error handler maps both rejection subclasses; only the commit rule keeps its row.
      assertThat(app.handle(Request.get("/specific")).status()).isEqualTo(200);
      assertThatThrownBy(() -> app.handle(Request.get("/default")))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(TestFactory.count(factory)).isEqualTo(1);
    assertThat(TestFactory.name(factory, 8L)).isEqualTo("item-8");
    factory.close();
  }

  @Test
  void jtaCallbackIsAcceptedWithoutAddingAJtaDependencyToTheAdapter() {
    var factory = TestFactory.create();
    try {
      var jpa = Jpa.builder().entityManagerFactory(factory).jta(ctx -> true).build();
      assertThat(jpa.entityManagers()).isNotNull();
    } finally {
      factory.close();
    }
  }

  @Test
  void nestedJpaMiddlewareKeepsBothAccessorsAndRestoresBindings() throws Exception {
    var factory = TestFactory.create();
    var outer = Jpa.builder().entityManagerFactory(factory).build();
    var inner = Jpa.builder().entityManagerFactory(factory).build();
    var distinct = new AtomicReference<Boolean>();
    try (var app = Axiom.create()) {
      app.use(outer.transaction());
      app.use(inner.transaction());
      app.get(
          "/nested",
          ctx -> {
            EntityManager first = outer.entityManager(ctx);
            EntityManager second = inner.entityManager(ctx);
            distinct.set(first != second);
            TestFactory.persist(first, 11L);
            TestFactory.persist(second, 12L);
            return ctx.text("ok");
          });
      app.start();
      assertThat(app.handle(Request.get("/nested")).status()).isEqualTo(200);
    }
    assertThat(distinct.get()).isTrue();
    assertThat(TestFactory.count(factory)).isEqualTo(2);
    factory.close();
  }

  @Test
  void twoRequestsUseSeparateManagersAndOneTransactionNeverSpansBoth() throws Exception {
    var factory = TestFactory.create();
    var jpa = Jpa.builder().entityManagerFactory(factory).build();
    var managers = jpa.entityManagers();
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var firstManager = new AtomicReference<EntityManager>();
    var secondManager = new AtomicReference<EntityManager>();
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try (var app = Axiom.create()) {
      app.use(jpa.transaction());
      app.get(
          "/hold",
          ctx -> {
            firstManager.set(managers.get(ctx));
            TestFactory.persist(firstManager.get(), 13L);
            entered.countDown();
            assertThat(release.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            return ctx.text("first");
          });
      app.get(
          "/quick",
          ctx -> {
            secondManager.set(managers.get(ctx));
            TestFactory.persist(secondManager.get(), 14L);
            return ctx.text("second");
          });
      app.start();
      Future<Response> first = worker.submit(() -> app.handle(Request.get("/hold")));
      assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
      assertThat(app.handle(Request.get("/quick")).status()).isEqualTo(200);
      assertThat(firstManager.get()).isNotSameAs(secondManager.get());
      assertThat(TestFactory.count(factory)).isEqualTo(1);
      release.countDown();
      assertThat(first.get(WAIT_SECONDS, TimeUnit.SECONDS).status()).isEqualTo(200);
      assertThat(TestFactory.count(factory)).isEqualTo(2);
    } finally {
      release.countDown();
      worker.shutdownNow();
    }
    factory.close();
  }

  @Test
  void accessorRejectsRequestsWithoutTheMiddleware() throws Exception {
    var factory = TestFactory.create();
    var jpa = Jpa.builder().entityManagerFactory(factory).build();
    var context = contextWithoutJpa();
    assertThatIllegalStateException().isThrownBy(() -> jpa.entityManagers().get(context));
    assertThat(jpa.entityManagers().has(context)).isFalse();
    factory.close();
  }

  @Test
  void builderRejectsMissingAndWrongFactories() {
    assertThatIllegalStateException().isThrownBy(() -> Jpa.builder().build());
    assertThatIllegalArgumentException()
        .isThrownBy(() -> Jpa.builder().entityManagerFactory("not a factory").build());
  }

  @Test
  void realHibernateProviderIsResolvedFromThePersistenceUnit() throws Exception {
    var factory = TestFactory.create();
    try {
      assertThat(factory.getClass().getName()).contains("hibernate");
      assertThat(
              PersistenceProvider.class.isAssignableFrom(
                  Class.forName("org.hibernate.jpa.HibernatePersistenceProvider")))
          .isTrue();
      assertThat(factory.unwrap(SessionFactory.class)).isNotNull();
      assertThat(factory.isOpen()).isTrue();
    } finally {
      factory.close();
    }
  }

  private static Context contextWithoutJpa() throws Exception {
    var captured = new AtomicReference<Context>();
    try (var app = Axiom.create()) {
      app.get(
          "/ctx",
          ctx -> {
            captured.set(ctx);
            return null;
          });
      app.start();
      app.handle(Request.get("/ctx"));
    }
    return captured.get();
  }

  private static Object throwAfterPersist(EntityManager manager, long id, Exception failure)
      throws Exception {
    TestFactory.persist(manager, id);
    throw failure;
  }

  private static class BusinessRejection extends Exception {
    private static final long serialVersionUID = 1L;
  }

  private static final class SpecificRejection extends BusinessRejection {
    private static final long serialVersionUID = 1L;
  }
}
