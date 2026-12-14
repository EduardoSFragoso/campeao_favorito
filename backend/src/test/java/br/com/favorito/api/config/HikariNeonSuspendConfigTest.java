package br.com.favorito.api.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * O pool Hikari precisa deixar o Neon DORMIR quando não há uso (plano gratuito, 100 CU-h/mês): o
 * keepalive padrão do HikariCP (2 min) cutuca cada conexão ociosa e mantém o compute do banco
 * acordado 24 h/dia, embora o autosuspend do Neon seja de 5 minutos. O application.yml real tem de
 * carregar minimum-idle 0 (pool esvazia), idle-timeout 60s e keepalive-time 0 (desligado).
 */
class HikariNeonSuspendConfigTest {

  @Test
  @DisplayName("application.yml real: hikari keepalive 0, minimum-idle 0, idle-timeout 60s")
  void applicationYmlRealConfiguraOPoolParaONeonDormir() {
    new ApplicationContextRunner()
        .withInitializer(
            new org.springframework.boot.test.context.ConfigDataApplicationContextInitializer())
        .run(ctx -> {
          var falha = ctx.getStartupFailure();
          if (falha != null) {
            throw new IllegalStateException("contexto não subiu", falha);
          }
          assertEquals(
              "0",
              ctx.getEnvironment().getProperty("spring.datasource.hikari.keepalive-time"),
              "keepalive padrão (2 min) manteria o Neon acordado 24 h/dia");
          assertEquals(
              "0",
              ctx.getEnvironment().getProperty("spring.datasource.hikari.minimum-idle"),
              "pool deve esvaziar quando ocioso (minimum-idle 0)");
          assertEquals(
              "60000",
              ctx.getEnvironment().getProperty("spring.datasource.hikari.idle-timeout"),
              "conexões ociosas devem fechar em 60s (idle-timeout 60000)");
        });
  }
}
