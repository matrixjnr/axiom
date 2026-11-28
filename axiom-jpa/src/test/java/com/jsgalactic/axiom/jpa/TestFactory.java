package com.jsgalactic.axiom.jpa;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Persistence;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Boots isolated real Hibernate persistence units from the test persistence.xml. */
final class TestFactory {
  private static final AtomicInteger NEXT = new AtomicInteger();

  private TestFactory() {}

  static EntityManagerFactory create() {
    var name = "axiom-jpa-" + NEXT.incrementAndGet();
    var properties = new HashMap<String, Object>();
    properties.put("jakarta.persistence.jdbc.url", "jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
    return Persistence.createEntityManagerFactory("axiom-jpa-test", properties);
  }

  static long count(EntityManagerFactory factory) {
    try (EntityManager manager = factory.createEntityManager()) {
      return manager.createQuery("select count(i) from Item i", Long.class).getSingleResult();
    }
  }

  static String name(EntityManagerFactory factory, long id) {
    try (EntityManager manager = factory.createEntityManager()) {
      return manager.find(Item.class, id).name();
    }
  }

  static void persist(EntityManager manager, long id) {
    manager.persist(new Item(id, "item-" + id));
  }
}
