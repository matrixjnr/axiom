package example.modules;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.test.TestClient;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;

class JpaExampleTest {
  @Test
  void commitsOneRequestAndRollsBackTheNextAgainstRealH2() throws Exception {
    EntityManagerFactory factory = Providers.persistence("jpa-example-test");
    try (var client = TestClient.start(JpaExample.create(factory))) {
      assertThat(client.get("/items").status()).isEqualTo(200);
      assertThat(client.get("/conflict").status()).isEqualTo(409);
    }
    assertThat(Providers.orders(factory)).isEqualTo(1);
    assertThat(factory.isOpen()).isTrue();
    factory.close();
    assertThat(factory.isOpen()).isFalse();
  }
}
