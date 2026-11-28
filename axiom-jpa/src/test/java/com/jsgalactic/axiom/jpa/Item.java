package com.jsgalactic.axiom.jpa;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Real mapped entity of the test persistence unit, stored in H2 by Hibernate. */
@Entity
@Table(name = "items")
class Item {
  @Id private Long id;
  private String name;

  protected Item() {}

  Item(Long id, String name) {
    this.id = id;
    this.name = name;
  }

  Long id() {
    return id;
  }

  String name() {
    return name;
  }
}
