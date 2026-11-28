package example.modules.persistence;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** A real JPA entity persisted by Hibernate into H2 in the examples. */
@Entity
@Table(name = "orders")
public class Order {
  @Id private Long id;
  private String note;

  protected Order() {}

  public Order(Long id, String note) {
    this.id = id;
    this.note = note;
  }

  public Long id() {
    return id;
  }

  public String note() {
    return note;
  }
}
