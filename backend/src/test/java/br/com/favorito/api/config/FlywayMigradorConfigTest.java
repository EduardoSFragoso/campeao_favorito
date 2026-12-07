package br.com.favorito.api.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Contrato da separação migrador/app (docs/separacao-roles-neon.md, seção 4): no perfil prod o
 * Flyway usa credenciais PRÓPRIAS (FLYWAY_USER/FLYWAY_PASSWORD, role campeao_migrador), e em
 * dev/test NÃO existe spring.flyway.user — o Flyway herda o datasource da app. A propriedade NÃO
 * pode vazar para o application.yml: com default vazio (${FLYWAY_USER:}), o Spring leria a
 * propriedade presente e criaria um datasource dedicado ao Flyway (url vazia) em dev/CI.
 */
class FlywayMigradorConfigTest {

  private final ApplicationContextRunner base =
      new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer());

  @Test
  @DisplayName("perfil prod + FLYWAY_USER/FLYWAY_PASSWORD: spring.flyway.user/password resolvem")
  void prodResolveCredenciaisDoMigrador() {
    base.withPropertyValues(
            "spring.profiles.active=prod",
            "FLYWAY_USER=campeao_migrador",
            "FLYWAY_PASSWORD=senha-forte-do-migrador")
        .run(ctx -> {
          assertNull(ctx.getStartupFailure(), "contexto de configuração deve subir");
          assertEquals(
              "campeao_migrador",
              ctx.getEnvironment().getProperty("spring.flyway.user"),
              "prod deve definir spring.flyway.user via FLYWAY_USER");
          assertEquals(
              "senha-forte-do-migrador",
              ctx.getEnvironment().getProperty("spring.flyway.password"),
              "prod deve definir spring.flyway.password via FLYWAY_PASSWORD");
        });
  }

  @Test
  @DisplayName("perfis dev/test: spring.flyway.user NÃO existe (Flyway herda o datasource)")
  void devTestNaoTemFlywayUser() {
    for (String perfil : new String[] {"dev", "test"}) {
      base.withPropertyValues("spring.profiles.active=" + perfil)
          .run(ctx -> {
            assertNull(ctx.getStartupFailure(), "perfil " + perfil + " deve subir");
            assertNull(
                ctx.getEnvironment().getProperty("spring.flyway.user"),
                "perfil " + perfil + " não pode ter spring.flyway.user");
          });
    }
  }

  /** Sanidade: garante que o initializer carregou o application.yml real (base dos dois testes). */
  @Test
  @DisplayName("application.yml carregado: baseline-on-migrate presente (sanidade do loader)")
  void configDataCarregouOYaml() {
    base.run(ctx -> {
      assertNull(ctx.getStartupFailure());
      assertEquals(
          "true",
          ctx.getEnvironment().getProperty("spring.flyway.baseline-on-migrate"),
          "o application.yml real precisa ter sido carregado");
    });
  }
}
